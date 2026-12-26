"""Unit tests for Plan-Then-Retrieve helpers, subtype priors, and planned orchestrator mode."""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest
from langchain_core.messages import AIMessage, HumanMessage, SystemMessage

from clinref.agent.orchestrator import create_clinical_agent, create_initial_state
from clinref.agent.planner import (
    PlannedQuery,
    RatePacer,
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
                "facets": ["immunosuppression", "brain lesions", "lung masses"],
                "queries": [
                    {"q": "opportunistic CNS infection", "scope": "medical", "want_tables": True},
                    {"q": "opportunistic CNS infection", "scope": "medical"},  # dedup
                    {"q": "pulmonary nodules differential diagnosis", "scope": "invalid"},
                ],
                "need_drug_monographs": False,
                "need_calculator": False,
            }),
            fallback_query="raw vignette",
        )
        assert plan.raw_ok is True
        assert plan.intent == "ddx"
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
                "gap_queries": [{"q": "aspergillosis CNS", "scope": "medical"}, {"q": "sarcoidosis"}, {"q": "extra"}],
            }),
            valid_section_keys={"S1", "S2"},
            valid_table_keys={"T1"},
            max_sections=12,
            max_tables=6,
            max_gaps=2,
        )
        assert dec.raw_ok is True
        assert dec.keep_sections == ("S2", "S1")
        assert dec.keep_tables == ("T1",)
        assert len(dec.gap_queries) == 2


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
            secs, tbls, max_total_chars=3000, max_section_chars=1200, max_table_chars=1000
        )
        assert stats.dropped_stubs == 1
        assert stats.total_chars <= 3000
        assert len(out_s) >= 1
        assert len(out_t) == 1
        assert out_s[0].content_snippet.endswith("[... truncated for evidence budget ...]")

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
            retrieval_mode="planned",
        )
        out = agent.invoke(create_initial_state("ddx 49yo steroids vasculitis brain lung", "sys"))
        sec_ids = [s["topic_id"] for s in out["turn_context"]["fetched_sections"]]
        assert "3117" in sec_ids
        assert "5514" in sec_ids
        assert "9999" not in sec_ids  # selector successfully evicted noise!
        assert out["turn_context"]["graphic_ids"] == ["67943"]
        assert len(planner_llm.calls) == 2  # plan + select
        assert len(synth_llm.calls) == 1  # synthesis only
        assert out["decision_telemetry"]["budget"]["total_chars"] > 0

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
            retrieval_mode="planned",
        )
        out = agent.invoke(create_initial_state("apixaban dose", "sys"))
        assert out["decision_telemetry"]["fast_path_skipped_selector"] is True
        assert len(planner_llm.calls) == 1
        assert len(synth_llm.calls) == 1
