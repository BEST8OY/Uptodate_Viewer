"""Unit tests for Plan-Then-Retrieve helpers, subtype priors, and planned orchestrator mode."""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage

from clinref.agent.orchestrator import create_clinical_agent, create_initial_state
from clinref.agent.planner import (
    DEFAULT_MAX_INLINE_TABLES,
    PlannedQuery,
    RatePacer,
    candidate_sections_for_plan,
    format_recent_history,
    invoke_llm_resilient,
    pack_evidence_budget,
    parse_json_object,
    parse_retrieval_plan,
    parse_selection_decision,
)
from clinref.core.models import FetchedGraphic, FetchedSection
from clinref.embeddings.hybrid import (
    PlannedCandidatePool,
    PlannedCandidateSection,
    PlannedCandidateTable,
    _subtype_allowed,
)


class _ScriptedLLM:
    def __init__(self, replies: list[str]) -> None:
        self._replies = list(replies)
        self.calls: list[list] = []

    def bind_tools(self, tools):
        return self

    def invoke(self, messages, config=None):
        self.calls.append(messages)
        text = self._replies.pop(0) if self._replies else ""
        return AIMessage(content=text)


class _FakePoolRetriever:
    is_ready = True

    def __init__(self, pools: list[PlannedCandidatePool]) -> None:
        self._pools = list(pools)
        self.calls: list[list] = []

    def search_hybrid_batch(self, queries, db=None, **kwargs):
        self.calls.append(list(queries))
        return self._pools.pop(0)


def _sample_pool(match_type: str = "multi_token", max_sim: float = 0.82) -> PlannedCandidatePool:
    sec1 = PlannedCandidateSection(
        key="S1",
        topic_id="3117",
        topic_title="GPA and MPA: Clinical manifestations and diagnosis",
        topic_subtype="medical_review",
        section_id="H1",
        heading="CLINICAL MANIFESTATIONS",
        excerpt="Lung nodules and CNS involvement occur in GPA.",
        score=0.86,
        query_origin="granulomatosis with polyangiitis",
        full_markdown="Lung nodules and CNS involvement occur in GPA.",
        res_json='{"topicId":"3117"}',
        ok=True,
    )
    sec2 = PlannedCandidateSection(
        key="S2",
        topic_id="9999",
        topic_title="Noise Dermatomyositis",
        topic_subtype="medical_review",
        section_id="H2",
        heading="TREATMENT",
        excerpt="Unrelated noise section.",
        score=0.71,
        query_origin="vasculitis",
        full_markdown="Unrelated noise section.",
        res_json='{"topicId":"9999"}',
        ok=True,
    )
    tbl1 = PlannedCandidateTable(
        key="T1",
        graphic_id="67943",
        title="Differential diagnosis of cavitary lung lesions",
        parent_topic_id="6986",
        excerpt="Infectious, neoplastic, and vasculitic causes.",
        score=0.79,
        query_origin="pulmonary nodules differential diagnosis",
        from_m1=True,
        full_markdown="| Category | Causes |\n|---|---|\n| Infection | Nocardia, Aspergillus |",
        res_json='{"graphicId":"67943"}',
        ok=True,
    )
    return PlannedCandidatePool(
        sections=[sec1, sec2],
        tables=[tbl1],
        topics=[{"id": "3117", "title": "GPA and MPA"}],
        search_records=[
            ("granulomatosis with polyangiitis", {"query": "granulomatosis with polyangiitis", "results": [{"id": "3117", "title": "GPA and MPA"}]}, "{}")
        ],
        telemetry={
            "mode": "hybrid",
            "embed_ms": 10.0,
            "lex_ms": 5.0,
            "rank_ms": 2.0,
            "fetch_ms": 1.0,
            "total_ms": 18.0,
            "per_query": [{"q": "gpa", "match_type": match_type, "max_topic_sim": max_sim}],
        },
    )


class TestPlannerParsing:
    def test_parse_json_strips_thoughts_and_fences(self):
        raw = [
            {"type": "thinking", "text": "internal"},
            {"type": "text", "text": '```json\n{"intent": "ddx", "facets": ["a"], "queries": [{"q": "nocardia", "scope": "medical"}]}\n```'},
        ]
        obj = parse_json_object(raw)
        assert obj is not None
        assert obj["intent"] == "ddx"

    def test_parse_retrieval_plan_valid_and_fallback(self):
        plan = parse_retrieval_plan(
            json.dumps({
                "intent": "ddx",
                "resolved_question": "DDx in a pregnant patient?",
                "facets": ["immunosuppression", "brain lesions", "lung masses"],
                "queries": [
                    {"q": "opportunistic CNS infection", "scope": "medical", "want_tables": True},
                    {"q": "opportunistic CNS infection", "scope": "medical"},  # dedup
                    {"q": "pulmonary nodules differential diagnosis", "scope": "invalid"},
                ],
                "need_calculator": False,
            }),
            fallback_query="raw vignette",
        )
        assert plan.raw_ok is True
        assert plan.intent == "ddx"
        assert plan.resolved_question == "DDx in a pregnant patient?"
        assert len(plan.queries) == 2
        assert plan.queries[1].scope == "medical"  # clamped to ddx default

        fb = parse_retrieval_plan("not json at all", fallback_query="raw vignette")
        assert fb.raw_ok is False
        assert fb.queries == (PlannedQuery(q="raw vignette", scope="both", want_tables=True),)

    def test_parse_selection_decision_drops_hallucinated_keys(self):
        dec = parse_selection_decision(
            json.dumps({
                "keep_sections": ["S2", "S999", "S2", "S1"],
                "keep_tables": ["T1", "T404"],
                "gap_queries": [{"q": "aspergillosis CNS"}, {"q": "sarcoidosis"}, {"q": "extra"}],
            }),
            valid_section_keys={"S1", "S2"},
            valid_table_keys={"T1"},
            max_sections=12,
            max_tables=6,
            max_gaps=2,
            default_gap_scope="drug",
        )
        assert dec.raw_ok is True
        assert dec.keep_sections == ("S2", "S1")
        assert dec.keep_tables == ("T1",)
        assert len(dec.gap_queries) == 2
        assert dec.gap_queries[0].scope == "drug"


class TestSubtypeAndHeadingPriors:
    def test_patient_handouts_and_medical_scope(self):
        assert _subtype_allowed("medical_review", "medical") is True
        assert _subtype_allowed("medical_basics", "medical") is False
        assert _subtype_allowed("medical_patient", "both") is False
        assert _subtype_allowed("drug_patient", "drug") is False
        assert _subtype_allowed("drug_general", "medical") is False
        assert _subtype_allowed("drug_general", "drug") is True
        assert _subtype_allowed("drug_general", "both") is True

    def test_format_recent_history_clips_and_excludes_current(self):
        msgs = [
            SystemMessage(content="sys"),
            HumanMessage(content="first question"),
            AIMessage(content="A" * 500),
            HumanMessage(content="what about renal dose for the first one?"),
        ]
        hist = format_recent_history(msgs, current_question="what about renal dose for the first one?", max_turns=4)
        assert "Clinician: first question" in hist
        assert "Assistant: " in hist
        assert "..." in hist
        assert "renal dose" not in hist


class TestEvidenceBudgetAndResilience:
    def test_pack_evidence_budget_drops_stubs_and_caps_total(self):
        secs = [
            FetchedSection(topic_id="1", section_id="H1", topic_title="T", section_title="S1", content_snippet="A" * 1000 + ". " + "B" * 1000),
            FetchedSection(topic_id="1", section_id="H2", topic_title="T", section_title="Stub", content_snippet="(Content included in section [H1] above)"),
            FetchedSection(topic_id="2", section_id="H1", topic_title="T2", section_title="S2", content_snippet="C" * 3000),
        ]
        tbls = [
            FetchedGraphic(graphic_id="67943", title="DDx", markdown="Row 1\n" * 200),
        ]
        out_s, out_t, stats = pack_evidence_budget(
            secs, tbls, max_total_chars=3000
        )
        assert stats.dropped_stubs == 1
        assert stats.total_chars <= 3000
        assert len(out_s) == 2
        assert len(out_t) == 1
        assert out_s[0].content_snippet.endswith("[... truncated for evidence budget ...]")

    def test_pack_evidence_budget_water_fills_fairly(self):
        # 1. Short bundle fits untouched even above the old 12 KB cap.
        small_secs = [
            FetchedSection(topic_id="1", section_id="F1", topic_title="Drug", section_title="Dosing", content_snippet="A" * 25_000),
            FetchedSection(topic_id="2", section_id="H1", topic_title="Topic", section_title="Summary", content_snippet="B" * 5_000),
        ]
        fit_s, _, fit_stats = pack_evidence_budget(small_secs, [], max_total_chars=56_000)
        assert fit_stats.sections_trimmed == 0
        assert len(fit_s[0].content_snippet) == 25_000
        assert len(fit_s[1].content_snippet) == 5_000

        # 2. Six equal oversized sections all survive.
        six_secs = [
            FetchedSection(topic_id=str(i), section_id="H1", topic_title=f"T{i}", section_title=f"S{i}", content_snippet="Sentence word " * 1_200)
            for i in range(6)
        ]
        six_out, _, six_stats = pack_evidence_budget(six_secs, [], max_total_chars=56_000)
        assert len(six_out) == 6
        assert six_stats.sections_trimmed == 6
        assert six_stats.total_chars <= 56_000

        # 3. Mixed sizes keep all short/medium sections untouched and trim only the largest outlier.
        sizes = [2_000, 3_000, 4_000, 8_000, 12_000, 20_000, 22_000, 35_000]
        mixed_secs = [
            FetchedSection(topic_id=str(i), section_id="H1", topic_title=f"T{i}", section_title=f"S{i}", content_snippet="x" * sz)
            for i, sz in enumerate(sizes)
        ]
        mixed_out, _, mixed_stats = pack_evidence_budget(mixed_secs, [], max_total_chars=96_000)
        assert len(mixed_out) == 8
        assert mixed_stats.sections_trimmed == 1
        for i in range(7):
            assert len(mixed_out[i].content_snippet) == sizes[i]
        assert len(mixed_out[7].content_snippet) <= 25_000
        assert mixed_stats.total_chars <= 96_000

    def test_synthesis_caps_for_complex_plans(self):
        from clinref.agent.planner import (
            DEFAULT_MAX_EVIDENCE_CHARS,
            synthesis_caps_for_plan,
        )

        assert DEFAULT_MAX_EVIDENCE_CHARS == 256_000
        assert synthesis_caps_for_plan("ddx", 2) == (16, 8, 3)
        assert synthesis_caps_for_plan("ddx", 2, configured_max_sections=12, configured_max_tables=6) == (12, 6, 3)
        assert synthesis_caps_for_plan("interaction", 4) == (16, 8, 3)
        assert synthesis_caps_for_plan("dosing", 2) == (12, 6, 2)

        # Tiny budgets <= marker length must not overflow max_total_chars.
        tiny_out, _, tiny_stats = pack_evidence_budget(
            [FetchedSection(topic_id="1", section_id="H1", topic_title="T", section_title="S1", content_snippet="x" * 100)],
            [],
            max_total_chars=20,
        )
        assert len(tiny_out[0].content_snippet) == 20
        assert tiny_stats.total_chars == 20
        assert tiny_stats.sections_trimmed == 1

    def test_invoke_llm_resilient_retries_transient_only(self):
        calls = {"n": 0}

        class FlakyLLM:
            def invoke(self, messages, config=None):
                calls["n"] += 1
                if calls["n"] == 1:
                    raise RuntimeError("Server disconnected without sending a response.")
                return AIMessage(content="ok")

        resp = invoke_llm_resilient(FlakyLLM(), [], pacer=RatePacer(0.0), max_retries=2, backoff_s=0.01)
        assert resp.content == "ok"
        assert calls["n"] == 2

        class FatalLLM:
            def invoke(self, messages, config=None):
                raise ValueError("bad api key")

        with pytest.raises(ValueError):
            invoke_llm_resilient(FatalLLM(), [], max_retries=2, backoff_s=0.01)


class TestPlannedOrchestratorMode:
    def test_ddx_plan_select_gap_fill_drops_noise(self, monkeypatch):
        import clinref.data.tools as tools_mod

        monkeypatch.setattr(tools_mod, "_db", object())
        pool1 = _sample_pool()
        gap_sec = PlannedCandidateSection(
            key="S1",
            topic_id="5514",
            topic_title="Nocardia infections",
            topic_subtype="medical_review",
            section_id="H1",
            heading="CLINICAL MANIFESTATIONS",
            excerpt="Disseminated nocardiosis causes brain abscesses and lung nodules.",
            score=0.88,
            query_origin="nocardia",
            full_markdown="Disseminated nocardiosis causes brain abscesses and lung nodules.",
            res_json='{"topicId":"5514"}',
            ok=True,
        )
        pool_gap = PlannedCandidatePool(
            sections=[gap_sec], tables=[], topics=[], search_records=[], telemetry={"mode": "hybrid", "total_ms": 5.0}
        )
        retriever = _FakePoolRetriever([pool1, pool_gap])

        planner_llm = _ScriptedLLM([
            json.dumps({
                "intent": "ddx",
                "facets": ["vasculitis", "lung masses", "brain lesions"],
                "queries": [{"q": "granulomatosis with polyangiitis", "scope": "medical", "want_tables": True}],
            }),
            json.dumps({
                "keep_sections": ["S1"],  # drops S2 noise!
                "keep_tables": ["T1"],
                "gap_queries": [{"q": "nocardia", "scope": "medical", "want_tables": False}],
            }),
        ])
        synth_llm = _ScriptedLLM(["**Opportunistic infection and GPA are leading considerations.**"])
        agent = create_clinical_agent(
            llm=synth_llm,
            llm_tool_free=synth_llm,
            llm_planner=planner_llm,
            tools=[],
            hybrid_retriever=retriever,
        )
        out = agent.invoke(create_initial_state("ddx 49yo steroids vasculitis brain lung", "sys"))
        sec_ids = [s["topic_id"] for s in out["turn_context"]["fetched_sections"]]
        assert "3117" in sec_ids
        assert "5514" in sec_ids
        assert "9999" not in sec_ids  # selector successfully evicted noise!
        assert out["turn_context"]["graphic_ids"] == ["67943"]
        assert len(planner_llm.calls) == 2  # plan + select
        selector_user_text = planner_llm.calls[1][1].content
        assert "<limits>max_sections=16, max_tables=8, max_gaps=3</limits>" in selector_user_text
        assert "[score=" not in selector_user_text
        assert len(synth_llm.calls) == 1  # synthesis only
        assert out["telemetry"]["budget"]["total_chars"] > 0

    def test_followup_resolved_question_reaches_synthesis_without_history_leak(self, monkeypatch):
        from langchain_core.messages import AIMessage, HumanMessage
        import clinref.data.tools as tools_mod

        monkeypatch.setattr(tools_mod, "_db", object())
        pool = _sample_pool(match_type="exact", max_sim=0.88)
        retriever = _FakePoolRetriever([pool])
        planner_llm = _ScriptedLLM([
            json.dumps({
                "intent": "treatment",
                "resolved_question": "What about CAP treatment in pregnancy with penicillin allergy?",
                "facets": ["pregnancy", "penicillin allergy"],
                "queries": [{"q": "community-acquired pneumonia pregnancy", "scope": "medical", "want_tables": False}],
            }),
        ])
        synth_llm = _ScriptedLLM(["**Use retrieved alternatives.**"])
        agent = create_clinical_agent(
            llm=synth_llm,
            llm_tool_free=synth_llm,
            llm_planner=planner_llm,
            tools=[],
            hybrid_retriever=retriever,
        )
        state = create_initial_state("what about in pregnancy?", "sys")
        state["messages"] = [
            HumanMessage(content="CAP treatment with penicillin allergy?"),
            AIMessage(content="OLD_ASSISTANT_HALLUCINATION_MARKER"),
            HumanMessage(content="what about in pregnancy?"),
        ]
        agent.invoke(state)
        synth_user_text = synth_llm.calls[0][1].content
        assert "<clinical_inquiry>\nwhat about in pregnancy?\n</clinical_inquiry>" in synth_user_text
        assert "<followup_context>\nWhat about CAP treatment in pregnancy with penicillin allergy?\n</followup_context>" in synth_user_text
        assert "OLD_ASSISTANT_HALLUCINATION_MARKER" not in synth_user_text

    def test_single_entity_exact_fast_path_skips_selector(self, monkeypatch):
        import clinref.data.tools as tools_mod

        monkeypatch.setattr(tools_mod, "_db", object())
        pool = _sample_pool(match_type="exact", max_sim=0.88)
        retriever = _FakePoolRetriever([pool])
        planner_llm = _ScriptedLLM([
            json.dumps({
                "intent": "dosing",
                "facets": ["apixaban dosing"],
                "queries": [{"q": "apixaban", "scope": "drug", "want_tables": True}],
            }),
        ])
        synth_llm = _ScriptedLLM(["**Apixaban is dosed 5 mg twice daily.**"])
        agent = create_clinical_agent(
            llm=synth_llm,
            llm_tool_free=synth_llm,
            llm_planner=planner_llm,
            tools=[],
            hybrid_retriever=retriever,
        )
        out = agent.invoke(create_initial_state("apixaban dose", "sys"))
        assert out["telemetry"]["fast_path_skipped_selector"] is True
        assert len(planner_llm.calls) == 1
        assert len(synth_llm.calls) == 1

    def test_gap_fill_dedup_no_eviction_and_empty_keep_abstention(self, monkeypatch):
        import clinref.data.tools as tools_mod
        from clinref.agent.prompts import CANONICAL_ABSTENTION

        monkeypatch.setattr(tools_mod, "_db", object())

        # 1. Duplicate gap query skips gap-fill entirely.
        retriever_dup = _FakePoolRetriever([_sample_pool()])
        planner_dup = _ScriptedLLM([
            json.dumps({
                "intent": "general",
                "facets": ["vasculitis"],
                "queries": [{"q": "granulomatosis with polyangiitis", "scope": "medical"}],
            }),
            json.dumps({
                "keep_sections": ["S1"],
                "keep_tables": [],
                "gap_queries": [{"q": "granulomatosis with polyangiitis", "scope": "medical"}],
            }),
        ])
        synth_dup = _ScriptedLLM(["**Done.**"])
        agent_dup = create_clinical_agent(llm=synth_dup, llm_tool_free=synth_dup, llm_planner=planner_dup, tools=[], hybrid_retriever=retriever_dup)
        out_dup = agent_dup.invoke(create_initial_state("gpa", "sys"))
        assert "gap_fill" not in out_dup["telemetry"]
        assert len(retriever_dup.calls) == 1

        # 2. Appends without evicting Selector picks (even when at max_synthesis_sections=2).
        s1 = PlannedCandidateSection("S1", "T1", "Topic 1", "medical_review", "H1", "First", "a", 0.85, "q", "Body 1", ok=True)
        s2 = PlannedCandidateSection("S2", "T1", "Topic 1", "medical_review", "H2", "Second", "b", 0.80, "q", "Body 2", ok=True)
        gap_s = PlannedCandidateSection("S1", "T9", "Gap", "medical_review", "H1", "Gap H1", "g", 0.78, "gap", "Gap body", ok=True)
        pool_main = PlannedCandidatePool(sections=[s1, s2], tables=[], topics=[], search_records=[], telemetry={"mode": "hybrid", "per_query": [{"match_type": "multi_token", "max_topic_sim": 0.8}]})
        pool_gap = PlannedCandidatePool(sections=[gap_s], tables=[], topics=[], search_records=[], telemetry={"mode": "hybrid", "total_ms": 1.0})

        class _RecordingRetriever(_FakePoolRetriever):
            def __init__(self, pools):
                super().__init__(pools)
                self.kwargs_log = []

            def search_hybrid_batch(self, queries, db=None, **kwargs):
                self.kwargs_log.append(kwargs)
                return super().search_hybrid_batch(queries, db=db, **kwargs)

        rec = _RecordingRetriever([pool_main, pool_gap])
        planner_ne = _ScriptedLLM([
            json.dumps({"intent": "general", "facets": ["f"], "queries": [{"q": "q1", "scope": "medical"}]}),
            json.dumps({"keep_sections": ["S1", "S2"], "keep_tables": [], "gap_queries": [{"q": "q2", "scope": "medical", "want_tables": False}]}),
        ])
        synth_ne = _ScriptedLLM(["**Done.**"])
        agent_ne = create_clinical_agent(
            llm=synth_ne, llm_tool_free=synth_ne, llm_planner=planner_ne, tools=[], hybrid_retriever=rec, max_synthesis_sections=2
        )
        out_ne = agent_ne.invoke(create_initial_state("q", "sys"))
        assert [(s["topic_id"], s["section_id"]) for s in out_ne["turn_context"]["fetched_sections"]] == [
            ("T1", "H1"),
            ("T1", "H2"),
            ("T9", "H1"),
        ]
        gap_kwargs = rec.kwargs_log[1]
        assert gap_kwargs["need_calculator"] is False
        assert gap_kwargs["allow_deferred_backfill"] is False
        assert gap_kwargs["strict_table_cap"] is True
        assert gap_kwargs["max_candidate_sections"] == 2
        assert gap_kwargs["max_candidate_tables"] == 1

        # 3. Empty-keep Selector + empty gap-fill abstains instead of dumping Stage 1 noise.
        pool_empty = PlannedCandidatePool(sections=[], tables=[], topics=[], search_records=[], telemetry={"mode": "hybrid", "total_ms": 1.0})
        rec_empty = _FakePoolRetriever([_sample_pool(), pool_empty])
        planner_ek = _ScriptedLLM([
            json.dumps({"intent": "general", "facets": ["f"], "queries": [{"q": "q1", "scope": "medical"}]}),
            json.dumps({"keep_sections": [], "keep_tables": [], "gap_queries": [{"q": "missing", "scope": "medical"}]}),
        ])
        synth_ek = _ScriptedLLM(["SHOULD_NOT_RUN"])
        agent_ek = create_clinical_agent(llm=synth_ek, llm_tool_free=synth_ek, llm_planner=planner_ek, tools=[], hybrid_retriever=rec_empty)
        out_ek = agent_ek.invoke(create_initial_state("missing", "sys"))
        assert out_ek["messages"][-1].content == CANONICAL_ABSTENTION
        assert len(synth_ek.calls) == 0

        # 4. Valid empty-keep Selector with NO gap_queries abstains immediately without dumping Stage 1 noise.
        rec_no_gap = _FakePoolRetriever([_sample_pool()])
        planner_ng = _ScriptedLLM([
            json.dumps({"intent": "general", "facets": ["f"], "queries": [{"q": "q1", "scope": "medical"}]}),
            json.dumps({"keep_sections": [], "keep_tables": [], "gap_queries": []}),
        ])
        synth_ng = _ScriptedLLM(["SHOULD_NOT_RUN"])
        agent_ng = create_clinical_agent(llm=synth_ng, llm_tool_free=synth_ng, llm_planner=planner_ng, tools=[], hybrid_retriever=rec_no_gap)
        out_ng = agent_ng.invoke(create_initial_state("kubernetes hpa yaml", "sys"))
        assert out_ng["messages"][-1].content == CANONICAL_ABSTENTION
        assert len(synth_ng.calls) == 0

    def test_hybrid_fast_path_threshold_and_stage0_closings(self, monkeypatch):
        import clinref.data.tools as tools_mod
        from clinref.core.router import small_talk
        from clinref.core.quantities import extract_quantities
        from clinref.data.html_parser import html_to_markdown

        monkeypatch.setattr(tools_mod, "_db", object())

        # Hybrid fast-path triggers on high cosine (>=0.86) even with >2 facets and multi_token match.
        pool_hi = _sample_pool(match_type="multi_token", max_sim=0.88)
        planner_hi = _ScriptedLLM([
            json.dumps({"intent": "dosing", "facets": ["a", "b", "c", "d"], "queries": [{"q": "vancomycin dosing", "scope": "drug"}]}),
        ])
        synth_hi = _ScriptedLLM(["**Ok.**"])
        agent_hi = create_clinical_agent(llm=synth_hi, llm_tool_free=synth_hi, llm_planner=planner_hi, tools=[], hybrid_retriever=_FakePoolRetriever([pool_hi]))
        out_hi = agent_hi.invoke(create_initial_state("vancomycin", "sys"))
        assert out_hi["telemetry"]["fast_path_skipped_selector"] is True
        assert len(planner_hi.calls) == 1

        # Hybrid fast-path does NOT trigger below 0.86.
        pool_lo = _sample_pool(match_type="multi_token", max_sim=0.85)
        planner_lo = _ScriptedLLM([
            json.dumps({"intent": "dosing", "facets": ["a", "b", "c"], "queries": [{"q": "amiodarone dose", "scope": "drug"}]}),
            json.dumps({"keep_sections": ["S1"], "keep_tables": [], "gap_queries": []}),
        ])
        synth_lo = _ScriptedLLM(["**Ok.**"])
        agent_lo = create_clinical_agent(llm=synth_lo, llm_tool_free=synth_lo, llm_planner=planner_lo, tools=[], hybrid_retriever=_FakePoolRetriever([pool_lo]))
        out_lo = agent_lo.invoke(create_initial_state("amiodarone", "sys"))
        assert out_lo["telemetry"]["fast_path_skipped_selector"] is False
        assert len(planner_lo.calls) == 2

        # Stage 0 closings without swallowing clinical prefixes.
        assert small_talk("Thanks for your help!") is True
        assert small_talk("Appreciate it, bye") is True
        assert small_talk("Good morning, acute pericarditis rx?") is False
        assert small_talk("HIT workup") is False

        # SDI lookup table stripping (prevents 148929 PREVENT zip dump) & bolded-unit / wks quantity normalization.
        stripped = html_to_markdown('<p>Formula</p><table><tr><td id="sdi1">00501 00544 01005</td></tr></table>')
        assert "00501" not in stripped and "Formula" in stripped
        assert "5.1 mg/kg/day" in extract_quantities("max 5.1 mg/kg/**day**")
        assert "20 weeks" in extract_quantities("pregnant 20 wks")

        # Adjacent bold tag merging (Lexidrug seams like Clonidine 9285 "0.</b>\n<b>025 mg").
        merged = html_to_markdown(
            "<p><b>Vasomotor (0.</b>\n  <b>025 mg tablet [</b>\n  <b>Canadian product])</b></p>"
            "<p><b>Oral</b>\n  <b>:</b> Immediate</p>"
            "<p><b>dose is 20</b>\n  <b>mg every</b></p>"
        )
        assert "0.025 mg tablet [Canadian product]" in merged
        assert "**Oral:** Immediate" in merged
        assert "**dose is 20 mg every**" in merged
        assert "0.025 mg" in extract_quantities(merged)


class TestZeroRebuildUtdassetHints:
    def test_extract_inline_table_ids_and_non_serialized_private_attrs(self):
        from clinref.data.tools import TopicSectionsResponse, extract_inline_table_ids

        html = (
            '<a class="graphic graphic_table graphicRef82213">table 1</a>'
            "<a class='graphicRef72026 graphic_table'>table 2</a>"
            '<a class="graphic graphic_table graphicRef57469">boilerplate</a>'
            '<a class="graphic graphic_picture graphicRef145615">picture 1</a>'
            '<a class="graphic graphic_table graphicRef999999">orphan</a>'
            '<a class="graphic graphic_table graphicRef82213">dup</a>'
        )
        assert extract_inline_table_ids(html, {"82213", "72026", "57469"}) == ["82213", "72026"]

        resp = TopicSectionsResponse(topicId="6704", topicTitle="Pleural fluid eosinophilia", sectionTitles={"H3": "DDx"}, markdown="x")
        resp._inline_table_ids = {"H3": ["82213"]}
        resp._related_topics = [{"id": "5715", "subtype": "medical_review"}]
        resp._related_calc_ids = ["93393"]
        dumped = resp.model_dump_json()
        assert "_inline_table_ids" not in dumped
        assert "_related_topics" not in dumped
        assert "_related_calc_ids" not in dumped

    def test_materialize_candidates_inline_tables_related_consensus_and_calcs(self):
        from types import SimpleNamespace
        from clinref.data.tools import GraphicContentResponse, TopicOverviewResponse, TopicSectionsResponse
        from clinref.embeddings.hybrid import KIND_SECTION, KIND_TABLE, VectorHit, _materialize_candidates

        def _sec_resp(tid, ttitle, sid, heading, body, inline=None, rel=None, calcs=None):
            r = TopicSectionsResponse(
                topicId=tid,
                topicTitle=ttitle,
                sectionTitles={sid: heading},
                markdown=f"=== Section: {sid} ===\n{body}",
            )
            r._inline_table_ids = inline or {}
            r._related_topics = rel or []
            r._related_calc_ids = calcs or []
            return r

        sec_map = {
            "6986": _sec_resp(
                "6986", "Pulmonary nodule", "H3", "DDx", "Benign vs malignant etiologies.",
                inline={"H3": ["62644", "99111"]},
                rel=[
                    {"id": "3117", "subtype": "medical_review"},
                    {"id": "4330", "subtype": "medical_basics"},
                    {"id": "5555", "subtype": "drug_general"},
                ],
                calcs=["93393"],
            ),
            "3117": _sec_resp(
                "3117", "GPA and MPA", "H1", "Manifestations", "GPA lung nodules.",
                rel=[{"id": "4330", "subtype": "medical_basics"}],
            ),
            "4330": _sec_resp(
                "4330", "GPA Respiratory", "H2", "Evaluation", "Evaluate ANCA.",
                rel=[
                    {"id": "3117", "subtype": "medical_review"},
                    {"id": "5555", "subtype": "drug_general"},
                ],
            ),
            "5555": _sec_resp(
                "5555", "Cyclophosphamide", "H1", "Dosing", "Alkylating agent.",
                rel=[{"id": "3117", "subtype": "drug_dxy_dosage_form"}],
            ),
        }

        class FakeTool:
            def __init__(self, fn):
                self.fn = fn
            def invoke(self, args):
                return self.fn(args)

        tools_mod = SimpleNamespace(
            get_topic_sections_text=FakeTool(lambda a: sec_map[a["topic_id"]]),
            get_topic_overview=FakeTool(lambda a: TopicOverviewResponse(
                topicId=a["topic_id"], title="Calculator: SPN", topicType="calc", markdown="=== Calculator: SPN ===\nInputs."
            )),
            get_graphic_content=FakeTool(lambda a: GraphicContentResponse(
                graphicId=a["graphic_id"], title=f"Table {a['graphic_id']}", markdown="| A | B |\n|---|---|"
            )),
        )
        chosen_secs = [
            ("q", VectorHit(id="6986#H3", score=0.75, topic_id="6986", section_id="H3", title="Pulmonary nodule", heading="DDx", kind=KIND_SECTION)),
            ("q", VectorHit(id="3117#H1", score=0.75, topic_id="3117", section_id="H1", title="GPA and MPA", heading="Manifestations", kind=KIND_SECTION)),
            ("q", VectorHit(id="4330#H2", score=0.75, topic_id="4330", section_id="H2", title="GPA Respiratory", heading="Evaluation", kind=KIND_SECTION)),
            ("q", VectorHit(id="5555#H1", score=0.75, topic_id="5555", section_id="H1", title="Cyclophosphamide", heading="Dosing", kind=KIND_SECTION)),
        ]
        chosen_tbls = [
            ("q", VectorHit(id="62644", score=0.72, topic_id="6986", title="Categories", kind=KIND_TABLE), True),
        ]

        secs, tbls, stats = _materialize_candidates(
            chosen_secs, chosen_tbls, tools_mod=tools_mod,
            topic_title_by_id={}, topic_subtype_by_id={}, m1_parent_by_gid={},
            want_inline_tables=True, allow_drugs=False, need_calculator=True,
        )
        t62644 = next(t for t in tbls if t.graphic_id == "62644")
        assert t62644.score == pytest.approx(0.76, abs=1e-4)
        assert stats["inline_tables_added"] == 1
        assert any(t.graphic_id == "99111" and t.parent_topic_id == "6986" for t in tbls)

        by_tid = {s.topic_id: s for s in secs}
        assert stats["related_boosted_topics"] == 1  # only 3117 (2x medical_review); 4330 medical_basics & 5555 drug excluded
        assert by_tid["3117"].score == pytest.approx(0.78, abs=1e-4)
        assert by_tid["4330"].score == pytest.approx(0.75, abs=1e-4)
        assert by_tid["5555"].score == pytest.approx(0.75, abs=1e-4)

        assert stats["linked_calcs_added"] == 1
        assert "93393" in by_tid and by_tid["93393"].section_id == "FULL"

        secs2, _, stats2 = _materialize_candidates(
            chosen_secs, chosen_tbls, tools_mod=tools_mod,
            topic_title_by_id={}, topic_subtype_by_id={}, m1_parent_by_gid={},
            want_inline_tables=True, allow_drugs=False, need_calculator=False,
        )
        assert stats2["linked_calcs_added"] == 0
        assert not any(s.topic_id == "93393" for s in secs2)

        assert candidate_sections_for_plan("treatment", 2) == 36
        assert candidate_sections_for_plan("treatment", 3) == 48
        assert candidate_sections_for_plan("ddx", 1) == 48
        assert DEFAULT_MAX_INLINE_TABLES == 8

    def test_real_db_extracts_inline_tables_and_related_calcs(self):
        from clinref.data.database import ClinRefDatabase
        import clinref.data.tools as tools_mod
        from clinref.paths import PROJECT_ROOT

        if not (PROJECT_ROOT / "utdasset.sqlite").exists():
            pytest.skip("utdasset.sqlite missing")
        db = ClinRefDatabase(PROJECT_ROOT)
        try:
            tools_mod.init_tools(db)
            r6704 = tools_mod.get_topic_sections_text.func(topic_id="6704", section_ids=["H3"])
            assert "82213" in r6704._inline_table_ids.get("H3", [])
            assert "72026" in r6704._inline_table_ids.get("H3", [])
            r6986 = tools_mod.get_topic_sections_text.func(topic_id="6986", section_ids=["H3"])
            assert "62644" in r6986._inline_table_ids.get("H3", [])
            assert "93393" in r6986._related_calc_ids
        finally:
            db.close()

    def test_fanout_lexical_only_promotes_calculator_even_when_sections_full(self):
        from clinref.embeddings.hybrid import fanout_lexical_only

        class _FakeTools:
            @staticmethod
            def infer_topic_type(title: str) -> str:
                return "calc" if title.lower().startswith("calculator:") else "medical"

            class _Resp:
                def __init__(self, tid: str, title: str, md: str):
                    self.topicId = tid
                    self.topicTitle = title
                    self.sectionTitles = {"FULL": title}
                    self.markdown = md
                    self._inline_table_ids = {}
                    self._related_topics = []
                    self._related_calc_ids = []

                def model_dump(self):
                    return {"topicId": self.topicId, "topicTitle": self.topicTitle, "sectionTitles": self.sectionTitles, "markdown": self.markdown}

                def model_dump_json(self):
                    import json
                    return json.dumps(self.model_dump())

            class _Tool:
                def __init__(self, fn):
                    self.func = fn

                def invoke(self, args):
                    return self.func(**args)

            get_topic_sections_text = _Tool(lambda topic_id, section_ids: _FakeTools._Resp(
                topic_id,
                "Calculator: Cockcroft-Gault" if topic_id == "13496" else "Assessment of kidney function",
                "Estimated_creatinine_clearance = Sex * ((140 - Age) / (Serum_creatinine)) * (Weight / 72)" if topic_id == "13496" else "=== Section: H1 ===\nBody text.",
            ))
            get_graphic_content = _Tool(lambda graphic_id: _FakeTools._Resp(graphic_id, "Table", "| a | b |"))
            get_topic_overview = _Tool(lambda topic_id: _FakeTools._Resp(topic_id, "Calc", "Formula"))

        class _FakeDb:
            def search_topics_detailed(self, query: str, limit: int = 25):
                return {
                    "match_type": "multi_token",
                    "results": [
                        {"id": "13496", "title": "Calculator: Creatinine clearance estimate by Cockcroft-Gault equation"},
                        {"id": "2359", "title": "Assessment of kidney function"},
                    ],
                    "matched_sections": [
                        {"topicId": "2359", "sectionId": f"H{i}", "topicTitle": "Assessment of kidney function", "heading": f"S{i}", "topicSubtype": "medical_review"}
                        for i in range(1, 5)
                    ],
                    "matched_tables": [],
                }

        pool = fanout_lexical_only(
            [{"q": "Cockcroft-Gault creatinine clearance", "scope": "medical", "want_tables": False}],
            _FakeDb(),
            intent="dosing",
            need_calculator=True,
            tools_mod=_FakeTools,
        )
        assert any(s.topic_id == "13496" and s.section_id == "FULL" for s in pool.sections)

        pool_no_calc = fanout_lexical_only(
            [{"q": "Cockcroft-Gault creatinine clearance", "scope": "medical", "want_tables": False}],
            _FakeDb(),
            intent="dosing",
            need_calculator=False,
            tools_mod=_FakeTools,
        )
        assert not any(s.topic_id == "13496" for s in pool_no_calc.sections)

    def test_round_robin_strict_cap_strict_table_cap_and_lexical_backfill_parity(self):
        from clinref.embeddings.hybrid import KIND_SECTION, VectorHit, _round_robin_sections, fanout_lexical_only

        # 1. allow_deferred_backfill=False enforces max_per_topic=1 strictly.
        hits = [
            ("q", VectorHit(id=f"100#H{i}", score=0.9 - i * 0.01, topic_id="100", section_id=f"H{i}", kind=KIND_SECTION))
            for i in range(1, 5)
        ]
        strict_picked = _round_robin_sections([], [hits], max_total=4, max_per_topic=1, allow_deferred_backfill=False)
        assert len(strict_picked) == 1

        # 2. fanout_lexical_only filters handouts/drugs, caps backfill at raw_lex[:3] / len(q_secs) >= 6,
        # honors want_tables=False even on ddx, and enforces strict_table_cap.
        class _FakeTools:
            @staticmethod
            def infer_topic_type(title: str) -> str:
                return "drug" if "drug information" in title.lower() else "medical"

            class _Resp:
                def __init__(self, tid, title, md, inline=None):
                    self.topicId = tid
                    self.topicTitle = title
                    self.sectionTitles = {f"H{i}": f"S{i}" for i in range(1, 5)}
                    self.markdown = md
                    self._inline_table_ids = inline or {}
                    self._related_topics = []
                    self._related_calc_ids = []

                def model_dump(self):
                    return {"topicId": self.topicId, "topicTitle": self.topicTitle, "sectionTitles": self.sectionTitles, "markdown": self.markdown}

                def model_dump_json(self):
                    return json.dumps(self.model_dump())

            class _Tool:
                def __init__(self, fn):
                    self.fn = fn

                def invoke(self, args):
                    return self.fn(**args)

            get_topic_sections_text = _Tool(lambda topic_id, section_ids: _FakeTools._Resp(
                topic_id,
                f"Topic {topic_id}",
                "\n\n".join(f"=== Section: {sid} ===\nBody {sid}" for sid in section_ids),
                inline={"H1": ["2", "3", "4"]},
            ))
            get_graphic_content = _Tool(lambda graphic_id: _FakeTools._Resp(graphic_id, f"Table {graphic_id}", "| a | b |"))
            get_topic_overview = _Tool(lambda topic_id: _FakeTools._Resp(topic_id, f"Topic {topic_id}", "x"))

        class _FakeDb:
            def search_topics_detailed(self, query: str, limit: int = 25):
                return {
                    "match_type": "multi_token",
                    "results": [
                        {"id": "D1", "title": "Aspirin: Drug information"},
                        {"id": "M1", "title": "Medical 1"},
                        {"id": "M2", "title": "Medical 2"},
                        {"id": "M3", "title": "Medical 3"},
                    ],
                    "matched_sections": [
                        {"topicId": "P1", "sectionId": "H1", "topicTitle": "Handout", "heading": "H", "topicSubtype": "medical_patient"},
                        {"topicId": "D2", "sectionId": "H1", "topicTitle": "Drug", "heading": "H", "topicSubtype": "drug_general"},
                    ],
                    "matched_tables": [{"graphicId": "1", "title": "T1", "parentTopicId": "M1"}],
                }

            def get_topic_outline(self, tid: str) -> str:
                return f'<a href="javascript:appAction({{&quot;section&quot;:&quot;H1&quot;}})">One</a><a href="javascript:appAction({{&quot;section&quot;:&quot;H2&quot;}})">Two</a>'

        pool = fanout_lexical_only(
            [{"q": "q", "scope": "medical", "want_tables": True}],
            _FakeDb(),
            intent="ddx",
            max_candidate_sections=4,
            max_candidate_tables=2,
            max_sections_per_topic=1,
            allow_deferred_backfill=False,
            strict_table_cap=True,
            tools_mod=_FakeTools,
        )
        tids = {s.topic_id for s in pool.sections}
        assert "D1" not in tids and "D2" not in tids and "P1" not in tids and "M3" not in tids
        assert len(pool.tables) == 2

        no_tbl = fanout_lexical_only(
            [{"q": "q", "scope": "medical", "want_tables": False}],
            _FakeDb(),
            intent="ddx",
            max_candidate_sections=4,
            max_candidate_tables=2,
            max_sections_per_topic=1,
            allow_deferred_backfill=False,
            strict_table_cap=True,
            tools_mod=_FakeTools,
        )
        assert no_tbl.tables == []

    def test_p0_p2_retrieval_fixes_parity(self, monkeypatch):
        import clinref.data.tools as tools_mod
        from clinref.agent.planner import _is_transient_error
        from clinref.agent.prompts import CANONICAL_ABSTENTION
        from clinref.embeddings.hybrid import (
            PlannedCandidateSection,
            VectorHit,
            _compact_section_preview,
            _compact_table_preview,
            _deduplicate_drug_monograph_sections,
            _round_robin_tables,
        )

        # is_transient_error rejects numeric IDs/doses and matches HTTP status phrases.
        for msg in (
            "Failed to parse topic 50034 payload",
            "Invalid dose 500 mg in schema",
            "Max output length 4296 exceeded",
            "Unknown model id: llama-504b",
            "Topic 502 not found in database",
        ):
            assert _is_transient_error(RuntimeError(msg)) is False, msg
        for msg in ("HTTP 429 Too Many Requests", "status=503", "Server returned 502", "504 Gateway Timeout"):
            assert _is_transient_error(RuntimeError(msg)) is True, msg

        # extract_inline_table_ids captures ALL graphicRef tokens per graphic_table anchor.
        html = '<a class="graphic graphic_table graphicRef79290 graphicRef56826">table 2A-B</a>'
        assert tools_mod.extract_inline_table_ids(html, {"79290", "56826"}) == ["79290", "56826"]

        # Section & table previews preserve body and footnote tail.
        long_parent = "[Parent context — Overview]:\n" + ("Parent intro word " * 60)
        sec_prev = _compact_section_preview(f"{long_parent}\n\nActual clinical dosing is 5 mg twice daily.", 160)
        assert sec_prev.startswith("Actual clinical dosing")
        assert "[Parent context" not in sec_prev

        tbl_md = (
            "### Graphic Table: Abx\n\n| Drug | Dose |\n|---|---|\n"
            + ("| Amoxicillin | 500 mg PO TID |\n" * 40)
            + "Caution: Adjust dose in severe renal impairment."
        )
        tbl_prev = _compact_table_preview(tbl_md, 560)
        assert tbl_prev.startswith("| Drug | Dose |")
        assert " ... " in tbl_prev
        assert "severe renal impairment" in tbl_prev

        # Score-sorted table merge with M1 + 0.03 boost.
        m1 = [("q", VectorHit(id="52349", score=0.75, kind=2), True)]
        sem = [[("q", VectorHit(id="59746", score=0.90, kind=2), False), ("q", VectorHit(id="60001", score=0.77, kind=2), False)]]
        assert [x[1].id for x in _round_robin_tables(m1, sem, max_total=4)] == ["59746", "52349", "60001"]

        # Drug monograph dedup (identical/near-identical F-ID merged, distinct kept, tie favors drug_general).
        body = "Infants, Children, and Adolescents: IV 50 mg/kg/dose; max 2,000 mg/dose."
        deduped = _deduplicate_drug_monograph_sections([
            PlannedCandidateSection("S1", "9585", "Drug", "drug_general", "F191093", "Peds", body[:40], 0.85, "q", body),
            PlannedCandidateSection("S2", "12982", "Drug P", "drug_pediatric", "F191093", "Peds", body[:40], 0.89, "q", body + " Ref."),
            PlannedCandidateSection("S3", "9585", "Drug", "drug_general", "F200", "Other", "Adult", 0.80, "q", "Adult only 100 mg PO daily."),
            PlannedCandidateSection("S4", "12982", "Drug P", "drug_pediatric", "F200", "Other", "Neo", 0.80, "q", "Neonate gestational age under 28 weeks protocol."),
        ])
        assert [s.key for s in deduped] == ["S1", "S2", "S3"]
        assert deduped[0].topic_id == "12982"

        # Low-sim empty-keep suppresses gap-fill and does NOT trigger selector fallback.
        monkeypatch.setattr(tools_mod, "_db", object())
        ood_pool = _sample_pool(match_type="anchor_fallback", max_sim=0.73)
        planner_ood = _ScriptedLLM([
            json.dumps({"intent": "general", "facets": ["k8s"], "queries": [{"q": "k8s", "scope": "both"}]}),
            json.dumps({"keep_sections": [], "keep_tables": [], "gap_queries": [{"q": "kubernetes hpa", "scope": "medical"}]}),
        ])
        synth_ood = _ScriptedLLM(["SHOULD_NOT_RUN"])
        agent_ood = create_clinical_agent(llm=synth_ood, llm_tool_free=synth_ood, llm_planner=planner_ood, tools=[], hybrid_retriever=_FakePoolRetriever([ood_pool]))
        out_ood = agent_ood.invoke(create_initial_state("kubernetes hpa yaml", "sys"))
        assert out_ood["messages"][-1].content == CANONICAL_ABSTENTION
        assert len(synth_ood.calls) == 0
        assert "gap_fill" not in out_ood["telemetry"]

        # Fast-path keeps up to 12 sections (not truncated at 8).
        many_secs = [
            PlannedCandidateSection(f"S{i}", f"T{i}", f"Topic {i}", "medical_review", "H1", f"Sec {i}", f"Body {i}", 0.88, "clonidine", f"Body {i}.")
            for i in range(1, 16)
        ]
        fp_pool = PlannedCandidatePool(
            sections=many_secs, tables=[], topics=[], search_records=[],
            telemetry={"mode": "hybrid", "per_query": [{"match_type": "exact", "max_topic_sim": 0.90}]},
        )
        planner_fp = _ScriptedLLM([json.dumps({"intent": "general", "facets": ["drug"], "queries": [{"q": "clonidine", "scope": "drug"}]})])
        synth_fp = _ScriptedLLM(["**Done.**"])
        agent_fp = create_clinical_agent(llm=synth_fp, llm_tool_free=synth_fp, llm_planner=planner_fp, tools=[], hybrid_retriever=_FakePoolRetriever([fp_pool]))
        out_fp = agent_fp.invoke(create_initial_state("clonidine", "sys"))
        assert out_fp["telemetry"]["fast_path_skipped_selector"] is True
        assert len(out_fp["turn_context"]["fetched_sections"]) == 12
