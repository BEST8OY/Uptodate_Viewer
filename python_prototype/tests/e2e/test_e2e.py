"""End-to-end opaque-box tests for the planned clinical retrieval pipeline.

Exercises (against live root UpToDate SQLite databases with deterministic mock
LLMs, no external API dependencies):
1. Small-talk Stage 0 zero-LLM canned routing.
2. Empty-evidence canonical abstention.
3. Single-entity exact fast-path (2 LLM calls, skips Selector).
4. Planned Plan -> Fan-Out -> Selector -> Gap-Fill -> Synthesis flow with
   budget-synced citations and deterministic GraphicRef ordering.
5. Tool-level DB invariants (graphic ID prefix normalization, table-only
   overview graphics).
"""

from __future__ import annotations

import json
from typing import Optional

import pytest
from langchain_core.messages import AIMessage, BaseMessage

from clinref.agent.orchestrator import _auto_populate_refs, create_clinical_agent, create_initial_state
from clinref.agent.prompts import CANONICAL_ABSTENTION
from clinref.core.clinical_source import group_topic_refs_to_articles, graphic_refs_to_tables
from clinref.core.models import FetchedSection, TurnContext
from clinref.core.router import CANNED_SMALL_TALK_REPLY
from clinref.data.database import ClinRefDatabase
import clinref.data.tools as tools
from clinref.embeddings.hybrid import PlannedCandidatePool, PlannedCandidateSection, PlannedCandidateTable
from clinref.paths import PROJECT_ROOT

DB_DIR = PROJECT_ROOT

pytestmark = pytest.mark.skipif(
    not (DB_DIR / "utdasset.sqlite").exists(),
    reason="UpToDate databases not found in project root",
)


@pytest.fixture(scope="module")
def db():
    """Shared database connection for E2E tests."""
    d = ClinRefDatabase(DB_DIR)
    tools.init_tools(d)
    yield d
    d.close()


class ScriptedSequenceLLM:
    """Deterministic LLM returning a pre-scripted sequence of AIMessages."""

    def __init__(self, responses: list[BaseMessage]):
        self.responses = list(responses)
        self.call_count = 0
        self.invocations: list[list[BaseMessage]] = []

    def invoke(self, messages: list[BaseMessage], config: Optional[dict] = None) -> BaseMessage:
        self.invocations.append(messages)
        if self.call_count < len(self.responses):
            resp = self.responses[self.call_count]
            self.call_count += 1
            return resp
        return AIMessage(content="Verification complete.")


class StubHybridRetriever:
    """Minimal hybrid retriever stub returning a pre-built PlannedCandidatePool."""

    def __init__(self, pool: PlannedCandidatePool):
        self.is_ready = True
        self._pool = pool
        self.calls: list[list[str]] = []

    def search_hybrid_batch(self, queries, **kwargs) -> PlannedCandidatePool:
        self.calls.append([q.q for q in queries])
        return self._pool


# ═══════════════════════════════════════════════════════════════════════
# 1. Planned Clinical Inquiry Flows
# ═══════════════════════════════════════════════════════════════════════


class TestClinicalInquiryE2E:
    """End-to-end planned pipeline tests."""

    @pytest.mark.parametrize(
        "query",
        [
            "hello",
            "hello doctor!",
            "hi there",
            "who are you",
            "help",
            "what can you do",
            "thanks",
            "thank you very much",
            "good morning",
        ],
    )
    def test_small_talk_returns_canned_reply_with_zero_llm_calls(self, query):
        mock_llm = ScriptedSequenceLLM([AIMessage(content="Should never run: 500 mg")])
        agent = create_clinical_agent(llm=mock_llm, system_prompt="Clinical Prompt")

        final_state = agent.invoke(create_initial_state(query, "Clinical Prompt"))
        last_msg = final_state["messages"][-1]
        assert isinstance(last_msg, AIMessage)
        assert last_msg.content == CANNED_SMALL_TALK_REPLY
        assert mock_llm.call_count == 0
        assert final_state.get("validation_result") is None

    def test_empty_evidence_emits_canonical_abstention(self, monkeypatch):
        monkeypatch.setattr(tools, "_db", None)
        mock_llm = ScriptedSequenceLLM([
            AIMessage(content=json.dumps({
                "intent": "dosing",
                "facets": ["apixaban"],
                "queries": [{"q": "apixaban", "scope": "drug", "want_tables": False}],
            })),
            AIMessage(content="The recommended dose is 5 mg twice daily."),
        ])
        agent = create_clinical_agent(llm=mock_llm, system_prompt="Clinical Prompt")

        final_state = agent.invoke(create_initial_state("What is the apixaban dose?", "Clinical Prompt"))
        last_msg = final_state["messages"][-1]
        assert isinstance(last_msg, AIMessage)
        assert last_msg.content == CANONICAL_ABSTENTION
        assert final_state["turn_context"]["structured_topic_refs"] == []
        assert final_state["turn_context"]["structured_graphic_refs"] == []

    def test_single_entity_exact_fast_path_skips_selector(self, db):
        tools.init_tools(db)
        pool = PlannedCandidatePool(
            sections=[
                PlannedCandidateSection(
                    key="S1",
                    topic_id="10037",
                    topic_title="Vancomycin",
                    topic_subtype="drug_adult",
                    section_id="F50990835",
                    heading="Dosing",
                    excerpt="Adjust dose by kidney function.",
                    score=0.92,
                    query_origin="vancomycin",
                    full_markdown="### Dosing\nAdjust dose by kidney function.",
                    res_json="{}",
                    ok=True,
                ),
            ],
            tables=[],
            topics=[{"id": "10037", "title": "Vancomycin", "type": "drug"}],
            search_records=[],
            telemetry={
                "mode": "hybrid",
                "per_query": [{"query": "vancomycin", "match_type": "exact", "max_topic_sim": 0.92}],
                "candidate_sections": 1,
                "candidate_tables": 0,
            },
        )
        retriever = StubHybridRetriever(pool)
        mock_llm = ScriptedSequenceLLM([
            AIMessage(content=json.dumps({
                "intent": "dosing",
                "facets": ["vancomycin"],
                "queries": [{"q": "vancomycin", "scope": "drug", "want_tables": False}],
                "need_drug_monographs": True,
                "need_calculator": False,
            })),
            AIMessage(content="Vancomycin requires kidney-function-based dosing."),
        ])
        agent = create_clinical_agent(
            llm=mock_llm,
            system_prompt="Clinical Prompt",
            hybrid_retriever=retriever,
        )

        final_state = agent.invoke(create_initial_state("Vancomycin dosing?", "Clinical Prompt"))
        assert mock_llm.call_count == 2  # Plan + Synthesis only
        assert final_state["telemetry"]["fast_path_skipped_selector"] is True
        assert final_state["validation_result"]["passed"] is True
        refs = final_state["turn_context"]["structured_topic_refs"]
        assert len(refs) == 1
        assert refs[0]["topic_id"] == "10037"
        assert refs[0]["section_id"] == "F50990835"

    def test_planned_selector_and_gap_fill_sync_refs_against_live_db(self, db):
        tools.init_tools(db)
        mock_llm = ScriptedSequenceLLM([
            AIMessage(content=json.dumps({
                "intent": "ddx",
                "facets": ["vasculitis", "lung masses", "brain lesions"],
                "queries": [
                    {"q": "pleural fluid eosinophilia", "scope": "medical", "want_tables": True},
                    {"q": "pulmonary nodules differential diagnosis", "scope": "medical", "want_tables": True},
                ],
                "need_drug_monographs": False,
                "need_calculator": False,
            })),
            AIMessage(content=json.dumps({
                "keep_sections": ["S1"],
                "keep_tables": ["T1"],
                "gap_queries": [{"q": "asthma", "scope": "medical", "want_tables": False}],
            })),
            AIMessage(content="Differential includes infectious, autoimmune, and neoplastic etiologies."),
        ])
        agent = create_clinical_agent(llm=mock_llm, system_prompt="Clinical Prompt")

        final_state = agent.invoke(
            create_initial_state("DDx for eosinophilia, lung masses, and brain lesions?", "Clinical Prompt")
        )
        assert mock_llm.call_count == 3  # Plan + Select + Synthesis
        assert final_state["validation_result"]["passed"] is True
        assert final_state["telemetry"]["fast_path_skipped_selector"] is False
        assert final_state["telemetry"]["gap_fill"]["queries"] == ["asthma"]

        tc = final_state["turn_context"]
        assert len(tc["fetched_sections"]) >= 1
        assert len(tc["structured_topic_refs"]) >= 1
        assert all(r["section_id"] != "FULL" for r in tc["structured_topic_refs"])
        budgeted_gids = {g["graphic_id"] for g in tc["fetched_graphics"]}
        ref_gids = {g["graphic_id"] for g in tc["structured_graphic_refs"]}
        assert ref_gids == budgeted_gids

    def test_selector_malformed_json_falls_back_to_top_candidates(self, db):
        tools.init_tools(db)
        pool = PlannedCandidatePool(
            sections=[
                PlannedCandidateSection(
                    key="S1",
                    topic_id="123",
                    topic_title="Fluids",
                    topic_subtype="medical_review",
                    section_id="H1",
                    heading="Overview",
                    excerpt="Normal saline overview.",
                    score=0.80,
                    query_origin="fluids",
                    full_markdown="### Overview\nNormal saline overview.",
                    res_json="{}",
                    ok=True,
                ),
            ],
            tables=[],
            topics=[],
            search_records=[],
            telemetry={"mode": "hybrid", "per_query": [{"query": "fluids", "match_type": "fts", "max_topic_sim": 0.72}]},
        )
        mock_llm = ScriptedSequenceLLM([
            AIMessage(content=json.dumps({
                "intent": "general",
                "facets": ["fluids"],
                "queries": [{"q": "fluids", "scope": "medical", "want_tables": False}],
            })),
            AIMessage(content="not valid json at all"),
            AIMessage(content="Use retrieved fluid guidance."),
        ])
        agent = create_clinical_agent(
            llm=mock_llm,
            system_prompt="Clinical Prompt",
            hybrid_retriever=StubHybridRetriever(pool),
        )

        final_state = agent.invoke(create_initial_state("Fluid therapy?", "Clinical Prompt"))
        assert final_state["telemetry"]["selection"]["used_fallback"] is True
        assert final_state["validation_result"]["passed"] is True
        assert [r["topic_id"] for r in final_state["turn_context"]["structured_topic_refs"]] == ["123"]


# ═══════════════════════════════════════════════════════════════════════
# 2. Auto-Populated Citations & Clinical References
# ═══════════════════════════════════════════════════════════════════════


class TestCitationExtractionE2E:
    """Test auto-population of TopicRef, GraphicRef, and grouping into ClinicalArticle/Table."""

    def test_citation_auto_population_and_article_grouping(self):
        tc = TurnContext(
            fetched_sections=[
                FetchedSection(
                    topic_id="128998",
                    topic_title="Atrial Fibrillation Management",
                    section_id="H1",
                    section_title="Dosing and Administration",
                    content_snippet="Standard dose is 5 mg twice daily.",
                ),
                FetchedSection(
                    topic_id="128998",
                    topic_title="Atrial Fibrillation Management",
                    section_id="H2",
                    section_title="Renal Dose Adjustment",
                    content_snippet="Reduce to 2.5 mg twice daily for eGFR < 30.",
                ),
                FetchedSection(
                    topic_id="999",
                    topic_title="Anticoagulant Reversal",
                    section_id="FULL",
                    section_title="Calculator",
                    content_snippet="Calculator tool.",
                ),
            ],
            graphic_ids=["12345"],
            graphic_titles={"12345": "Table: Anticoagulant Dosing Summary"},
            graphic_to_topic={"12345": "128998"},
            topic_titles={"128998": "Atrial Fibrillation Management", "999": "Anticoagulant Reversal"},
        )

        _auto_populate_refs(tc)

        assert len(tc.structured_topic_refs) >= 2
        calc_ref = next(r for r in tc.structured_topic_refs if r.topic_id == "999")
        assert calc_ref.section_id == ""

        assert len(tc.structured_graphic_refs) == 1
        g_ref = tc.structured_graphic_refs[0]
        assert g_ref.graphic_id == "12345"
        assert g_ref.topic_id == "128998"
        assert g_ref.label == "Table: Anticoagulant Dosing Summary"

        articles = group_topic_refs_to_articles(tc.structured_topic_refs)
        assert len(articles) == 2
        af_article = next(a for a in articles if a.topic_id == "128998")
        assert af_article.display_title == "Atrial Fibrillation Management"
        assert len(af_article.sections) == 2

        tables = graphic_refs_to_tables(tc.structured_graphic_refs, tc.topic_titles)
        assert len(tables) == 1
        assert tables[0].parent_topic_title == "Atrial Fibrillation Management"


# ═══════════════════════════════════════════════════════════════════════
# 3. Tool-Level DB Invariants & Graphic Ordering
# ═══════════════════════════════════════════════════════════════════════


class TestDatabaseToolAndGraphicInvariants:
    """Anti-regression tests for tool normalization, table filtering, and ref ordering."""

    def test_graphic_id_prefix_variants_resolve(self, db):
        ov = tools.get_topic_overview.func(topic_id="3869")
        table_graphic_id = next(g.id for g in ov.graphics if g.isTable)
        for variant in (
            f"graphic_{table_graphic_id}",
            f"graphic_table_{table_graphic_id}",
            f"Graphic-{table_graphic_id}",
            table_graphic_id,
            f"graphic-{table_graphic_id}",
        ):
            res = tools.get_graphic_content.func(graphic_id=variant)
            raw = res.markdown if hasattr(res, "markdown") else str(res)
            assert raw.startswith("### Graphic Table:"), f"Variant '{variant}' failed: {raw[:120]}"

    def test_topic_overview_only_returns_table_graphics(self, db):
        ov = tools.get_topic_overview.func(topic_id="3869")
        assert len(ov.graphics) > 0
        for g in ov.graphics:
            assert g.isTable is True, f"Missing isTable key on overview graphic {g.id}"

    def test_graphic_refs_follow_selection_order_deterministically(self, db):
        ov = tools.get_topic_overview.func(topic_id="3869")
        selected_ids = [g.id for g in ov.graphics if g.isTable][:3]
        assert len(selected_ids) >= 2

        tables = [
            PlannedCandidateTable(
                key=f"T{i + 1}",
                graphic_id=gid,
                title=f"Table {gid}",
                parent_topic_id="3869",
                excerpt="Table snippet",
                score=0.80 - i * 0.01,
                query_origin="dosing tables",
                from_m1=True,
                full_markdown=f"### Table {gid}\nRows",
                res_json="{}",
                ok=True,
            )
            for i, gid in enumerate(selected_ids)
        ]
        pool = PlannedCandidatePool(
            sections=[],
            tables=tables,
            topics=[],
            search_records=[],
            telemetry={"mode": "hybrid", "per_query": [{"query": "dosing tables", "match_type": "fts", "max_topic_sim": 0.72}]},
        )
        requested_order = list(reversed(selected_ids))
        requested_keys = [f"T{selected_ids.index(gid) + 1}" for gid in requested_order]

        mock_llm = ScriptedSequenceLLM([
            AIMessage(content=json.dumps({
                "intent": "dosing",
                "facets": ["tables"],
                "queries": [{"q": "dosing tables", "scope": "both", "want_tables": True}],
            })),
            AIMessage(content=json.dumps({
                "keep_sections": [],
                "keep_tables": requested_keys,
                "gap_queries": [],
            })),
            AIMessage(content="Consult the retrieved dosing tables."),
        ])
        agent = create_clinical_agent(
            llm=mock_llm,
            system_prompt="Clinical Prompt",
            hybrid_retriever=StubHybridRetriever(pool),
        )

        final_state = agent.invoke(create_initial_state("Show the dosing tables.", "Clinical Prompt"))
        ref_ids = [g["graphic_id"] for g in final_state["turn_context"]["structured_graphic_refs"]]
        assert ref_ids == requested_order


# ═══════════════════════════════════════════════════════════════════════
# 4. CLI Entry Point Greeting Routing
# ═══════════════════════════════════════════════════════════════════════


class TestRunSingleQueryGreetingRouting:
    """Greetings flow through the graph's zero-LLM small-talk node."""

    def test_greeting_is_routed_through_graph_with_zero_llm_calls(self, db, monkeypatch, capsys):
        import clinref.cli as run

        mock_llm = ScriptedSequenceLLM([AIMessage(content="Should not be called.")])
        monkeypatch.setattr(run, "create_llm", lambda *args, **kwargs: mock_llm)

        run.run_single_query("hello doctor!", "openai", "gpt-4o", str(DB_DIR))

        out = capsys.readouterr().out
        assert CANNED_SMALL_TALK_REPLY in out
        assert mock_llm.call_count == 0
