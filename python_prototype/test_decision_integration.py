"""Comprehensive tests for Gemini Decisions API (`gemini-decision-2`) integration.

Uses deterministic mock `sdk_client` responses alongside live SQLite DB tools
and full LangGraph workflows — no live Google API key or network access needed.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import pytest
from langchain_core.messages import AIMessage

sys.path.insert(0, str(Path(__file__).parent))

from agent import (
    MAX_RERANK_RETRIEVAL_ROUNDS,
    create_clinical_agent,
    create_initial_state,
)
from database import ClinRefDatabase
from decision_client import (
    DECISION_MODEL_ID,
    DecisionClient,
    audio_block,
    choice_question,
    document_block,
    image_block,
    make_text_blocks,
    noul_question,
    sanitize_question_key,
    score_question,
    text_block,
    video_block,
)
from decision_gates import (
    DecisionConfig,
    OverviewRerankResult,
    RankedItem,
    SearchRerankResult,
    build_prefetched_digest,
    enrich_overview_for_off_mode,
    inject_overview_rerank_into_json,
    inject_rerank_into_tool_json,
    inject_search_rerank_into_json,
    rank_overview_items,
    rank_search_candidates,
)
import run as run_module
from router import CANNED_SMALL_TALK_REPLY
from system_prompt import RETRIEVAL_RERANK_SYSTEM_PROMPT, build_system_prompt
from token_tracker import TokenTracker
from tools import DEFAULT_SEARCH_RESULTS, RERANK_SEARCH_RESULTS, init_tools


DB_DIR = Path(__file__).parent.parent


class FakeDecisionsEndpoint:
    """Scriptable mock matching `google.genai.Client.decisions.create(...)`."""

    def __init__(self, handler):
        self.handler = handler
        self.calls: list[dict[str, Any]] = []

    def create(self, *, model: str, input: Any, questions: dict[str, Any], **kwargs):
        call_record = {
            "model": model,
            "input": input,
            "questions": dict(questions),
        }
        self.calls.append(call_record)
        return self.handler(call_record)


class FakeSdkClient:
    def __init__(self, handler):
        self.decisions = FakeDecisionsEndpoint(handler)


def _noul(prob: float, conf: float = 0.92) -> dict[str, Any]:
    return {"type": "noul", "noul": prob, "confidence": conf}


def _score(score: float, conf: float = 0.9, max_level: int = 3) -> dict[str, Any]:
    top = str(min(max_level, max(0, round(score))))
    probs = {str(i): (0.7 if str(i) == top else 0.1) for i in range(max_level + 1)}
    legend = {str(i): f"Level {i}" for i in range(max_level + 1)}
    return {
        "type": "score",
        "score": score,
        "probabilities": probs,
        "legend": legend,
        "confidence": conf,
    }


def _choice(choice_key: str, probs: dict[str, float], conf: float = 0.91) -> dict[str, Any]:
    return {
        "type": "choice",
        "choice": choice_key,
        "probabilities": probs,
        "confidence": conf,
    }


def _resp(answers: dict[str, Any], input_tokens: int = 320):
    return SimpleNamespace(
        answers=answers,
        usage=SimpleNamespace(
            total_input_tokens=input_tokens,
            total_output_tokens=0,
            total_tokens=input_tokens,
        ),
    )


class ScriptedChatLLM:
    """Minimal scripted chat model supporting `.bind_tools()` and `.invoke()`."""

    def __init__(self, script: list[AIMessage]):
        self._script = list(script)
        self.invocations: list[list[Any]] = []
        self.bound_tools: list[Any] = []

    def bind_tools(self, tools):
        self.bound_tools = list(tools)
        return self

    def invoke(self, messages, config=None):
        self.invocations.append(list(messages))
        if not self._script:
            raise AssertionError("ScriptedChatLLM ran out of scripted responses")
        return self._script.pop(0)


# ── 1. DecisionClient Unit Tests ─────────────────────────────────────────────


class TestDecisionClient:
    def test_sanitize_question_key_rules(self):
        assert sanitize_question_key("sec_0_H 1/2:dose") == "sec_0_H_1_2_dose"
        assert sanitize_question_key("---abc") == "q_---abc"
        assert sanitize_question_key("", prefix="sec", index=4) == "sec_4"
        long_key = sanitize_question_key("x" * 120)
        assert len(long_key) == 64

    def test_make_text_blocks_delimiters(self):
        blocks = make_text_blocks(["Header", "", "Body line\n", "Tail"])
        assert blocks == [
            {"type": "text", "text": "Header\n\n"},
            {"type": "text", "text": "Body line\n"},
            {"type": "text", "text": "Tail"},
        ]

    def test_chunking_over_1000_questions_and_token_tracker(self):
        tracker = TokenTracker()

        def handler(call):
            qs = call["questions"]
            ans = {k: _noul(0.85, 0.9) for k in qs}
            return _resp(ans, input_tokens=100 + len(qs))

        sdk = FakeSdkClient(handler)
        client = DecisionClient(sdk_client=sdk, on_usage=tracker.on_decision_end)

        questions = {f"q_{i}": noul_question(f"Question {i}?") for i in range(1250)}
        batch = client.decide(make_text_blocks(["Evidence block"]), questions)

        assert batch.ok is True
        assert len(sdk.decisions.calls) == 2
        assert len(sdk.decisions.calls[0]["questions"]) == 1000
        assert len(sdk.decisions.calls[1]["questions"]) == 250
        assert len(batch.answers) == 1250
        assert batch.usage.total_output_tokens == 0
        assert batch.usage.total_input_tokens == (100 + 1000) + (100 + 250)

        summary = tracker.get_summary()
        assert summary["decision_calls"] == 2
        assert summary["decision_input_tokens"] == 1450

    def test_choice_and_score_helpers(self):
        def handler(call):
            return _resp(
                {
                    "decision": _choice("b", {"a": 0.1, "b": 0.8, "c": 0.1}),
                    "grade": _score(2.4, conf=0.88, max_level=3),
                    "ok_flag": _noul(0.95, 0.99),
                }
            )

        client = DecisionClient(sdk_client=FakeSdkClient(handler))
        batch = client.decide(
            "Evidence text",
            {
                "decision": choice_question("Pick one", {"a": "A", "b": "B", "c": "C"}),
                "grade": score_question("Rate quality", ["Bad", "Fair", "Good", "Great"]),
                "ok_flag": noul_question("Pass?"),
            },
        )
        assert batch.get_choice("decision").choice == "b"
        sc = batch.get_score("grade")
        assert sc is not None
        assert abs(sc.normalized_score() - (2.4 / 3.0)) < 1e-6
        assert abs(sc.top_level_probability() - 0.7) < 1e-6
        assert batch.get_noul("ok_flag").is_true(0.9)

    def test_v2_default_model_multimodal_bounds_and_validation(self):
        captured: list[dict[str, Any]] = []

        def handler(call):
            captured.append(call)
            return SimpleNamespace(
                answers={
                    "is_damaged": _noul(0.997, 0.997),
                    "is_minor": _noul(0.004, 0.996),
                    "severity": {
                        "type": "score",
                        "score": 1.12,
                        "legend": {"0": "Cosmetic", "1": "Workaround", "2": "Blocked"},
                        "probabilities": {"0": 0.03, "1": 0.83, "2": 0.14},
                        "confidence": 0.73,
                    },
                },
                usage={
                    "total_input_tokens": 580,
                    "input_tokens_by_modality": [
                        {"modality": "text", "tokens": 60},
                        {"modality": "image", "tokens": 520},
                    ],
                    "total_output_tokens": 0,
                    "total_tokens": 580,
                },
            )

        client = DecisionClient(sdk_client=FakeSdkClient(handler), fail_open=False)
        assert DECISION_MODEL_ID == "gemini-decision-2"
        batch = client.decide(
            [
                text_block("Inspect product photo and invoice."),
                image_block("image/jpeg", data="b64img", resolution="ultra_high"),
                document_block(uri="https://example.com/invoice.pdf", resolution="low"),
                audio_block("audio/wav", uri="https://example.com/call.wav"),
                video_block("video/mp4", uri="https://example.com/clip.mp4", resolution="high"),
            ],
            {
                "is_damaged": noul_question("Is item damaged?"),
                "is_minor": noul_question("Is damage cosmetic?"),
                "severity": score_question("Severity", ["Cosmetic", "Workaround", "Blocked"]),
            },
        )
        assert captured[0]["model"] == "gemini-decision-2"
        assert batch.get_noul("is_damaged").noul == pytest.approx(0.997)
        assert batch.get_noul("is_minor").noul == pytest.approx(0.004)
        sev = batch.get_score("severity")
        assert sev.confidence == pytest.approx(0.73)
        assert sev.top_level_probability() == pytest.approx(0.83)
        assert len(batch.usage.input_tokens_by_modality) == 2

        # Validation constraints
        with pytest.raises(ValueError, match="gs://"):
            document_block(uri="gs://bucket/file.pdf")
        with pytest.raises(ValueError, match="ultra_high"):
            video_block("video/mp4", uri="https://example.com/v.mp4", resolution="ultra_high")
        with pytest.raises(ValueError, match="octet-stream"):
            image_block("application/octet-stream", data="abc")
        with pytest.raises(ValueError, match="non-ASCII"):
            choice_question("Dept", {"bad\u00a0key": "A", "other": "B"})
        # Internal ASCII space is allowed
        valid_choice = choice_question("Dept", {"billing dept": "Billing", "tech support": "Tech"})
        assert valid_choice["type"] == "choice"

    def test_fail_open_and_fail_closed(self):
        def failing_handler(call):
            raise RuntimeError("Decisions endpoint unavailable")

        open_client = DecisionClient(sdk_client=FakeSdkClient(failing_handler), fail_open=True)
        res = open_client.decide("doc", {"q1": noul_question("Check?")})
        assert res.ok is False
        assert "unavailable" in (res.error or "")
        assert open_client.failed_calls == 1

        closed_client = DecisionClient(sdk_client=FakeSdkClient(failing_handler), fail_open=False)
        with pytest.raises(RuntimeError, match="unavailable"):
            closed_client.decide("doc", {"q1": noul_question("Check?")})


# ── 2. Phase 1 Retrieval Acceleration Tests ──────────────────────────────────


class TestRetrievalAcceleration:
    def test_rank_search_candidates_prioritizes_dosing_and_topics(self):
        def handler(call):
            answers = {
                "requires_drug_monograph": _noul(0.94, 0.96),
                "requires_table_data": _noul(0.81, 0.88),
            }
            for k, q in call["questions"].items():
                if k.startswith("topic_"):
                    answers[k] = _score(2.9 if "apixaban" in q["instructions"].lower() else 1.1)
            return _resp(answers)

        client = DecisionClient(sdk_client=FakeSdkClient(handler))
        rerank = rank_search_candidates(
            client,
            "What is the apixaban dose for atrial fibrillation with CrCl 30?",
            [
                {"id": "1001", "title": "Epidemiology of atrial fibrillation"},
                {"id": "15505", "title": "Apixaban: Drug information"},
            ],
        )
        assert rerank.ok is True
        assert rerank.requires_drug_monograph is True
        assert rerank.requires_table_data is True
        assert rerank.ranked_topics[0].id == "15505"
        assert "15505" in rerank.hint

    def test_rank_overview_items_calc_bypass_makes_zero_calls(self):
        sdk = FakeSdkClient(lambda c: _resp({}))
        client = DecisionClient(sdk_client=sdk)
        res = rank_overview_items(
            client,
            "Calculate Wells score",
            topic_id="calc1",
            topic_title="Wells calculator",
            topic_type="calc",
            sections=[{"id": "H1", "title": "Main"}],
            graphics=[],
            related_topics=[],
        )
        assert res.ok is True
        assert len(sdk.decisions.calls) == 0

    def test_rank_overview_items_against_live_sqlite_db(self):
        db = ClinRefDatabase(db_dir=DB_DIR)
        try:
            tools_list = init_tools(db)
            overview_tool = next(t for t in tools_list if t.name == "getTopicOverview")
            search_hits = db.search_topics("apixaban atrial fibrillation")
            assert search_hits
            first_id = str(search_hits[0]["id"])
            overview = overview_tool.invoke({"topic_id": first_id}).model_dump()
            assert "sections" in overview and overview["sections"]

            def handler(call):
                ans = {}
                for k, q in call["questions"].items():
                    if k == "needs_drug_monograph":
                        ans[k] = _noul(0.88)
                    elif k.startswith("sec_"):
                        instr = q["instructions"].lower()
                        ans[k] = _score(2.85 if ("dos" in instr or "anticoag" in instr or "therapy" in instr) else 0.7)
                    elif k.startswith("gfx_"):
                        ans[k] = _score(2.5)
                    elif k.startswith("rel_"):
                        ans[k] = _score(2.2)
                return _resp(ans)

            client = DecisionClient(sdk_client=FakeSdkClient(handler))
            rerank = rank_overview_items(
                client,
                "Apixaban dosing for nonvalvular atrial fibrillation",
                topic_id=first_id,
                topic_title=overview.get("title", ""),
                topic_type=overview.get("topicType", "medical"),
                sections=overview.get("sections", []),
                graphics=overview.get("graphics", []),
                related_topics=overview.get("relatedTopics", []),
            )
            assert rerank.ok is True
            assert len(rerank.recommended_section_ids) >= 1
            injected = inject_rerank_into_tool_json(
                json.dumps(overview),
                {"hint": rerank.hint, "recommendedSectionIds": rerank.recommended_section_ids},
            )
            parsed = json.loads(injected)
            assert parsed["decisionRerank"]["recommendedSectionIds"] == rerank.recommended_section_ids
        finally:
            db.close()


# ── 3. Full LangGraph E2E Integration with Retrieval Reranking ───────────────


class TestAgentEndToEndWithDecisions:
    def test_phase1_rerank_and_auto_prefetch_with_no_gate_decision_calls(self):
        db = ClinRefDatabase(db_dir=DB_DIR)
        try:
            tools = init_tools(db)
            overview_tool = next(t for t in tools if t.name == "getTopicOverview")
            hits = db.search_topics("apixaban")
            assert hits
            topic_id = str(hits[0]["id"])
            overview = overview_tool.invoke({"topic_id": topic_id}).model_dump()
            sections = overview.get("sections") or []
            assert len(sections) >= 1
            sec1 = str(sections[0]["id"])

            safe_draft = f"**Clinicians review dosing criteria in {overview.get('title', 'apixaban')}.**"

            decision_calls: list[str] = []

            def sdk_handler(call):
                qs = call["questions"]
                decision_calls.append(",".join(sorted(qs.keys())[:2]))

                # Phase 1: searchTopics rerank
                if "requires_drug_monograph" in qs:
                    ans = {
                        "requires_drug_monograph": _noul(0.92),
                        "requires_table_data": _noul(0.40),
                    }
                    for k, q in qs.items():
                        if k.startswith("topic_"):
                            ans[k] = _score(2.1 if f"id={topic_id}" in q["instructions"].lower() else 0.8)
                    return _resp(ans, input_tokens=200)

                # Phase 1: getTopicOverview rerank + auto-prefetch triggers on sec1
                if any(k.startswith("sec_") for k in qs):
                    ans = {}
                    for k, q in qs.items():
                        if k == "is_topic_relevant":
                            ans[k] = _noul(0.95)
                        elif k == "needs_drug_monograph":
                            ans[k] = _noul(0.2)
                        elif k.startswith("sec_"):
                            ans[k] = _score(2.9 if k.startswith("sec_0_") else 0.5)
                        elif k.startswith("gfx_"):
                            ans[k] = _score(0.5)
                        elif k.startswith("rel_"):
                            ans[k] = _score(0.5)
                    return _resp(ans, input_tokens=300)

                raise AssertionError(f"Unexpected Decision API call outside Phase 1 reranking: {list(qs.keys())}")

            tracker = TokenTracker()
            dec_client = DecisionClient(
                sdk_client=FakeSdkClient(sdk_handler),
                on_usage=tracker.on_decision_end,
            )

            phase1_llm = ScriptedChatLLM(
                [
                    AIMessage(
                        content="",
                        tool_calls=[{"name": "searchTopics", "args": {"query": "apixaban"}, "id": "c1"}],
                    ),
                    AIMessage(
                        content="",
                        tool_calls=[{"name": "getTopicOverview", "args": {"topic_id": topic_id}, "id": "c2"}],
                    ),
                    # Prefetched section sec1 already loaded into TurnContext; finish Phase 1 directly
                    AIMessage(content="Evidence complete."),
                ]
            )
            phase2_llm = ScriptedChatLLM([AIMessage(content=safe_draft)])

            system_prompt = build_system_prompt()
            cfg = DecisionConfig.rerank(auto_prefetch=True)
            cfg.top_k_sections = 1
            agent = create_clinical_agent(
                tools=tools,
                system_prompt=system_prompt,
                callbacks=[tracker],
                llm_with_tools=phase1_llm,
                llm_tool_free=phase2_llm,
                decision_client=dec_client,
                decision_config=cfg,
            )

            final = agent.invoke(
                create_initial_state("Apixaban guidance?", system_prompt),
                config={"callbacks": [tracker]},
            )

            assert final["validation_result"]["passed"] is True
            assert any(sec["section_id"] == sec1 for sec in final["turn_context"]["fetched_sections"])
            assert any("decisionRerank" in res for res in final["turn_context"]["tool_results"])
            overview_calls = [
                c for c in final["turn_context"]["tool_calls"]
                if c["tool_name"] == "getTopicOverview"
            ]
            assert overview_calls and "autoPrefetched" in overview_calls[0]["result"]
            assert "search_reranks" in final["decision_telemetry"]
            assert "overview_reranks" in final["decision_telemetry"]
            # Strictly 2 Decision calls: searchTopics rerank + getTopicOverview rerank (none in Gates 1/2)
            assert tracker.get_summary()["decision_calls"] == 2
            assert tracker.get_summary()["decision_input_tokens"] == 500
        finally:
            db.close()

    def test_small_talk_bypasses_decisions_completely(self):
        sdk = FakeSdkClient(lambda c: _resp({}))
        dec_client = DecisionClient(sdk_client=sdk)
        llm = ScriptedChatLLM([])
        agent = create_clinical_agent(
            llm=llm,
            tools=[],
            system_prompt="sys",
            decision_client=dec_client,
            decision_config=DecisionConfig.rerank(),
        )
        final = agent.invoke(create_initial_state("hello doctor", "sys"))
        assert final["messages"][-1].content == CANNED_SMALL_TALK_REPLY
        assert len(llm.invocations) == 0
        assert len(sdk.decisions.calls) == 0


# ── 4. run.py Decision Wiring & Log Formatting Tests ─────────────────────────


class TestRunAndEvalIntegration:
    def test_run_single_query_with_decision_mode(self, monkeypatch, capsys):
        def sdk_handler(call):
            return _resp({"requires_drug_monograph": _noul(0.9)}, input_tokens=100)

        tracker = TokenTracker()
        dec_client = DecisionClient(sdk_client=FakeSdkClient(sdk_handler), on_usage=tracker.on_decision_end)
        client, cfg = run_module._resolve_decision_runtime(
            "rerank", True, tracker, decision_client=dec_client
        )
        assert client is dec_client
        assert cfg is not None and cfg.enable_retrieval_rerank is True and cfg.auto_prefetch is True
        assert DecisionConfig.from_mode("off") is None
        with pytest.raises(ValueError, match="Unknown decision mode"):
            DecisionConfig.from_mode("full")

        # Smoke run.run_single_query on small talk with decision_mode='rerank'
        fake_llm = ScriptedChatLLM([])
        monkeypatch.setattr(run_module, "create_llm", lambda provider, model, api_key, **kw: fake_llm)
        monkeypatch.setattr(run_module, "resolve_api_key", lambda provider: "fake-key")
        run_module.run_single_query(
            "hi there",
            "openai",
            "gpt-4o",
            str(DB_DIR),
            decision_mode="rerank",
            decision_prefetch=True,
            decision_client=dec_client,
        )
        captured = capsys.readouterr().out
        assert CANNED_SMALL_TALK_REPLY in captured

    def test_runtime_log_formatters_and_token_summary(self, capsys):
        import json as _json

        search_payload = _json.dumps(
            {
                "query": "apixaban",
                "results": [
                    {"id": "85642", "title": "Apixaban: Drug information"},
                    {"id": "15035", "title": "Atrial fibrillation overview"},
                ],
                "decisionRerank": {
                    "requiresDrugMonograph": True,
                    "requiresTableData": False,
                    "hint": "Apixaban: Drug information (85642) matches dosing query.",
                },
            }
        )
        search_lines = run_module._format_tool_log_lines(search_payload, 0.42)
        assert "searchTopics('apixaban') -> 2 hits" in search_lines[0]
        assert "[Tool | 0.42s]" in search_lines[0]
        assert "[Decision Rerank]" in search_lines[1]
        assert "needsDrugMonograph=True" in search_lines[1]

        overview_payload = _json.dumps(
            {
                "topicId": "85642",
                "title": "Apixaban: Drug information",
                "topicType": "drug",
                "sections": [{"id": "F1", "title": "-Dosing: Adult"}],
                "graphics": [{"id": "G1", "isTable": True}],
                "decisionRerank": {
                    "recommendedSectionIds": ["F1"],
                    "recommendedGraphicIds": ["G1"],
                    "autoPrefetched": True,
                    "prefetchedSectionsMarkdown": "x" * 1200,
                    "prefetchedTablesMarkdown": "y" * 350,
                },
            }
        )
        ov_lines = run_module._format_tool_log_lines(overview_payload, 1.15)
        assert "getTopicOverview(85642 'Apixaban: Drug information', type=drug) -> 1 sections, 1 tables" in ov_lines[0]
        assert "picked 1 sections: F1 (Dosing: Adult)" in ov_lines[1]
        assert "1 tables: G1" in ov_lines[1]
        assert "[Auto-Prefetch] loaded 1 sections (1,200 chars) + 1 tables (350 chars)" in ov_lines[2]

        sec_payload = _json.dumps(
            {
                "topicId": "85642",
                "sectionTitles": {"F1": "Dosing: Adult"},
                "markdown": "5 mg twice daily",
                "invalidSections": ["BAD"],
            }
        )
        sec_lines = run_module._format_tool_log_lines(sec_payload, 0.08)
        assert "getTopicSectionsText(topic=85642) -> 1 sections (16 chars): F1 (Dosing: Adult)" in sec_lines[0]
        assert "invalidSections=['BAD']" in sec_lines[1]

        err_lines = run_module._format_tool_log_lines(_json.dumps({"error": "Not found"}), 0.03)
        assert "[Tool ERROR | 0.03s] Not found" in err_lines[0]

        g1_pass = run_module._format_gate1_lines(
            {
                "validation_result": {"passed": True},
                "turn_context": {"fetched_sections": [("85642", "F1")], "graphic_ids": []},
            },
            0.01,
        )
        assert "[Gate 1 | 0.01s] PASSED (1 sections, 0 tables)" in g1_pass[0]

        g1_block = run_module._format_gate1_lines(
            {
                "validation_result": {"passed": False, "blocked_reason": "Need drug dosing section"},
                "turn_context": {"fetched_sections": [], "graphic_ids": []},
            },
            0.02,
        )
        assert "[Gate 1 | 0.02s] BLOCKED: Need drug dosing section" in g1_block[0]

        g2_lines = run_module._format_gate2_lines(
            {
                "passed": False,
                "topic_refs": [("85642", "F1")],
                "graphic_refs": [],
                "blocked_reason": "Unverified dose detected",
                "warnings": ["Missing renal note"],
            },
            0.04,
        )
        assert "[Gate 2 | 0.04s] Validation: BLOCKED (refs: 1 sections, 0 tables)" in g2_lines[0]
        assert "Blocked: Unverified dose detected" in g2_lines[1]
        assert "Warning: Missing renal note" in g2_lines[2]

        tracker = TokenTracker()
        for tok in (1200, 2300):
            tracker.on_decision_end(tok)
        tracker.print_summary(elapsed_seconds=12.34)
        out = capsys.readouterr().out
        assert "Elapsed:        12.34s" in out
        assert "Decision calls: 2" in out
        assert "Decision in:    3,500 (0 out, ~$0.0004)" in out


def test_rank_overview_default_section_and_table_limits():
    cfg = DecisionConfig()
    assert cfg.top_k_sections == 10
    assert cfg.top_k_tables == 4

    def handler(call):
        qs = call["questions"]
        answers = {}
        for k in qs:
            if k == "needs_drug_monograph":
                answers[k] = _noul(0.2, 0.9)
            else:
                answers[k] = _score(2.6, 0.9)
        return _resp(answers, input_tokens=120)

    client = DecisionClient(sdk_client=FakeSdkClient(handler))
    sections = [{"id": f"S{i}", "title": f"Section {i}"} for i in range(1, 23)]
    graphics = [{"id": f"G{i}", "title": f"Table {i}", "isTable": True} for i in range(1, 11)]
    res = rank_overview_items(
        client,
        "Full treatment & tables?",
        topic_id="999",
        topic_title="Large clinical review",
        topic_type="medical",
        sections=sections,
        graphics=graphics,
        related_topics=[],
        config=cfg,
    )
    assert res.ok
    assert len(res.recommended_section_ids) == 10
    assert len(res.recommended_graphic_ids) == 4


def test_infer_topic_type():
    from tools import infer_topic_type
    assert infer_topic_type("Apixaban: Drug information") == "drug"
    assert infer_topic_type("Amoxicillin (pediatric): Drug information") == "drug"
    assert infer_topic_type("CHA2DS2-VASc score (calculator)") == "calc"
    assert infer_topic_type("GFR Cockcroft-Gault Calculator: Clinical calculation") == "calc"
    assert infer_topic_type("Lab interpretation: Ferritin") == "narrative"
    assert infer_topic_type("Treatment of community-acquired pneumonia in adults") == "medical"


def test_rank_overview_parent_penalty_only_when_child_meets_threshold():
    def handler(call):
        qs = call["questions"]
        answers = {}
        for k in qs:
            if "sec_parent" in k:
                answers[k] = _score(1.9, 0.9)
            elif "sec_child" in k:
                answers[k] = _score(1.6, 0.9)
            else:
                answers[k] = _score(0.5, 0.9)
        return _resp(answers, input_tokens=80)

    client = DecisionClient(sdk_client=FakeSdkClient(handler))
    sections = [
        {"id": "sec_parent", "title": "Initial Blood Pressure Management", "level": 1},
        {"id": "sec_child", "title": "Lifestyle Modifications", "level": 2, "parentId": "sec_parent"},
    ]
    res = rank_overview_items(
        client,
        "How to treat hypertension?",
        topic_id="Topic-HTN",
        topic_title="Hypertension Management",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
        config=DecisionConfig(section_score_threshold=1.8),
    )
    assert res.ok
    # Parent must be retained and recommended because child (1.6) failed threshold (1.8)
    assert res.recommended_section_ids == ["sec_parent"]


def test_inject_overview_rerank_prunes_low_scoring_sections_when_large():
    from decision_gates import OverviewRerankResult, RankedItem, inject_overview_rerank_into_json
    overview_data = {
        "topicId": "Topic-Large",
        "title": "Large Topic",
        "topicType": "medical",
        "sections": [
            {"id": f"S{i}", "title": f"Section {i}", "level": 1}
            for i in range(1, 25)
        ],
        "graphics": [],
    }
    overview_json = json.dumps(overview_data)
    ranked_sections = [
        RankedItem(id="S1", title="Section 1", score=2.8),
        RankedItem(id="S2", title="Section 2", score=2.5),
    ] + [
        RankedItem(id=f"S{i}", title=f"Section {i}", score=0.4)
        for i in range(3, 25)
    ]
    rerank = OverviewRerankResult(
        topic_id="Topic-Large",
        topic_title="Large Topic",
        section_scores=ranked_sections,
        recommended_section_ids=["S1", "S2"],
        ok=True,
    )
    enriched = inject_overview_rerank_into_json(overview_json, rerank, auto_prefetched=True)
    parsed = json.loads(enriched)
    retained_sections = parsed.get("sections", [])
    # Low-scoring sections (< 1.0) are pruned from the 24 sections when len > 15
    assert len(retained_sections) < 24
    assert any(s["id"] == "S1" for s in retained_sections)
    assert any(s["id"] == "S2" for s in retained_sections)


def test_option_a_related_topic_gating():
    def handler(call):
        qs = call["questions"]
        answers = {}
        for k in qs:
            if "rel_high" in k:
                answers[k] = _score(2.9, 0.9)
            elif "rel_borderline" in k:
                answers[k] = _score(2.5, 0.9)
            elif "sec_best" in k:
                answers[k] = _score(2.7, 0.9)
            else:
                answers[k] = _score(1.0, 0.9)
        return _resp(answers, input_tokens=100)

    client = DecisionClient(sdk_client=FakeSdkClient(handler))
    sections = [{"id": "sec_best", "title": "Main treatment", "level": 1}]
    related = [
        {"id": "rel_high", "title": "Critical related topic"},
        {"id": "rel_borderline", "title": "Borderline topic"},
    ]
    res = rank_overview_items(
        client,
        "Critical condition management?",
        topic_id="Topic-Crit",
        topic_title="Critical condition",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=related,
    )
    assert res.ok
    # Both score >= 2.0 (topic_score_threshold), so both are recommended related topics
    assert res.recommended_related_topic_ids == ["rel_high", "rel_borderline"]
    # Option A: rel_high has score 2.9 (>= 2.6 and >= 2.8), so needs_related_topic is True
    assert res.needs_related_topic is True


def test_build_prefetched_digest_caps_and_regimen_preservation():
    long_sec = "=== Section: Regimen ===\n" + ("Extra detail. " * 220)
    digest = build_prefetched_digest(long_sec, None, max_chars=2000)
    assert digest is not None and len(digest) <= 2005  # <= 2000 + ellipsis

    long_tbl = "Table 1 | Dose | Interval\nApixaban | 5 mg | BID\n" + ("Row | val | note\n" * 60)
    drug_digest = build_prefetched_digest(long_sec, long_tbl, max_chars=2500)
    assert drug_digest is not None and len(drug_digest) <= 2505
    assert "Table 1 | Dose | Interval" in drug_digest


def test_inject_search_rerank_partial_prefetch_and_overview_suppression_pruning():
    search_raw = json.dumps({
        "topics": [
            {"id": "T1", "title": "Primary"},
            {"id": "T2", "title": "Secondary"},
        ]
    })
    s_rerank = SearchRerankResult(
        ok=True,
        ranked_topics=[
            RankedItem(id="T1", title="Primary", score=2.9, confidence=0.95, kind="topic"),
            RankedItem(id="T2", title="Secondary", score=2.5, confidence=0.92, kind="topic"),
        ],
        top_topics=[
            RankedItem(id="T1", title="Primary", score=2.9, confidence=0.95, kind="topic"),
            RankedItem(id="T2", title="Secondary", score=2.5, confidence=0.92, kind="topic"),
        ],
        requires_table_data=True,
    )
    injected_search = json.loads(
        inject_search_rerank_into_json(
            search_raw,
            s_rerank,
            auto_chained_topic_ids=["T1", "T2"],
            auto_prefetched=False,
            auto_prefetched_topic_ids=["T1"],
        )
    )
    assert "autoPrefetched" not in injected_search["decisionRerank"]
    assert injected_search["decisionRerank"]["autoPrefetchedTopicIds"] == ["T1"]
    assert "T1" in injected_search["decisionRerank"]["hint"]
    assert "T2" in injected_search["decisionRerank"]["hint"]

    sections = [{"id": f"S{i}", "title": f"Section {i}", "level": 1} for i in range(18)]
    ov_raw = json.dumps({
        "topicId": "T1",
        "topicTitle": "Primary",
        "sections": sections,
        "relatedTopics": [{"id": "REL1", "title": "Adjacent Topic"}],
    })
    ov_rerank = OverviewRerankResult(
        ok=True,
        topic_id="T1",
        topic_title="Primary",
        section_scores=[RankedItem(id="S0", title="Section 0", score=2.8, confidence=0.9, kind="section")]
        + [RankedItem(id=f"S{i}", title=f"Section {i}", score=0.4, confidence=0.9, kind="section") for i in range(1, 18)],
        recommended_section_ids=["S0"],
        recommended_related_topic_ids=["REL1"],
        related_topic_scores=[RankedItem(id="REL1", title="Adjacent Topic", score=2.1, confidence=0.9, kind="related_topic")],
        needs_related_topic=False,
    )
    injected_ov = json.loads(
        inject_overview_rerank_into_json(
            ov_raw,
            ov_rerank,
            auto_prefetched=False,
        )
    )
    assert [s["id"] for s in injected_ov["sections"]] == ["S0"]
    assert injected_ov["decisionRerank"]["needsRelatedTopic"] is False
    assert injected_ov["decisionRerank"]["recommendedRelatedTopics"] == []
    assert "Adjacent Topic" not in injected_ov["decisionRerank"]["hint"]


def test_rank_overview_includes_many_h1s_tables_and_relaxes_table_threshold():
    captured: list[Any] = []

    def handler(call):
        captured.append(call["input"])
        ans: dict[str, Any] = {}
        for k in call["questions"]:
            if k.startswith("gfx_"):
                ans[k] = _score(1.5, 0.9)
            else:
                ans[k] = _score(0.4, 0.9)
        return _resp(ans)

    client = DecisionClient(sdk_client=FakeSdkClient(handler))
    # 20 H1 sections so H1 index 19 (S19) must still appear in input block
    sections = [{"id": f"S{i}", "title": f"Heading {i}", "level": 1} for i in range(20)]
    graphics = [{"id": "G1", "title": "Dosing Summary Table", "subtype": "graphic_table"}]

    # Without search_requires_table_data, default threshold 1.7 filters out score 1.5
    res_strict = rank_overview_items(
        client,
        "What is the dosing table?",
        topic_id="T1",
        topic_title="Topic",
        topic_type="medical",
        sections=sections,
        graphics=graphics,
        related_topics=[],
        search_requires_table_data=False,
    )
    assert res_strict.recommended_graphic_ids == []

    # With search_requires_table_data=True, threshold becomes 1.7 - 0.3 = 1.4 -> includes 1.5
    res_relaxed = rank_overview_items(
        client,
        "What is the dosing table?",
        topic_id="T1",
        topic_title="Topic",
        topic_type="medical",
        sections=sections,
        graphics=graphics,
        related_topics=[],
        search_requires_table_data=True,
    )
    assert res_relaxed.recommended_graphic_ids == ["G1"]
    rendered_text = "\n".join(b["text"] for b in captured[0])
    assert "Heading 19" in rendered_text
    assert "Available Tables:" in rendered_text
    assert "Dosing Summary Table" in rendered_text


def test_agent_rerank_pool_25_to_8_prompt_pending_monograph_and_budget():
    db = ClinRefDatabase(DB_DIR)
    try:
        tools = init_tools(db)
        tool_by_name = {t.name: t for t in tools}
        med_pool = db.search_topics("atrial fibrillation", limit=25)
        drug_pool = db.search_topics("apixaban", limit=15)
        med_topic = next(
            t for t in med_pool
            if t.get("id") and "atrial" in t["title"].lower()
            and tool_by_name["getTopicOverview"].func(str(t["id"])).topicType != "drug"
        )
        drug_topic = next(
            t for t in drug_pool
            if t.get("id") and tool_by_name["getTopicOverview"].func(str(t["id"])).topicType == "drug"
        )

        med_id = str(med_topic["id"])
        drug_id = str(drug_topic["id"])
        reranked_tail_id = str(next(t["id"] for t in reversed(med_pool) if str(t["id"]) != med_id))

        def sdk_handler(call):
            qs = call["questions"]
            if "requires_drug_monograph" in qs:
                ans = {
                    "requires_drug_monograph": _noul(0.90),
                    "requires_table_data": _noul(0.85),
                }
                for k in qs:
                    if k.startswith("topic_"):
                        cand_id = k.rsplit("_", 1)[-1]
                        if cand_id in (med_id, drug_id):
                            ans[k] = _score(2.9, 0.95)
                        elif cand_id == reranked_tail_id:
                            # Below auto-chain threshold (1.5) yet above baseline (1.2) -> proves 25->8 promotion
                            ans[k] = _score(1.45, 0.92)
                        else:
                            ans[k] = _score(1.1, 0.85)
                return _resp(ans)

            ans = {
                "is_topic_relevant": _noul(0.95),
                "needs_drug_monograph": _noul(0.85),
            }
            for k in qs:
                if k in ans:
                    continue
                if k.startswith("sec_0_"):
                    ans[k] = _score(2.9, 0.95)
                else:
                    ans[k] = _score(0.5, 0.85)
            return _resp(ans)

        dec_client = DecisionClient(sdk_client=FakeSdkClient(sdk_handler))
        cfg = DecisionConfig(
            enable_retrieval_rerank=True,
            auto_prefetch=True,
            max_prefetched_topics_per_turn=3,
        )

        # Round 1: search med topic (auto-prefetched=1/3, pending_drug_monograph stays True!)
        # Round 2: LLM must still run because drug monograph is pending -> searches drug topic (auto-prefetched=2/3)
        # Round 2 then short-circuits directly to Phase 2 synthesis!
        phase1_llm = ScriptedChatLLM([
            AIMessage(
                content="",
                tool_calls=[{"name": "searchTopics", "args": {"query": "atrial fibrillation"}, "id": "c1"}],
            ),
            AIMessage(
                content="",
                tool_calls=[{"name": "searchTopics", "args": {"query": "apixaban"}, "id": "c2"}],
            ),
            AIMessage(content="Evidence gathered."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="See retrieved atrial fibrillation and apixaban sections."),
        ])
        system_prompt = build_system_prompt(rerank_active=True)
        assert RETRIEVAL_RERANK_SYSTEM_PROMPT in system_prompt

        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
            decision_client=dec_client,
            decision_config=cfg,
        )
        final = agent.invoke(create_initial_state("Atrial fibrillation apixaban dosing?", system_prompt))

        assert MAX_RERANK_RETRIEVAL_ROUNDS == 7
        assert phase1_llm.invocations[0][0].content == system_prompt
        # Search result in Round 1 sliced back to top 8 despite pooling up to 25, promoting tail candidate
        search_res_1 = json.loads(final["turn_context"]["tool_results"][0])
        search_items_1 = search_res_1.get("topics") or search_res_1.get("results") or []
        assert len(search_items_1) <= RERANK_SEARCH_RESULTS
        assert any(str(t["id"]) == reranked_tail_id for t in search_items_1)
        assert "decisionRerank" in search_res_1
        # Both rounds ran (pending_drug_monograph prevented short-circuit after Round 1!)
        assert len(phase1_llm.invocations) == 2
        assert final["decision_telemetry"]["prefetched_topic_ids"] == [med_id, drug_id]
        assert len(final["decision_telemetry"]["prefetched_topic_ids"]) <= 3
    finally:
        db.close()


def test_agent_expands_search_pool_via_refine_with_suggestions():
    """Broad searchTopics('asthma') expands rerank pool using curated refine_with suggestions."""
    db = ClinRefDatabase()
    try:
        tools = init_tools(db)

        def sdk_handler(req: dict) -> dict:
            qs = req.get("questions", {})
            blocks = req.get("input", [])
            block_text = "\n".join(b.get("text", "") for b in blocks if isinstance(b, dict))

            if "SEARCH CANDIDATES:" in block_text:
                ans = {
                    "requires_drug_monograph": _noul(0.15),
                    "requires_table_data": _noul(0.25),
                }
                for k, q in qs.items():
                    if k in ans:
                        continue
                    instr = q.get("instructions", "").lower()
                    if "acute exacerbations of asthma in adults" in instr:
                        ans[k] = _score(2.95, 0.96)
                    else:
                        ans[k] = _score(0.9, 0.85)
                return _resp(ans)

            ans = {
                "is_topic_relevant": _noul(0.95),
                "needs_drug_monograph": _noul(0.10),
            }
            for k in qs:
                if k in ans:
                    continue
                if k.startswith("sec_0_"):
                    ans[k] = _score(2.8, 0.92)
                else:
                    ans[k] = _score(0.5, 0.85)
            return _resp(ans)

        dec_client = DecisionClient(sdk_client=FakeSdkClient(sdk_handler))
        cfg = DecisionConfig(enable_retrieval_rerank=True, auto_prefetch=True, top_k_sections=2, top_k_tables=1)

        phase1_llm = ScriptedChatLLM([
            AIMessage(
                content="",
                tool_calls=[{"name": "searchTopics", "args": {"query": "asthma"}, "id": "c1"}],
            ),
            AIMessage(content="Evidence gathered."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="Manage acute asthma exacerbation with inhaled SABA and systemic corticosteroids."),
        ])
        system_prompt = build_system_prompt(rerank_active=True)

        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
            decision_client=dec_client,
            decision_config=cfg,
        )
        final = agent.invoke(create_initial_state("How should I treat an acute asthma exacerbation in an adult?", system_prompt))

        search_res = json.loads(final["turn_context"]["tool_results"][0])
        top_hits = search_res.get("results") or []
        assert top_hits, "Expected reranked search results"
        assert "acute exacerbations of asthma in adults" in top_hits[0]["title"].lower()
        assert len(phase1_llm.invocations) == 1  # Auto-chained & prefetched in Round 1!
    finally:
        db.close()


def test_rank_search_candidates_no_low_score_fallback_and_summary_recs_plus_one():
    def search_handler(call):
        ans = {
            "requires_drug_monograph": _noul(0.1),
            "requires_table_data": _noul(0.1),
        }
        for k in call["questions"]:
            if k.startswith("topic_"):
                ans[k] = _score(1.1)
        return _resp(ans)

    s_res = rank_search_candidates(
        DecisionClient(sdk_client=FakeSdkClient(search_handler)),
        "Unknown condition?",
        [{"id": "1", "title": "Tangential Topic"}],
    )
    assert s_res.top_topics == []
    assert "refine searchTopics" in s_res.hint

    def ov_handler(call):
        ans = {
            "is_topic_relevant": _noul(0.92),
            "needs_drug_monograph": _noul(0.10),
        }
        for k, q in call["questions"].items():
            if k in ans:
                continue
            ans[k] = _score(1.2 if "summary and recommendations" in q["instructions"].lower() else 2.5)
        return _resp(ans)

    sections = [{"id": f"H{i}", "title": f"Body {i}", "level": 1} for i in range(1, 13)]
    sections.append({"id": "H_SR", "title": "SUMMARY AND RECOMMENDATIONS", "level": 1})
    ov_res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(ov_handler)),
        "Treatment?",
        topic_id="100",
        topic_title="Disease X",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert len(ov_res.recommended_section_ids) == 11
    assert ov_res.recommended_section_ids[-1] == "H_SR"


def test_rank_overview_items_keeps_top_k_non_sr_plus_sr_when_sr_ranks_first():
    def ov_handler(call):
        ans = {
            "is_topic_relevant": _noul(0.95),
            "needs_drug_monograph": _noul(0.10),
        }
        for k, q in call["questions"].items():
            if k in ans:
                continue
            ans[k] = _score(3.0 if "summary and recommendations" in q["instructions"].lower() else 2.5)
        return _resp(ans)

    sections = [{"id": "H_SR", "title": "SUMMARY AND RECOMMENDATIONS", "level": 1}]
    sections.extend({"id": f"H{i}", "title": f"Body {i}", "level": 1} for i in range(1, 13))
    ov_res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(ov_handler)),
        "Treatment?",
        topic_id="101",
        topic_title="Disease Y",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert len(ov_res.recommended_section_ids) == 11
    assert ov_res.recommended_section_ids == [f"H{i}" for i in range(1, 11)] + ["H_SR"]


def test_rank_overview_items_returns_sr_when_only_sr_passes_threshold():
    def ov_handler(call):
        ans = {
            "is_topic_relevant": _noul(0.90),
            "needs_drug_monograph": _noul(0.10),
        }
        for k, q in call["questions"].items():
            if k in ans:
                continue
            ans[k] = _score(2.4 if "summary and recommendations" in q["instructions"].lower() else 0.7)
        return _resp(ans)

    sections = [
        {"id": "H1", "title": "Body 1", "level": 1},
        {"id": "H_SR", "title": "SUMMARY AND RECOMMENDATIONS", "level": 1},
    ]
    ov_res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(ov_handler)),
        "Treatment?",
        topic_id="102",
        topic_title="Disease Z",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert ov_res.recommended_section_ids == ["H_SR"]


def _overview_score_handler(scores_by_id: dict[str, float], default_score: float = 0.5):
    def handler(call):
        ans = {
            "is_topic_relevant": _noul(0.95),
            "needs_drug_monograph": _noul(0.10),
            "needs_additional_source": _noul(0.10),
        }
        for k in call["questions"]:
            if k in ans:
                continue
            if k.startswith("sec_"):
                sid = k.split("_", 2)[2]
                ans[k] = _score(scores_by_id.get(sid, default_score), 0.9)
            else:
                ans[k] = _score(0.5, 0.9)
        return _resp(ans)
    return handler


@pytest.mark.parametrize(
    "child_scores, expected_rec",
    [
        ({"C1": 2.5, "C2": 2.5, "C3": 2.5, "C4": 2.5, "C5": 0.5}, ["H1"]),  # 4/5
        ({"C1": 2.5, "C2": 2.5}, ["H1"]),  # 2/2
        ({"C1": 2.5, "C2": 2.5, "C3": 2.5, "C4": 0.5}, ["H1"]),  # 3/4
        ({"C1": 2.5, "C2": 2.5, "C3": 0.5, "C4": 0.5}, ["C1", "C2"]),  # 2/4 -> no roll-up
    ],
)
def test_rank_overview_h1_all_leaf_rollup_thresholds(child_scores, expected_rec):
    sections = [{"id": "H1", "title": "DIETARY REQUIREMENTS", "level": 1}] + [
        {"id": f"C{i}", "title": f"Child {i}", "level": 2, "parentId": "H1"}
        for i in range(1, len(child_scores) + 1)
    ]
    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(_overview_score_handler(child_scores))),
        "What are the dietary requirements?",
        topic_id="453",
        topic_title="Dietary requirements",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert res.ok
    assert res.recommended_section_ids == expected_rec
    assert [item.id for item in res.overflow_section_ids] == []


def test_rank_overview_h1_rollup_skips_nested_grandchildren():
    sections = [
        {"id": "H1", "title": "DIETARY REQUIREMENTS", "level": 1},
        {"id": "H2_A", "title": "Direct leaf A", "level": 2, "parentId": "H1"},
        {"id": "H2_B", "title": "Nested B", "level": 2, "parentId": "H1"},
        {"id": "H3_B1", "title": "Grandchild 1", "level": 3, "parentId": "H2_B"},
        {"id": "H3_B2", "title": "Grandchild 2", "level": 3, "parentId": "H2_B"},
    ]
    scores = {"H2_A": 2.5, "H2_B": 2.5, "H3_B1": 2.5, "H3_B2": 2.5}
    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(_overview_score_handler(scores))),
        "What are the dietary requirements?",
        topic_id="453",
        topic_title="Dietary requirements",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert res.ok
    assert "H1" not in res.recommended_section_ids
    assert set(res.recommended_section_ids) == {"H2_B", "H2_A"}


def test_rank_overview_level3_multi_leaf_rollup_topic_453():
    sections = [
        {"id": "H_REQ", "title": "DIETARY REQUIREMENTS", "level": 1},
        {"id": "H_FAT", "title": "Fat", "level": 3, "parentId": "H_REQ"},
        {"id": "H_MIC", "title": "Micronutrients", "level": 2, "parentId": "H_REQ"},
        {"id": "H_OVW", "title": "Overview", "level": 3, "parentId": "H_MIC"},
        {"id": "H_MM", "title": "Multiple-micronutrient supplements", "level": 3, "parentId": "H_MIC"},
        {"id": "H_FE", "title": "Iron", "level": 3, "parentId": "H_MIC"},
        {"id": "H_CA", "title": "Calcium and vitamin D", "level": 3, "parentId": "H_MIC"},
        {"id": "H_FOL", "title": "Folate/folic acid", "level": 3, "parentId": "H_MIC"},
        {"id": "H_OTH", "title": "Other micronutrients", "level": 3, "parentId": "H_MIC"},
        {"id": "H_CHO", "title": "Choline", "level": 4, "parentId": "H_OTH"},
        {"id": "H_ZN", "title": "Zinc", "level": 4, "parentId": "H_OTH"},
        {"id": "H_IOD", "title": "Iodine", "level": 4, "parentId": "H_OTH"},
        {"id": "H_B12", "title": "Vitamin B12", "level": 4, "parentId": "H_OTH"},
        {"id": "H_VITA", "title": "Vitamin A", "level": 4, "parentId": "H_OTH"},
        {"id": "H_SPEC", "title": "SPECIAL POPULATIONS", "level": 1},
        {"id": "H_SR", "title": "SUMMARY AND RECOMMENDATIONS", "level": 1},
    ]
    scores = {
        "H_REQ": 2.0,
        "H_MIC": 1.9,
        "H_FOL": 2.95,
        "H_CA": 2.90,
        "H_FE": 2.85,
        "H_IOD": 2.80,
        "H_MM": 2.75,
        "H_CHO": 2.70,
        "H_FAT": 2.65,
        "H_B12": 2.60,
        "H_OVW": 2.40,
        "H_VITA": 2.30,
        "H_ZN": 2.20,
        "H_SPEC": 2.10,
        "H_OTH": 1.10,
        "H_SR": 2.50,
    }
    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(_overview_score_handler(scores))),
        "Complete nutrition requirements in pregnancy?",
        topic_id="453",
        topic_title="Nutrition in pregnancy",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
    )
    assert res.ok
    assert res.recommended_section_ids == [
        "H_FOL",
        "H_CA",
        "H_FE",
        "H_OTH",
        "H_MM",
        "H_FAT",
        "H_OVW",
        "H_SPEC",
        "H_SR",
    ]
    assert res.overflow_section_ids == []
    assert "H_MIC" not in res.recommended_section_ids
    assert "H_REQ" not in res.recommended_section_ids


def test_rank_overview_overflow_section_ids_excludes_summary_beyond_top_k():
    sections = [{"id": f"H{i}", "title": f"Body {i}", "level": 1} for i in range(1, 14)]
    sections.append({"id": "H_SR", "title": "SUMMARY AND RECOMMENDATIONS", "level": 1})
    scores = {f"H{i}": 2.5 for i in range(1, 14)}
    scores["H_SR"] = 2.5
    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(_overview_score_handler(scores))),
        "Treatment?",
        topic_id="100",
        topic_title="Disease X",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
        config=DecisionConfig(),
    )
    assert res.ok
    assert res.recommended_section_ids == [f"H{i}" for i in range(1, 11)] + ["H_SR"]
    assert [item.id for item in res.overflow_section_ids] == ["H11", "H12", "H13"]
    for item in res.overflow_section_ids:
        assert item.title == f"Body {item.id[1:]}"
        assert item.score == 2.5
        assert item.confidence == 0.9
        assert item.kind == "section"


def test_inject_overview_rerank_emits_overflow_hint_and_prunes_retaining_overflow():
    sections = [
        {"id": f"S{i}", "title": f"Section {i}", "level": 1}
        for i in range(1, 19)
    ]
    raw = json.dumps({
        "topicId": "T1",
        "title": "Large Topic",
        "topicType": "medical",
        "sections": sections,
    })
    overflow_item = RankedItem(id="S17", title="Section 17", score=0.4, confidence=0.9, kind="section")
    rerank = OverviewRerankResult(
        ok=True,
        topic_id="T1",
        topic_title="Large Topic",
        section_scores=[RankedItem(id="S1", title="Section 1", score=2.8, confidence=0.9, kind="section")]
        + [
            RankedItem(id=f"S{i}", title=f"Section {i}", score=0.3, confidence=0.9, kind="section")
            for i in range(2, 19)
        ],
        recommended_section_ids=["S1"],
        overflow_section_ids=[overflow_item],
    )
    parsed = json.loads(inject_overview_rerank_into_json(raw, rerank, auto_prefetched=False))
    decision = parsed["decisionRerank"]
    assert decision["overflowSectionIds"] == [{"id": "S17", "title": "Section 17", "score": 0.4}]
    assert "Additional relevant sections (overflowSectionIds): S17." in decision["hint"]
    retained_ids = [s["id"] for s in parsed["sections"]]
    assert "S1" in retained_ids
    assert "S17" in retained_ids
    assert "S2" not in retained_ids

    empty_rerank = OverviewRerankResult(
        ok=True,
        topic_id="T1",
        topic_title="Large Topic",
        section_scores=[RankedItem(id="S1", title="Section 1", score=2.8, confidence=0.9, kind="section")],
        recommended_section_ids=["S1"],
    )
    parsed_empty = json.loads(inject_overview_rerank_into_json(raw, empty_rerank, auto_prefetched=False))
    assert parsed_empty["decisionRerank"]["overflowSectionIds"] == []

    overflow_only_rerank = OverviewRerankResult(
        ok=True,
        topic_id="T1",
        topic_title="Large Topic",
        section_scores=[RankedItem(id="S17", title="Section 17", score=1.9, confidence=0.9, kind="section")],
        overflow_section_ids=[RankedItem(id="S17", title="Section 17", score=1.9, confidence=0.9, kind="section")],
    )
    parsed_only = json.loads(inject_overview_rerank_into_json(raw, overflow_only_rerank, auto_prefetched=False))
    assert parsed_only["decisionRerank"]["recommendedSectionIds"] == []
    assert parsed_only["decisionRerank"]["overflowSectionIds"] == [{"id": "S17", "title": "Section 17", "score": 1.9}]


def _make_overflow_sdk_handler(target_topic_id: str, max_pass_idx: int = 12):
    def sdk_handler(call):
        qs = call["questions"]
        input_blocks = call.get("input") or []
        block_text = "\n".join(b.get("text", "") for b in input_blocks if isinstance(b, dict)) if isinstance(input_blocks, list) else str(input_blocks)
        if "SEARCH CANDIDATES:" in block_text:
            ans = {"requires_drug_monograph": _noul(0.10), "requires_table_data": _noul(0.10)}
            for k, q in qs.items():
                if k in ans:
                    continue
                ans[k] = _score(2.9, 0.95) if f"id={target_topic_id}" in q["instructions"].lower() else _score(0.5, 0.85)
            return _resp(ans)

        ans = {"is_topic_relevant": _noul(0.95), "needs_drug_monograph": _noul(0.10), "needs_additional_source": _noul(0.10)}
        for k in qs:
            if k in ans:
                continue
            if k.startswith("sec_"):
                try:
                    idx = int(k.split("_")[1])
                except (IndexError, ValueError):
                    idx = 999
                ans[k] = _score(2.9 if idx <= max_pass_idx else 0.5, 0.9)
            else:
                ans[k] = _score(0.5, 0.9)
        return _resp(ans)
    return sdk_handler


def test_agent_chained_search_overflow_exposes_to_stage1_and_clears_when_fetched():
    db = ClinRefDatabase(DB_DIR)
    try:
        tools = init_tools(db)
        target_topic_id = "1461"
        ov_secs = db.get_topic_asset(target_topic_id)
        assert ov_secs is not None
        from html_parser import extract_outline_sections
        all_sids = [s["id"] for s in extract_outline_sections(ov_secs.get("outlineHtml") or "") if s.get("id")]
        dec_client = DecisionClient(sdk_client=FakeSdkClient(_make_overflow_sdk_handler(target_topic_id)))
        cfg = DecisionConfig(
            enable_retrieval_rerank=True,
            auto_prefetch=True,
            top_k_sections=2,
            max_prefetched_topics_per_turn=3,
        )
        # Round 2 fetches the overflow IDs from searchTopics; compact overview after cannot stay latched
        phase1_llm = ScriptedChatLLM([
            AIMessage(content="", tool_calls=[{"name": "searchTopics", "args": {"query": "copd exacerbation"}, "id": "c1"}]),
            AIMessage(content="", tool_calls=[{"name": "getTopicSectionsText", "args": {"topic_id": target_topic_id, "section_ids": all_sids[:12]}, "id": "c2"}]),
            AIMessage(content="Evidence gathered."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="**Treat COPD exacerbations with systemic glucocorticoids.**"),
        ])
        system_prompt = build_system_prompt(rerank_active=True)
        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
            decision_client=dec_client,
            decision_config=cfg,
        )
        final = agent.invoke(
            create_initial_state("How do I manage an acute COPD exacerbation?", system_prompt)
        )
        # Round 1 searchTopics blocked short-circuit and MUST expose overflowSectionIds in its ToolMessage
        assert len(phase1_llm.invocations) == 3
        search_call = next(c for c in final["turn_context"]["tool_calls"] if c["tool_name"] == "searchTopics")
        search_rerank = json.loads(search_call["result"])["decisionRerank"]
        assert search_rerank["overflowSectionIds"]
        assert all(item["topicId"] == target_topic_id for item in search_rerank["overflowSectionIds"])
        assert "overflowSectionIds" in search_rerank["hint"]
        assert not final["decision_telemetry"]["pending_overflow_by_topic"]

        # Control: when all sections fit within top_k_sections, Round 1 short-circuits in 1 invocation
        compact_client = DecisionClient(sdk_client=FakeSdkClient(_make_overflow_sdk_handler(target_topic_id, max_pass_idx=1)))
        compact_llm = ScriptedChatLLM([
            AIMessage(content="", tool_calls=[{"name": "searchTopics", "args": {"query": "copd exacerbation"}, "id": "c1"}]),
        ])
        compact_agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=compact_llm,
            llm_tool_free=ScriptedChatLLM([AIMessage(content="**Done.**")]),
            decision_client=compact_client,
            decision_config=cfg,
        )
        compact_agent.invoke(create_initial_state("Brief COPD question?", system_prompt))
        assert len(compact_llm.invocations) == 1
    finally:
        db.close()


def test_agent_direct_overview_overflow_blocks_short_circuit():
    db = ClinRefDatabase(DB_DIR)
    try:
        tools = init_tools(db)
        dec_client = DecisionClient(sdk_client=FakeSdkClient(_make_overflow_sdk_handler("1461")))
        cfg = DecisionConfig(
            enable_retrieval_rerank=True,
            auto_prefetch=True,
            top_k_sections=2,
        )
        phase1_llm = ScriptedChatLLM([
            AIMessage(
                content="",
                tool_calls=[{"name": "getTopicOverview", "args": {"topic_id": "1461"}, "id": "c1"}],
            ),
            AIMessage(content="Evidence gathered."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="**Treat COPD exacerbations with systemic glucocorticoids.**"),
        ])
        system_prompt = build_system_prompt(rerank_active=True)
        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
            decision_client=dec_client,
            decision_config=cfg,
        )
        final = agent.invoke(
            create_initial_state("How do I manage an acute COPD exacerbation?", system_prompt)
        )
        assert len(phase1_llm.invocations) == 2
        assert final["decision_telemetry"]["pending_overflow_by_topic"].get("1461")
        overview_entry = final["decision_telemetry"]["overview_reranks"][0]
        assert overview_entry["overflowByTopic"].get("1461")
    finally:
        db.close()


def test_non_rerank_agent_auto_appends_summary_and_recommendations():
    db = ClinRefDatabase(db_dir=DB_DIR)
    try:
        tools = init_tools(db)
        # Topic 1461 = COPD exacerbations: Management (has H22 = SUMMARY AND RECOMMENDATIONS)
        ov_tool = next(t for t in tools if t.name == "getTopicOverview")
        ov = ov_tool.invoke({"topic_id": "1461"}).model_dump()
        body_sec = next(s["id"] for s in ov["sections"] if "summary" not in s["title"].lower())
        sr_sec = next(s["id"] for s in ov["sections"] if "summary and recommendations" in s["title"].lower())

        phase1_llm = ScriptedChatLLM([
            AIMessage(content="", tool_calls=[{"name": "getTopicOverview", "args": {"topic_id": "1461"}, "id": "c1"}]),
            AIMessage(
                content="",
                tool_calls=[{"name": "getTopicSectionsText", "args": {"topic_id": "1461", "section_ids": [body_sec]}, "id": "c2"}],
            ),
            AIMessage(content="Evidence retrieved."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="**Treat COPD exacerbations with systemic glucocorticoids.**"),
        ])
        system_prompt = build_system_prompt(rerank_active=False)

        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
        )
        final = agent.invoke(create_initial_state("How do I treat a COPD exacerbation?", system_prompt))
        fetched_ids = [s["section_id"] for s in final["turn_context"]["fetched_sections"]]
        assert body_sec in fetched_ids
        assert sr_sec in fetched_ids
    finally:
        db.close()


def test_rerank_feeds_summary_section_content_to_decision_model():
    db = ClinRefDatabase(db_dir=DB_DIR)
    try:
        tools = init_tools(db)
        captured_inputs: list[str] = []

        def sdk_handler(req: dict) -> dict:
            qs = req.get("questions", {})
            blocks = req.get("input", [])
            block_text = "\n".join(b.get("text", "") for b in blocks if isinstance(b, dict))
            if "OPEN TOPIC:" in block_text:
                captured_inputs.append(block_text)
            ans = {
                "is_topic_relevant": _noul(0.95),
                "needs_drug_monograph": _noul(0.10),
            }
            for k in qs:
                if k in ans:
                    continue
                ans[k] = _score(2.8 if k.startswith("sec_0_") else 0.9)
            return _resp(ans)

        dec_client = DecisionClient(sdk_client=FakeSdkClient(sdk_handler))
        cfg = DecisionConfig(enable_retrieval_rerank=True, auto_prefetch=True, top_k_sections=2, top_k_tables=1)

        phase1_llm = ScriptedChatLLM([
            AIMessage(content="", tool_calls=[{"name": "getTopicOverview", "args": {"topic_id": "1461"}, "id": "c1"}]),
            AIMessage(content="Evidence retrieved."),
        ])
        phase2_llm = ScriptedChatLLM([
            AIMessage(content="**Treat COPD exacerbations with systemic glucocorticoids.**"),
        ])
        system_prompt = build_system_prompt(rerank_active=True)

        agent = create_clinical_agent(
            tools=tools,
            system_prompt=system_prompt,
            llm_with_tools=phase1_llm,
            llm_tool_free=phase2_llm,
            decision_client=dec_client,
            decision_config=cfg,
        )
        agent.invoke(create_initial_state("COPD exacerbation glucocorticoid dose?", system_prompt))

        assert captured_inputs, "Expected Decision API call for getTopicOverview"
        assert "Summary and Recommendations:\n" in captured_inputs[0]
        assert "SUMMARY AND RECOMMENDATIONS" in captured_inputs[0]
    finally:
        db.close()


def test_full_breadcrumb_fts_rollup_and_adaptive_h2_coalescing():
    captured_inputs: list[str] = []

    def handler(call):
        qs = call["questions"]
        for k, q in qs.items():
            if k.startswith("sec_"):
                captured_inputs.append(q["instructions"])
        ans = {
            "is_topic_relevant": _noul(0.95),
            "needs_drug_monograph": _noul(0.10),
            "needs_additional_source": _noul(0.10),
        }
        for k in qs:
            if k in ans:
                continue
            if "H2_INIT" in k:
                ans[k] = _score(2.2, 0.9)
            elif "H3_DOAC" in k:
                ans[k] = _score(2.6, 0.9)
            elif "H3_VKA" in k:
                ans[k] = _score(1.5, 0.9)
            else:
                ans[k] = _score(0.5, 0.9)
        return _resp(ans)

    sections = [
        {"id": "H1", "title": "APPROACH", "level": 1},
        {"id": "H2_INIT", "title": "Initiation", "level": 2, "parentId": "H1"},
        {"id": "H3_DOAC", "title": "DOAC", "level": 3, "parentId": "H2_INIT"},
        {"id": "H4_G4", "title": "Stage G4 or G5", "level": 4, "parentId": "H3_DOAC"},
        {"id": "H3_VKA", "title": "Vitamin K antagonist", "level": 3, "parentId": "H2_INIT"},
    ]
    matched = [
        {
            "topicId": "1031",
            "sectionId": "H4_G4",
            "heading": "APPROACH > Initiation > DOAC > Stage G4 or G5",
            "snippet": "Apixaban dosing in severe CKD",
        }
    ]
    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(handler)),
        "Initiation of anticoagulation?",
        topic_id="1031",
        topic_title="AFib",
        topic_type="medical",
        sections=sections,
        graphics=[],
        related_topics=[],
        matched_sections=matched,
    )
    assert any("APPROACH > Initiation > DOAC > Stage G4 or G5" in s for s in captured_inputs)
    assert any("APPROACH > Initiation' [FTS match in 'Stage G4 or G5':" in s for s in captured_inputs)
    # Leaf-first: even on a 2-child H2, tangential VKA (1.5 < 1.8) does not coalesce H2_INIT -> drills cleanly to H3_DOAC
    assert res.recommended_section_ids == ["H3_DOAC"]


def test_deep_4plus_h2_drills_down_and_off_mode_enriches_outline():
    def deep_handler(call):
        qs = call["questions"]
        ans = {
            "is_topic_relevant": _noul(0.95),
            "needs_drug_monograph": _noul(0.10),
            "needs_additional_source": _noul(0.10),
        }
        for k in qs:
            if k in ans:
                continue
            if "H2_LABS" in k:
                ans[k] = _score(2.9, 0.9)
            elif "H3_L1" in k:
                ans[k] = _score(2.5, 0.9)
            elif "H3_L2" in k:
                ans[k] = _score(1.4, 0.9)
            else:
                ans[k] = _score(0.4, 0.9)
        return _resp(ans)

    deep_sections = [
        {"id": "H1", "title": "DIAGNOSIS", "level": 1},
        {"id": "H2_LABS", "title": "Laboratory tests", "level": 2, "parentId": "H1"},
    ] + [{"id": f"H3_L{i}", "title": f"Lab {i}", "level": 3, "parentId": "H2_LABS"} for i in range(1, 6)]

    res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(deep_handler)),
        "Lab 1 test?",
        topic_id="446",
        topic_title="Prenatal care",
        topic_type="medical",
        sections=deep_sections,
        graphics=[],
        related_topics=[],
    )
    assert res.recommended_section_ids == ["H3_L1"]

    # Also retain H2 when >=75% direct children pass on an equal tie with parent score
    retain_sections = [
        {"id": "H1", "title": "APPROACH", "level": 1},
        {"id": "H2_INIT", "title": "Initiation", "level": 2, "parentId": "H1"},
        {"id": "H3_DOAC", "title": "DOAC", "level": 3, "parentId": "H2_INIT"},
        {"id": "H3_VKA", "title": "Vitamin K antagonist", "level": 3, "parentId": "H2_INIT"},
    ]
    def _tie_handler(call):
        qs = call["questions"]
        ans = {"is_topic_relevant": _noul(0.95), "needs_drug_monograph": _noul(0.10), "needs_additional_source": _noul(0.10)}
        for k in qs:
            if k not in ans:
                ans[k] = _score(2.6, 0.9) if any(x in k for x in ("H2_INIT", "H3_DOAC", "H3_VKA")) else _score(0.4, 0.9)
        return _resp(ans)
    tie_res = rank_overview_items(
        DecisionClient(sdk_client=FakeSdkClient(_tie_handler)),
        "Compare DOAC vs VKA?",
        topic_id="447",
        topic_title="AFib",
        topic_type="medical",
        sections=retain_sections,
        graphics=[],
        related_topics=[],
    )
    assert tie_res.recommended_section_ids == ["H2_INIT"]

    # OFF-mode enrichment preserves nested clinical Disclosures, strips REFERENCES, normalizes Topic-ID, and rolls up FTS
    off_sections = [
        {"id": "H1", "title": "DISCLOSURES, APOLOGIES, AND RELATED CONCERNS", "level": 1},
        {"id": "H2_DISC", "title": "Disclosures", "level": 2, "parentId": "H1"},
        {"id": "H1_REF", "title": "REFERENCES", "level": 1},
    ]
    raw_ov = json.dumps({"topicId": "Topic-106358", "title": "Disclosure of errors", "topicType": "medical", "sections": off_sections})
    enriched = json.loads(
        enrich_overview_for_off_mode(
            raw_ov,
            "Topic-106358",
            off_sections,
            matched_sections=[
                {
                    "topicId": "106358",
                    "sectionId": "H2_DISC",
                    "heading": "DISCLOSURES, APOLOGIES, AND RELATED CONCERNS > Disclosures",
                    "snippet": "Open disclosure of errors",
                },
                {
                    "topicId": "106358",
                    "sectionId": "H1_REF",
                    "heading": "REFERENCES",
                    "snippet": "Reference boilerplate should not appear in ftsMatches.",
                },
            ],
        )
    )
    assert [s["id"] for s in enriched["sections"]] == ["H1", "H2_DISC"]
    assert enriched["sections"][0]["descendantCount"] == 1
    assert "in 'Disclosures'" in enriched["sections"][0]["ftsMatch"]
    assert "Open disclosure of errors" in enriched["sections"][1]["ftsMatch"]
    assert "breadcrumb" not in enriched["sections"][1]
    assert "ftsMatches" not in enriched
    assert "outlineHint" not in enriched


def test_topic_scoped_fts_in_memory_db_and_and_only_matched_sections(tmp_path):
    import sqlite3
    from database import ClinRefDatabase

    db = ClinRefDatabase(DB_DIR)
    try:
        fts_path = tmp_path / "test_fts5.db"
        conn = sqlite3.connect(str(fts_path))
        conn.executescript("""
            CREATE TABLE fts_docs (
                id INTEGER PRIMARY KEY,
                kind INTEGER NOT NULL,
                entity_id TEXT NOT NULL,
                section_id TEXT,
                topic_subtype TEXT NOT NULL,
                topic_title TEXT NOT NULL,
                heading TEXT NOT NULL,
                body TEXT NOT NULL
            );
            CREATE TABLE graphic_topics (
                graphic_id TEXT NOT NULL,
                topic_id TEXT NOT NULL,
                table_label TEXT,
                topic_subtype TEXT,
                PRIMARY KEY (graphic_id, topic_id)
            );
            CREATE VIRTUAL TABLE clinref_fts USING fts5(
                topic_title, heading, body,
                content='fts_docs', content_rowid='id',
                tokenize='porter unicode61 remove_diacritics 2'
            );
        """)
        docs = [
            (1, 1, "1031", "H1", "medical_review", "Atrial fibrillation", "INTRODUCTION", "Overview of atrial fibrillation."),
            (2, 1, "1031", "H3984411832", "medical_review", "Atrial fibrillation", "SPECIFIC PATIENT GROUPS > Chronic kidney disease > Stage G4 or G5", "In atrial fibrillation and chronic kidney disease stage G4 or G5, apixaban dosing requires caution."),
            (3, 1, "1031", "H99", "medical_review", "Atrial fibrillation", "INVESTIGATIONAL AGENTS", "Factor XIa inhibitors."),
            (4, 1, "8265", "H8265", "medical_review", "Acute pulmonary embolism in adults", "INITIAL TREATMENT > Anticoagulation", "Prompt anticoagulation is indicated for acute pulmonary embolism."),
        ]
        conn.executemany("INSERT INTO fts_docs VALUES (?,?,?,?,?,?,?,?)", docs)
        conn.executemany("INSERT INTO clinref_fts(rowid, topic_title, heading, body) VALUES (?,?,?,?)", [(d[0], d[5], d[6], d[7]) for d in docs])
        conn.commit()
        conn.row_factory = sqlite3.Row
        db._fts_conn = conn

        # Global OR fallback must NOT pollute matched_sections
        noisy = db.search_topics_detailed("apixaban nonexistent_term_xyz")
        assert noisy["matched_sections"] == []

        # Topic-scoped FTS combines Tier 1 search_query and question overlap without hardcoded shorthand maps
        scoped = db.search_topic_sections_fts(
            "1031",
            "68yo man with afib and ckd stage g4, apixaban dose?",
            search_query="apixaban",
        )
        assert scoped and scoped[0]["sectionId"] == "H3984411832"
        assert all(s["sectionId"] != "H99" for s in scoped)

        # Tier 2 expands acronyms dynamically from unidex.query.engl ("pe" -> "pulmonary embolism")
        engl_scoped = db.search_topic_sections_fts(
            "8265",
            "acute pe anticoagulation",
            search_query="",
        )
        assert engl_scoped and engl_scoped[0]["sectionId"] == "H8265"

        # Tier-1 saturation must not starve Tier-2 patient-specific matches + stems (dosing/dose) & punctuation strip
        sat_docs = [
            (10, 1, "70001", "H_GEN1", "medical_review", "Atrial fibrillation", "INTRODUCTION", "Atrial fibrillation general overview."),
            (11, 1, "70001", "H_GEN2", "medical_review", "Atrial fibrillation", "EPIDEMIOLOGY", "Atrial fibrillation epidemiology."),
            (12, 1, "70001", "H_SPEC", "medical_review", "Atrial fibrillation", "CKD STAGE G4 > DOAC dosing", "Apixaban dose adjustment in renal disease."),
        ]
        conn.executemany("INSERT INTO fts_docs VALUES (?,?,?,?,?,?,?,?)", sat_docs)
        conn.executemany("INSERT INTO clinref_fts(rowid, topic_title, heading, body) VALUES (?,?,?,?)", [(d[0], d[5], d[6], d[7]) for d in sat_docs])
        conn.commit()
        non_starved = db.search_topic_sections_fts(
            "70001",
            "dosing in renal disease? (apixaban)",
            search_query="atrial fibrillation",
            limit=2,
        )
        assert non_starved and non_starved[0]["sectionId"] == "H_SPEC"
        assert db.search_topic_sections_fts("70001", "dosing", limit=0) == []
        assert db.search_topic_sections_fts("70001", "dosing", limit=-1) == []
        assert db.get_suggestions("abdominal", limit=0) == []
        assert db.get_suggestions("abdominal", limit=-1) == []

        # Verify unidex enhancements against live unidex.en.sqlite:
        # 1) Multi-word M ("abd pain" -> "abdominal pain") in search & suggestions
        abd_out = db.search_topics_detailed("abd pain")
        assert abd_out["results"] and abd_out["effective_query"] == "abdominal pain"
        assert "abdominal pain" in db.get_suggestions("abd pain")

        # 2) Hidden/canonical query.engl resolution in global search ("0.9% ns" -> "saline" or direct hit) & indexed anchor fallback
        ns_out = db.search_topics_detailed("0.9% ns")
        assert ns_out["results"] and ns_out["effective_query"]
        anchor_out = db.search_topics_detailed("addison xyzunknown")
        assert anchor_out["match_type"] == "anchor_fallback" and anchor_out["results"]
    finally:
        db.close()





