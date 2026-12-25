"""Integration tests against real UpToDate database files.

Requires the 7 SQLite databases in the project root directory.
Run with: pytest test_integration.py -v
"""

import json
import re
from pathlib import Path

import pytest

from clinref.data.database import ClinRefDatabase
from clinref.data.html_parser import (
    extract_graphics_from_outline,
    extract_outline_sections,
    extract_related_topics,
    extract_section_html,
    html_to_markdown,
    table_to_markdown,
)
from clinref.core.models import (
    FetchedSection,
    ToolCallRecord,
    TurnContext,
    extract_quantities,
)

# Database path — parent directory of python_prototype/
from clinref.paths import PROJECT_ROOT

DB_DIR = PROJECT_ROOT

# Skip all tests if databases not present
pytestmark = pytest.mark.skipif(
    not (DB_DIR / "utdasset.sqlite").exists(),
    reason="UpToDate databases not found in project root",
)


@pytest.fixture(scope="module")
def db():
    """Shared database connection for all integration tests."""
    d = ClinRefDatabase(DB_DIR)
    yield d
    d.close()


# ── Sample topic IDs with known good content ──────────────────────────
SAMPLE_TOPICS = ["1", "18", "20"]  # Practice Updates, Neurology, Oncology


class TestDatabaseAccess:
    """Verify database connections and basic queries."""

    def test_toc_accessible(self, db):
        rows = db.toc.execute("SELECT COUNT(*) AS cnt FROM TOC").fetchone()
        assert rows["cnt"] > 0

    def test_unidex_accessible(self, db):
        rows = db.unidex.execute("SELECT COUNT(*) AS cnt FROM topic").fetchone()
        assert rows["cnt"] > 0

    def test_asset_accessible(self, db):
        rows = db.asset.execute("SELECT COUNT(*) AS cnt FROM topic_asset").fetchone()
        assert rows["cnt"] > 0

    def test_get_topic_asset(self, db):
        asset = db.get_topic_asset("1")
        assert asset is not None
        assert "outlineHtml" in asset
        assert "bodyHtml" in asset
        assert len(asset["outlineHtml"]) > 0
        assert len(asset["bodyHtml"]) > 0

    def test_get_topic_title(self, db):
        title = db.get_topic_title("1")
        assert title is not None
        assert len(title) > 0

    def test_search_topics(self, db):
        results = db.search_topics("aspirin", limit=5)
        assert isinstance(results, list)

    def test_get_suggestions(self, db):
        suggestions = db.get_suggestions("aspirin", limit=10)
        assert isinstance(suggestions, list)


class TestOutlineParsing:
    """Test outline parsing against real HTML."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_outline_has_sections(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        assert outline is not None
        sections = extract_outline_sections(outline)
        assert len(sections) >= 3, f"Topic {topic_id} should have >= 3 sections"

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_sections_have_ids_and_titles(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        sections = extract_outline_sections(outline)
        for sec in sections:
            assert "id" in sec and sec["id"], f"Section missing id: {sec}"
            assert "title" in sec and sec["title"], f"Section missing title: {sec}"

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_section_ids_are_unique(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        sections = extract_outline_sections(outline)
        ids = [s["id"] for s in sections]
        assert len(ids) == len(set(ids)), f"Duplicate section IDs in topic {topic_id}"


class TestGraphicsParsing:
    """Test graphic metadata extraction against real HTML."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_graphics_have_required_fields(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        graphics = extract_graphics_from_outline(outline)
        for g in graphics:
            assert "id" in g and g["id"], f"Graphic missing id: {g}"
            assert "type" in g, f"Graphic missing type: {g}"
            assert "is_table" in g, f"Graphic missing is_table: {g}"
            assert "title" in g, f"Graphic missing title: {g}"

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_table_graphics_identified(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        graphics = extract_graphics_from_outline(outline)
        tables = [g for g in graphics if g["is_table"]]
        figures = [g for g in graphics if not g["is_table"]]
        # At least verify the classification is consistent
        for t in tables:
            assert t["type"] == "graphic_table"
        for f in figures:
            assert f["type"] != "graphic_table"

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_graphics_deduplicated(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        graphics = extract_graphics_from_outline(outline)
        ids = [g["id"] for g in graphics]
        assert len(ids) == len(set(ids)), f"Duplicate graphic IDs in topic {topic_id}"


class TestRelatedTopics:
    """Test related topic extraction."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_related_topics_are_valid(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        related = extract_related_topics(outline)
        for r in related:
            assert "id" in r and r["id"], f"Related topic missing id: {r}"
            assert "title" in r and r["title"], f"Related topic missing title: {r}"
            # IDs should be numeric
            assert r["id"].isdigit(), f"Non-numeric related topic ID: {r['id']}"


class TestSectionExtraction:
    """Test section HTML extraction from real body HTML."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS[:2])  # Limit to avoid slow tests
    def test_each_section_extracts_without_error(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        body = db.get_topic_body(topic_id)
        sections = extract_outline_sections(outline)
        errors = []
        for sec in sections:
            try:
                result = extract_section_html(body, outline, sec["id"])
                # Should be None or a non-empty string
                if result is not None and len(result) == 0:
                    errors.append(f"Section {sec['id']} returned empty string")
            except Exception as e:
                errors.append(f"Section {sec['id']} raised {type(e).__name__}: {e}")
        assert not errors, f"Errors extracting sections from topic {topic_id}:\n" + "\n".join(errors)

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS[:2])
    def test_section_html_contains_expected_content(self, db, topic_id):
        """Extracted section HTML should contain the section's own id attribute."""
        outline = db.get_topic_outline(topic_id)
        body = db.get_topic_body(topic_id)
        sections = extract_outline_sections(outline)
        for sec in sections[:5]:
            html = extract_section_html(body, outline, sec["id"])
            if html is not None:
                # The section's start element should have the id
                assert sec["id"] in html, (
                    f"Section {sec['id']} HTML doesn't contain its own id attribute"
                )


class TestMarkdownConversion:
    """Test HTML-to-markdown conversion against real content."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS[:2])
    def test_markdown_conversion_no_html_tags(self, db, topic_id):
        """Converted markdown should not contain raw HTML tags."""
        outline = db.get_topic_outline(topic_id)
        body = db.get_topic_body(topic_id)
        sections = extract_outline_sections(outline)
        for sec in sections[:5]:
            html = extract_section_html(body, outline, sec["id"])
            if html:
                md = html_to_markdown(html)
                # Should not contain opening HTML tags (except possibly in code blocks)
                assert "<h" not in md.lower() or md.count("<h") == 0, (
                    f"Markdown for section {sec['id']} still contains HTML heading tags"
                )

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS[:2])
    def test_markdown_has_content_for_nontrivial_sections(self, db, topic_id):
        """Sections with >500 chars of HTML should produce >50 chars of markdown."""
        outline = db.get_topic_outline(topic_id)
        body = db.get_topic_body(topic_id)
        sections = extract_outline_sections(outline)
        short_sections = 0
        for sec in sections:
            html = extract_section_html(body, outline, sec["id"])
            if html and len(html) > 500:
                md = html_to_markdown(html)
                if len(md) < 50:
                    short_sections += 1
        # Allow some short sections (sub-headings with minimal content)
        total_big = sum(
            1 for sec in sections
            if (h := extract_section_html(body, outline, sec["id"])) and len(h) > 500
        )
        if total_big > 0:
            ratio = short_sections / total_big
            assert ratio < 0.3, (
                f"Too many big-HTML sections producing short markdown: "
                f"{short_sections}/{total_big} ({ratio:.0%})"
            )


class TestGraphicTableMarkdown:
    """Test that real graphic table content converts to valid markdown tables."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS)
    def test_table_graphics_produce_markdown_tables(self, db, topic_id):
        outline = db.get_topic_outline(topic_id)
        graphics = extract_graphics_from_outline(outline)
        tables = [g for g in graphics if g["is_table"]]

        for g in tables[:2]:  # Test first 2 tables per topic
            asset = db.get_graphic_asset(g["id"])
            if not asset:
                continue
            html = asset.get("html", "") or asset.get("content", "")
            if not html:
                continue

            md = table_to_markdown(html)
            # Should contain pipe characters (markdown table syntax)
            assert "|" in md, f"Table graphic {g['id']} markdown has no pipes"
            # Should contain separator row
            assert "---" in md, f"Table graphic {g['id']} markdown has no separator"


class TestSafetyValidationWithRealData:
    """Test safety validation using realistic scenarios from real data."""

    def test_realistic_successful_turn(self, db):
        """Simulate a complete turn: search → outline → section → answer → validate."""
        # Use topic 1 (Practice Changing Updates)
        sections = extract_outline_sections(db.get_topic_outline("1"))
        first_sec = sections[0]

        # Simulate tool call record
        ctx = TurnContext(
            tool_calls=[
                ToolCallRecord(
                    tool_name="get_topic_sections_text",
                    arguments={"topic_id": "1", "section_ids": [first_sec["id"]]},
                    result="Mock section content for testing",
                    success=True,
                )
            ],
            answer=(
                "Based on the evidence, the recommended approach is discussed in the source."
            ),
            tool_results=["Mock section content for testing"],
            fetched_sections=[
                FetchedSection(
                    topic_id="1",
                    section_id=first_sec["id"],
                    section_title=first_sec["title"],
                )
            ],
        )
        assert ctx.has_evidence

    def test_invented_number_detection_with_real_content(self, db):
        """Clinical quantities not in tool results should be detected."""
        answer = "The recommended dose is 750 mg three times daily."
        tool_results = ["The dose is 500 mg twice daily."]
        ans_q = extract_quantities(answer)
        res_q = extract_quantities(" ".join(tool_results))
        unverified = set(ans_q.keys()) - set(res_q.keys())
        assert "750 mg" in unverified

    def test_structural_numbers_not_flagged(self, db):
        """Section numbers, years, list markers should not be treated as clinical quantities."""
        answer = (
            "1. Introduction\n"
            "2. Methods\n"
            "See section 3.1.\n"
            "The year 2024 guidelines.\n"
            "Class IIa recommendation."
        )
        ans_q = extract_quantities(answer)
        assert len(ans_q) == 0


class TestFullPipeline:
    """End-to-end pipeline test: database → parse → markdown → validate."""

    @pytest.mark.parametrize("topic_id", SAMPLE_TOPICS[:1])
    def test_full_pipeline(self, db, topic_id):
        """Complete pipeline: load topic → extract sections → convert → validate."""
        asset = db.get_topic_asset(topic_id)
        assert asset is not None

        outline_html = asset["outlineHtml"]
        body_html = asset["bodyHtml"]

        sections = extract_outline_sections(outline_html)
        graphics = extract_graphics_from_outline(outline_html)
        related = extract_related_topics(outline_html)

        assert len(sections) > 0
        assert isinstance(graphics, list)
        assert isinstance(related, list)

        # Convert first 3 sections to markdown
        md_results = []
        for sec in sections[:3]:
            html = extract_section_html(body_html, outline_html, sec["id"])
            if html:
                md = html_to_markdown(html)
                md_results.append((sec["id"], md))

        # All converted markdown should be non-empty
        for sec_id, md in md_results:
            assert len(md) > 0, f"Empty markdown for section {sec_id}"

        # Build a realistic citation from first section
        if md_results:
            first_id, first_md = md_results[0]
            first_title = sections[0]["title"]
            topic_title = db.get_topic_title(topic_id) or topic_id

            answer = (
                f"Based on the clinical evidence:\n\n"
                f"{first_md[:200]}..."
            )

            ctx = TurnContext(
                tool_calls=[
                    ToolCallRecord(
                        tool_name="get_topic_sections_text",
                        arguments={"topic_id": topic_id, "section_ids": [first_id]},
                        result=first_md[:500],
                        success=True,
                    )
                ],
                answer=answer,
                tool_results=[first_md[:500]],
                fetched_sections=[
                    FetchedSection(
                        topic_id=topic_id,
                        section_id=first_id,
                        section_title=first_title,
                    )
                ],
            )

            assert ctx.has_evidence


class TestRealDatabasePureSearchPipeline:
    """Test tools.search_topics and tools.get_topic_overview against real database for 3-stage pipeline."""

    def test_search_topics_returns_pure_candidate_list(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        data = tools.search_topics.func(query="atrial fibrillation")
        assert len(data.results) > 0, "Expected search results for 'atrial fibrillation'"
        top_match = data.results[0]
        assert top_match.id and top_match.title
        assert not hasattr(top_match, "outline"), "search_topics should return candidate topics without embedded outline"

    @pytest.mark.parametrize("query", ["asthma", "gout", "apixaban", "pneumonia"])
    def test_search_topics_and_get_overview_pipeline(self, db, query):
        import clinref.data.tools as tools
        tools.init_tools(db)

        data = tools.search_topics.func(query=query)
        assert hasattr(data, "results")
        if data.results:
            top_id = data.results[0].id
            overview_data = tools.get_topic_overview.func(topic_id=top_id)
            assert hasattr(overview_data, "sections")
            assert hasattr(overview_data, "graphics")


class TestDiverseHTMLHandling:
    """Test section extraction and clean markdown conversion across diverse real topics."""

    DIVERSE_TOPIC_IDS = ["1", "18", "20", "50", "100", "200", "300", "500", "1000", "1500"]

    def test_html_cleaned_across_diverse_topics(self, db):
        clean_failures = []
        for tid in self.DIVERSE_TOPIC_IDS:
            if not db.get_topic_asset(tid):
                continue
            outline = db.get_topic_outline(tid)
            body = db.get_topic_body(tid)
            if not outline or not body:
                continue
            sections = extract_outline_sections(outline)
            for sec in sections[:3]:  # Check first 3 sections per topic
                html = extract_section_html(body, outline, sec["id"])
                if not html:
                    continue
                md = html_to_markdown(html)
                # Check for remaining HTML tags (opening h1-h6, div, span, script, style)
                if re.search(r"<(?:div|span|script|style|h[1-6]|p)\b", md, re.IGNORECASE):
                    clean_failures.append(f"Topic {tid} Section {sec['id']} has raw HTML tags")
                # Check for uncleaned footnote references like [1], [1, 2]
                if re.search(r"\[\d+(?:\s*[-,]\s*\d+)*\]", md):
                    clean_failures.append(f"Topic {tid} Section {sec['id']} has uncleaned footnotes")
        assert not clean_failures, "HTML cleaning issues found:\n" + "\n".join(clean_failures)


class TestCalculatorSupport:
    """Test calculator topic support and full-text fallback."""

    def test_search_topics_returns_calculator(self, db):
        from clinref.data.tools import init_tools, search_topics
        init_tools(db)
        data = search_topics.func(query="ascvd risk calculator")
        assert len(data.results) > 0

    def test_get_topic_sections_text_calculator_fallback(self, db):
        from clinref.data.tools import init_tools, get_topic_sections_text
        init_tools(db)
        data = get_topic_sections_text.func(topic_id="148929", section_ids=["FULL"])
        assert data.topicTitle
        assert "=== Calculator:" in data.markdown
        assert "Age" in data.markdown or "Inputs" in data.markdown

    def test_search_fts_multiword_query(self, db):
        """Verify that multi-word clinical queries find topics via non-FTS unidex.en.sqlite search."""
        results = db.search_topics("asthma management", limit=5)
        assert len(results) > 0
        titles = [r["title"].lower() for r in results]
        assert any("asthma" in t for t in titles)

    def test_premature_interception_node_in_agent_workflow(self, db):
        """Verify that LLM text output before tool execution on clinical query routes to intercept_premature."""
        from langchain_core.messages import AIMessage, HumanMessage
        from clinref.agent.orchestrator import create_clinical_agent
        from clinref.core.models import TurnContext

        class ScriptedSequenceLLM:
            def __init__(self, responses):
                self.responses = list(responses)
                self.call_count = 0
            def bind_tools(self, tools):
                return self
            def invoke(self, messages, config=None):
                if self.call_count < len(self.responses):
                    resp = self.responses[self.call_count]
                    self.call_count += 1
                    return resp
                return AIMessage(content="Final safe text without dosage.")

        # Turn 1: Premature assertion with dosage
        resp1 = AIMessage(content="Recommended dosage is 10 mg daily.")
        # Turn 2: Safe response after receiving interception prompt
        resp2 = AIMessage(content="Consulting clinical guidance.")

        llm = ScriptedSequenceLLM([resp1, resp2])
        agent = create_clinical_agent(llm=llm, tools=[], system_prompt="Test", max_premature_retries=2)

        initial_state = {
            "messages": [HumanMessage(content="What is the apixaban dose?")],
            "system_prompt": "Test",
            "turn_context": TurnContext().model_dump(),
            "user_question": "What is the apixaban dose?",
            "retry_count": 0,
            "validation_result": None,
            "tool_rounds": 0,
            "premature_retries": 0,
        }
        final_state = agent.invoke(initial_state)
        # Verify intercept_premature ran and added interception prompt message
        messages = final_state["messages"]
        interception_msgs = [m for m in messages if isinstance(m, HumanMessage) and "SYSTEM NOTICE: PREMATURE RESPONSE INTERCEPTED" in m.content]
        assert len(interception_msgs) >= 1
        assert final_state["premature_retries"] >= 1

    def test_get_topic_sections_text_empty_section_ids_defaults(self, db):
        """Calling get_topic_sections_text with empty section_ids returns an in-band error (Change 4)."""
        from clinref.data.tools import init_tools, get_topic_sections_text
        init_tools(db)
        data = get_topic_sections_text.func(topic_id="1", section_ids=[])
        assert data.error is not None
        assert "sectionIds cannot be empty" in data.error
        assert data.markdown == ""


class TestGetTopicOverviewIntegration:
    """Integration tests for get_topic_overview against live UpToDate SQLite databases."""

    def test_real_article_topic_overview(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        # Topic 1: Known medical narrative article
        data = tools.get_topic_overview.func(topic_id="1")

        assert data.error is None
        assert data.topicId == "1"
        assert len(data.title) > 0
        # topicType comes from the payload's topicInfo.type, not a content-shape guess
        assert data.topicType in {"medical", "drug", "narrative"}
        assert len(data.sections) >= 3
        assert data.markdown == ""

    def test_real_calculator_topic_overview(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        # Topic 148929: AHA PREVENT Risk Calculator
        data = tools.get_topic_overview.func(topic_id="148929")

        assert data.error is None
        assert data.topicId == "148929"
        assert data.topicType == "calc"
        assert len(data.sections) == 1
        assert data.sections[0].id == "FULL"
        assert "=== Calculator:" in data.markdown

    def test_overview_and_sections_retrieval_real_database(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        overview_res = tools.get_topic_overview.func(topic_id="1")
        assert len(overview_res.sections) >= 3
        first_sid = overview_res.sections[0].id

        # Fetch section on demand
        sec_res = tools.get_topic_sections_text.func(topic_id="1", section_ids=[first_sid])
        assert first_sid in sec_res.sectionTitles
        assert f"=== Section: {first_sid} ===" in sec_res.markdown

    def test_nonexistent_topic_real_database(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        data = tools.get_topic_overview.func(topic_id="99999999")
        assert data.error is not None
        assert "Topic not found: 99999999" in data.error

    def test_gap_tolerant_multi_token_and_anchor_fallback_real_database(self, db):
        import clinref.data.tools as tools
        tools.init_tools(db)

        # "pleural eosinophilia" previously fell back to systemic eosinophilia;
        # now gap-tolerant multi-token matching resolves Pleural fluid eosinophilia at rank #1.
        pe_res = tools.search_topics.func(query="pleural eosinophilia")
        assert pe_res.matchType == "multi_token"
        assert "pleural fluid eosinophilia" in pe_res.results[0].title.lower()

        # "warfarin ibuprofen" drops "warfarin" in anchor_fallback -> must surface droppedTokens + refine_with
        wi_res = tools.search_topics.func(query="warfarin ibuprofen")
        assert wi_res.matchType == "anchor_fallback"
        assert "warfarin" in wi_res.droppedTokens
        assert "Partial anchor match" in wi_res.message
        assert any("warfarin" in s.lower() for s in wi_res.refine_with)

        # Broad query "asthma" proactively exposes curated sub-intent refine_with terms
        asthma_res = tools.search_topics.func(query="asthma")
        assert asthma_res.matchType == "exact"
        assert any("exacerbation" in s.lower() for s in asthma_res.refine_with)

        # "a1c" exact key must beat replac '=' internal stem mapping ('aic')
        a1c_detail = db.search_topics_detailed("a1c")
        assert a1c_detail["match_type"] == "exact"
        assert a1c_detail["effective_query"] == "a1c"

    def test_fts5_hybrid_section_and_table_hints_real_database(self, db):
        import clinref.data.tools as tools
        if not db.has_fts_db():
            pytest.skip("clinref_fts5.db not built")
        tools.init_tools(db)

        res = tools.search_topics.func(query="fiber foods")
        assert res.results
        assert res.matchedSections or res.matchedTables
        assert any(s.topicId == "2636" for s in res.matchedSections)
        assert any(t.graphicId in ("52349", "82094", "122822") for t in res.matchedTables)

        res_preg = tools.search_topics.func(query="fiber constipation pregnancy")
        assert res_preg.results
        assert any(s.topicId in ("453", "112420", "111631") for s in res_preg.matchedSections)
        assert any(s.topicId == "16659" and s.sectionId == "H6761904" for s in res_preg.matchedSections)



