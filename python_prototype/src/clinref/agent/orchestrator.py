r"""Two-Stage clinical retrieval agent — mirrors Kotlin ClinicalOrchestrator architecture exactly.

Deterministic Two-Stage Pipeline:
  Stage 0: Small-talk regex router (zero LLM calls)
  Stage 1: Ephemeral evidence retrieval while-loop (tools bound, 3-tier candidate chaining,
           Option A related-topic gating, inline auto-prefetch, 1-pass pause retry)
  Stage 2: Closed-book clinical synthesis (ZERO database tools bound, conditioned strictly
           on <retrieved_evidence>, direct return without post-hoc regex gating)
"""

from __future__ import annotations

import json
import re
import uuid
from typing import Annotated, Any, Callable, Optional, TypedDict, Union
from typing_extensions import NotRequired

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage, ToolMessage
from langchain_core.tools import BaseTool
from langgraph.graph import END, StateGraph
from langgraph.graph.message import add_messages

from clinref.agent.decision_gates import (
    DecisionConfig,
    RankedItem,
    build_prefetched_digest,
    enrich_overview_for_off_mode,
    inject_overview_rerank_into_json,
    inject_rerank_into_tool_json,
    inject_search_rerank_into_json,
    is_summary_and_recommendations_title,
    rank_overview_items,
    rank_search_candidates,
)
from clinref.core.models import (
    FetchedGraphic,
    FetchedSection,
    GraphicRef,
    NO_SECTIONS_BLOCKED_REASON,
    NO_TOOLS_BLOCKED_REASON,
    PatientProfile,
    ToolCallRecord,
    TopicRef,
    TurnContext,
    ValidationResult,
)
from clinref.agent.planner import (
    PLANNER_SYSTEM_PROMPT,
    SELECTOR_SYSTEM_PROMPT,
    PlannedQuery,
    RetrievalPlan,
    format_planner_user_prompt,
    format_recent_history,
    format_selector_user_prompt,
    invoke_llm_resilient,
    pack_evidence_budget,
    parse_retrieval_plan,
    parse_selection_decision,
)
from clinref.core.reasoning import content_to_text, strip_reasoning
from clinref.core.router import (
    CANNED_SMALL_TALK_REPLY,
    small_talk,
)
from clinref.agent.prompts import (
    CANONICAL_ABSTENTION,
    NOTHING_RETRIEVED_PLACEHOLDER,
    RETRIEVAL_RERANK_SYSTEM_PROMPT,
    RETRIEVAL_SYSTEM_PROMPT,
    SYNTHESIS_SYSTEM_PROMPT,
    build_evidence_gate_pause_prompt,
    build_premature_interception_prompt,
    evidence_summary_from,
    format_synthesis_prompt,
)

MAX_RERANK_RETRIEVAL_ROUNDS = 7

GRAPHIC_PREFIX_RE = re.compile(r"(?i)^(?:graphic[-_]?(?:table[-_]?)?|table[-_]?)")


def _clean_graphic_id(gid: Any) -> str:
    return GRAPHIC_PREFIX_RE.sub("", str(gid or "")).strip()


def _lookup_db_topic_title(topic_id: str) -> Optional[str]:
    """Fallback database lookup for topic title if title is missing or numeric."""
    if not topic_id:
        return None
    try:
        from clinref.data.tools import _db
        if _db is not None:
            db_title = _db.get_topic_title(topic_id)
            if db_title and not str(db_title).isdigit():
                return str(db_title)
    except Exception:
        pass
    return None


def _to_dict(obj: Any) -> dict[str, Any]:
    """Convert a Pydantic model, dict, or JSON string to a plain dict."""
    if obj is None:
        return {}
    if hasattr(obj, "model_dump"):
        return obj.model_dump()
    if isinstance(obj, dict):
        return obj
    if isinstance(obj, str):
        try:
            parsed = json.loads(obj)
            if isinstance(parsed, dict):
                return parsed
        except Exception:
            pass
    return {}


class AgentState(TypedDict):
    messages: Annotated[list[BaseMessage], add_messages]
    system_prompt: str
    turn_context: dict  # Serialized TurnContext
    user_question: str  # Original user question
    gate1_retries: int  # Stage 1 pause retries (max 1)
    gate2_revisions: int  # Retained for state schema compatibility
    gate2_escalations: int  # Retained for state schema compatibility
    validation_result: Optional[dict]
    tool_rounds: int  # Number of execute_tools passes this turn
    premature_retries: int  # Number of premature interception retries
    decision_telemetry: NotRequired[dict]  # Phase 1 retrieval rerank telemetry


def _build_tool_map(tools: list[BaseTool]) -> dict[str, Callable]:
    """Build name -> invoke mapping for manual tool execution."""
    return {t.name: t for t in tools}


def extract_section_text_from_markdown(full_markdown: str, section_id: str) -> str:
    """Extract section markdown under '=== Section: {section_id} ==='. Parity with Kotlin extractSectionText."""
    if section_id.upper() == "FULL":
        return full_markdown.strip()
    header_pattern = f"=== Section: {section_id} ==="
    start_index = full_markdown.find(header_pattern)
    if start_index == -1:
        return full_markdown.strip()
    text_start = start_index + len(header_pattern)
    next_header_index = full_markdown.find("=== Section: ", text_start)
    if next_header_index != -1:
        return full_markdown[text_start:next_header_index].strip()
    return full_markdown[text_start:].strip()


def _tool_key(raw_name: str) -> str:
    """Canonical tool key: ignores snake_case vs camelCase (mirrors Kotlin normalizeToolName)."""
    return re.sub(r"[^a-z0-9]", "", (raw_name or "").lower())


def create_clinical_agent(
    llm: Any = None,
    tools: Optional[list[BaseTool]] = None,
    system_prompt: str = "",
    callbacks: Optional[list] = None,
    max_tool_retries: int = 10,
    max_safety_retries: int = 2,
    max_premature_retries: int = 2,
    llm_with_tools: Any = None,
    llm_tool_free: Any = None,
    decision_client: Any = None,
    decision_config: Optional[DecisionConfig] = None,
    hybrid_retriever: Any = None,
    retrieval_mode: str = "legacy",
    llm_planner: Any = None,
    rate_pacer: Any = None,
    max_evidence_chars: int = 56_000,
    max_synthesis_sections: int = 12,
    max_synthesis_tables: int = 6,
):
    """Create the procedural two-stage clinical retrieval agent graph.

    Args:
        llm: Base LangChain chat model used to derive tool-bound and tool-free models
        tools: List of tool functions
        system_prompt: System prompt text
        callbacks: List of callback handlers
        max_tool_retries: Max execute_tools rounds before routing to validation (default 10)
        max_safety_retries: Max retries (retained for signature compatibility)
        max_premature_retries: Max premature interception retries
        llm_with_tools: LangChain chat model with tools bound (Stage 1: Evidence Gathering)
        llm_tool_free: LangChain chat model with zero tools bound (Stage 2: Clinical Synthesis)
        decision_client: Optional DecisionClient for `gemini-decision-2` retrieval reranking
        decision_config: Optional DecisionConfig controlling active Stage 1 reranking options
        hybrid_retriever: Optional LocalHybridRetriever for EmbeddingGemma 2 hybrid retrieval
        retrieval_mode: `"planned"` (Plan -> Fan-Out -> Select/1-Pass Gap-Fill -> Budgeted Synthesis)
                        or `"legacy"` (existing Stage 1 tool loop, default for backwards compatibility)
        llm_planner: Optional lightweight LLM for Planner & Selector steps in `"planned"` mode
        rate_pacer: Optional RatePacer enforcing minimum interval between LLM calls (e.g. 5 RPM)
        max_evidence_chars: Hard character budget for Stage 2 `<retrieved_evidence>` in `"planned"` mode
        max_synthesis_sections: Max sections promoted to Stage 2 in `"planned"` mode
        max_synthesis_tables: Max graphic tables promoted to Stage 2 in `"planned"` mode
    """
    dec_cfg = decision_config or DecisionConfig()
    if tools is None:
        tools = []

    if llm_with_tools is None:
        if llm is not None:
            if tools and hasattr(llm, "bind_tools"):
                try:
                    llm_with_tools = llm.bind_tools(tools)
                except Exception:
                    llm_with_tools = llm
            else:
                llm_with_tools = llm
        else:
            raise ValueError("Either llm or llm_with_tools must be provided")

    if llm_tool_free is None:
        llm_tool_free = llm if llm is not None else llm_with_tools

    planner_llm = llm_planner if llm_planner is not None else llm_tool_free
    planned_mode = (retrieval_mode or "legacy").strip().lower() == "planned"
    ephemeral_pools: dict[str, Any] = {}

    tool_map = _build_tool_map(tools)
    effective_premature_retries = max_premature_retries
    rerank_active = decision_client is not None and dec_cfg.enable_retrieval_rerank
    local_prefetch_active = (not planned_mode) and hybrid_retriever is not None and not rerank_active and bool(
        getattr(hybrid_retriever, "is_ready", False)
    )
    effective_max_tool_rounds = (
        MAX_RERANK_RETRIEVAL_ROUNDS if (rerank_active and max_tool_retries == 10) else max_tool_retries
    )

    # ── Stage 0: Small-Talk Gating ─────────────────────────────────────

    def node_small_talk_reply(state: AgentState) -> dict:
        """Stage 0 small talk: returns the canned greeting with zero LLM calls."""
        return {"messages": [AIMessage(content=CANNED_SMALL_TALK_REPLY)]}

    def route_after_question(state: AgentState) -> str:
        """Conditional entry point: route on the question at entry."""
        if small_talk(str(state.get("user_question", ""))):
            return "small_talk_reply"
        if planned_mode and not rerank_active:
            return "node_plan_retrieval"
        if local_prefetch_active:
            return "node_local_prefetch"
        return "node_evidence_gathering"

    # ── Planned Retrieval Mode (Plan -> Fan-Out -> Select / 1 Gap-Fill) ─

    def _patient_block_from_tc(tc: TurnContext) -> str:
        return tc.patient_profile.to_system_block() if tc.patient_profile else ""

    def _run_fanout_queries(queries: list[PlannedQuery], intent: str, need_calculator: bool, max_secs: int, max_tbls: int):
        import clinref.data.tools as tools_mod
        from clinref.embeddings.hybrid import fanout_lexical_only

        active_db = tools_mod._db
        if active_db is None:
            return None
        if hybrid_retriever is not None and bool(getattr(hybrid_retriever, "is_ready", False)):
            return hybrid_retriever.search_hybrid_batch(
                queries,
                db=active_db,
                intent=intent,
                need_calculator=need_calculator,
                max_candidate_sections=max_secs,
                max_candidate_tables=max_tbls,
                max_sections_per_topic=2 if len(queries) > 1 else 3,
                tools_mod=tools_mod,
            )
        return fanout_lexical_only(
            queries,
            db=active_db,
            intent=intent,
            max_candidate_sections=max_secs,
            max_candidate_tables=max_tbls,
            max_sections_per_topic=2 if len(queries) > 1 else 3,
            tools_mod=tools_mod,
        )

    def _record_pool_search_meta(pool: Any, tc: TurnContext) -> None:
        if pool is None:
            return
        for q_text, raw_dict, res_json in pool.search_records:
            _record_tool_outcome("searchTopics", {"query": q_text}, raw_dict, res_json, True, tc)

    def _promote_section_candidate(sec: Any, tc: TurnContext) -> bool:
        pair = (sec.topic_id, sec.section_id)
        if any((s.topic_id, s.section_id) == pair for s in tc.fetched_sections):
            return False
        if sec.topic_title and not sec.topic_title.isdigit():
            tc.topic_titles[sec.topic_id] = sec.topic_title
        if sec.section_id != "FULL" and sec.heading:
            tc.outline_sections.setdefault(sec.topic_id, {}).setdefault(sec.section_id, sec.heading)
        tc.fetched_sections.append(
            FetchedSection(
                topic_id=sec.topic_id,
                section_id=sec.section_id,
                topic_title=sec.topic_title,
                section_title=sec.heading,
                content_snippet=sec.full_markdown,
                relevance_score=float(sec.score),
            )
        )
        tc.tool_calls.append(
            ToolCallRecord(
                tool_name="getTopicOverview" if sec.section_id == "FULL" else "getTopicSectionsText",
                arguments={"topic_id": sec.topic_id} if sec.section_id == "FULL" else {"topic_id": sec.topic_id, "section_ids": [sec.section_id]},
                result=sec.res_json,
                success=bool(sec.ok),
            )
        )
        return True

    def _promote_table_candidate(tbl: Any, tc: TurnContext) -> bool:
        clean_gid = _clean_graphic_id(tbl.graphic_id)
        if clean_gid in {_clean_graphic_id(g) for g in tc.graphic_ids}:
            return False
        if tbl.title:
            tc.graphic_titles[clean_gid] = tbl.title
        if tbl.parent_topic_id:
            tc.graphic_to_topic[clean_gid] = tbl.parent_topic_id
        tc.graphic_ids.append(clean_gid)
        tc.fetched_graphics.append(
            FetchedGraphic(
                graphic_id=clean_gid,
                title=tbl.title,
                topic_id=tbl.parent_topic_id or "",
                topic_title=tc.topic_titles.get(tbl.parent_topic_id, "") if tbl.parent_topic_id else "",
                markdown=tbl.full_markdown,
                relevance_score=float(tbl.score),
            )
        )
        tc.tool_calls.append(
            ToolCallRecord(
                tool_name="getGraphicContent",
                arguments={"graphic_id": clean_gid},
                result=tbl.res_json,
                success=bool(tbl.ok),
            )
        )
        return True

    def node_plan_retrieval(state: AgentState) -> dict:
        user_question = str(state.get("user_question", "")).strip()
        tc = TurnContext(**state["turn_context"])
        config = {"callbacks": callbacks} if callbacks else {}
        history_block = format_recent_history(state.get("messages") or [], current_question=user_question, max_turns=4)
        messages = [
            SystemMessage(content=PLANNER_SYSTEM_PROMPT),
            HumanMessage(content=format_planner_user_prompt(user_question, _patient_block_from_tc(tc), history_block=history_block)),
        ]
        response = invoke_llm_resilient(
            planner_llm,
            messages,
            config=config,
            pacer=rate_pacer,
            max_retries=2,
            backoff_s=4.0,
            label="planner",
        )
        raw_content = response.content if isinstance(response, AIMessage) else response
        plan = parse_retrieval_plan(raw_content, fallback_query=user_question, max_queries=5)
        telemetry = dict(state.get("decision_telemetry") or {})
        telemetry["plan"] = {
            "ok": plan.raw_ok,
            "intent": plan.intent,
            "facets": list(plan.facets),
            "queries": [{"q": q.q, "scope": q.scope, "want_tables": q.want_tables} for q in plan.queries],
            "need_drug_monographs": plan.need_drug_monographs,
            "need_calculator": plan.need_calculator,
        }
        return {"decision_telemetry": telemetry}

    def node_fanout_retrieve(state: AgentState) -> dict:
        tc = TurnContext(**state["turn_context"])
        telemetry = dict(state.get("decision_telemetry") or {})
        plan_dict = telemetry.get("plan") or {}
        queries = [
            PlannedQuery(
                q=str(q.get("q") or ""),
                scope=str(q.get("scope") or "both"),  # type: ignore[arg-type]
                want_tables=bool(q.get("want_tables", True)),
            )
            for q in (plan_dict.get("queries") or [])
            if str(q.get("q") or "").strip()
        ]
        intent = str(plan_dict.get("intent") or "general")
        need_calc = bool(plan_dict.get("need_calculator", False))

        pool = _run_fanout_queries(
            queries,
            intent=intent,
            need_calculator=need_calc,
            max_secs=36,
            max_tbls=16,
        )
        _record_pool_search_meta(pool, tc)
        pool_key = uuid.uuid4().hex
        if pool is not None:
            ephemeral_pools[pool_key] = pool
        telemetry["fanout"] = pool.telemetry if pool is not None else {"mode": "none", "candidate_sections": 0, "candidate_tables": 0}
        telemetry["_pool_key"] = pool_key

        # Check safe fast-path for single-entity exact hits (skips selector -> 2 LLM calls total).
        fast_path = False
        if pool is not None and len(queries) == 1 and len(plan_dict.get("facets") or []) <= 2 and intent != "ddx":
            pq = (pool.telemetry.get("per_query") or [{}])[0] if pool.telemetry.get("per_query") else {}
            is_exact = str(pq.get("match_type") or "").lower() in {"exact", "normalized"}
            max_sim = float(pq.get("max_topic_sim") or 0.0)
            if pool.sections and is_exact and (pool.telemetry.get("mode") != "hybrid" or max_sim >= 0.80):
                fast_path = True
                for sec in pool.sections[: min(8, max_synthesis_sections)]:
                    _promote_section_candidate(sec, tc)
                for tbl in pool.tables[: min(4, max_synthesis_tables)]:
                    _promote_table_candidate(tbl, tc)
                ephemeral_pools.pop(pool_key, None)
                telemetry.pop("_pool_key", None)
        telemetry["fast_path_skipped_selector"] = fast_path
        return {"turn_context": tc.model_dump(), "decision_telemetry": telemetry}

    def route_after_fanout(state: AgentState) -> str:
        telemetry = state.get("decision_telemetry") or {}
        if telemetry.get("fast_path_skipped_selector"):
            return "node_clinical_synthesis"
        pool_key = telemetry.get("_pool_key")
        pool = ephemeral_pools.get(pool_key) if pool_key else None
        if pool is None or (not pool.sections and not pool.tables):
            if pool_key:
                ephemeral_pools.pop(pool_key, None)
            return "node_clinical_synthesis"
        return "node_select_evidence"

    def node_select_evidence(state: AgentState) -> dict:
        user_question = str(state.get("user_question", "")).strip()
        tc = TurnContext(**state["turn_context"])
        telemetry = dict(state.get("decision_telemetry") or {})
        pool_key = telemetry.pop("_pool_key", None)
        pool = ephemeral_pools.pop(pool_key, None) if pool_key else None
        if pool is None:
            return {"turn_context": tc.model_dump(), "decision_telemetry": telemetry}

        plan_dict = telemetry.get("plan") or {}
        plan = RetrievalPlan(
            intent=str(plan_dict.get("intent") or "general"),
            facets=tuple(plan_dict.get("facets") or ()),
        )
        sec_entries = [
            (
                s.key,
                f"{s.topic_title} ({s.topic_subtype}) > {s.heading} [score={s.score:.3f}] | {s.excerpt}",
            )
            for s in pool.sections
        ]
        tbl_entries = [
            (
                t.key,
                f"{t.title} [score={t.score:.3f}{', M1' if t.from_m1 else ''}] | {t.excerpt}",
            )
            for t in pool.tables
        ]
        config = {"callbacks": callbacks} if callbacks else {}
        history_block = format_recent_history(state.get("messages") or [], current_question=user_question, max_turns=4)
        messages = [
            SystemMessage(content=SELECTOR_SYSTEM_PROMPT),
            HumanMessage(
                content=format_selector_user_prompt(
                    user_question,
                    plan,
                    sec_entries,
                    tbl_entries,
                    patient_block=_patient_block_from_tc(tc),
                    history_block=history_block,
                )
            ),
        ]
        response = invoke_llm_resilient(
            planner_llm,
            messages,
            config=config,
            pacer=rate_pacer,
            max_retries=2,
            backoff_s=4.0,
            label="selector",
        )
        raw_content = response.content if isinstance(response, AIMessage) else response
        sec_by_key = {s.key: s for s in pool.sections}
        tbl_by_key = {t.key: t for t in pool.tables}
        decision = parse_selection_decision(
            raw_content,
            sec_by_key.keys(),
            tbl_by_key.keys(),
            max_sections=max_synthesis_sections,
            max_tables=max_synthesis_tables,
            max_gaps=2,
        )

        # Fallback gracefully if selector returned invalid JSON or empty picks on non-empty pool.
        used_fallback = False
        if not decision.raw_ok or (not decision.keep_sections and not decision.keep_tables and (pool.sections or pool.tables)):
            used_fallback = True
            picked_secs = pool.sections[:max_synthesis_sections]
            picked_tbls = pool.tables[:max_synthesis_tables]
        else:
            picked_secs = [sec_by_key[k] for k in decision.keep_sections]
            picked_tbls = [tbl_by_key[k] for k in decision.keep_tables]

        for s in picked_secs:
            _promote_section_candidate(s, tc)
        for t in picked_tbls:
            _promote_table_candidate(t, tc)

        telemetry["selection"] = {
            "ok": decision.raw_ok,
            "used_fallback": used_fallback,
            "kept_sections": [f"{s.topic_id}#{s.section_id} ({s.heading[:40]})" for s in picked_secs],
            "kept_tables": [f"{t.graphic_id} ({t.title[:45]})" for t in picked_tbls],
            "gap_queries": [{"q": g.q, "scope": g.scope, "want_tables": g.want_tables} for g in decision.gap_queries],
        }
        return {"turn_context": tc.model_dump(), "decision_telemetry": telemetry}

    def route_after_select(state: AgentState) -> str:
        sel = (state.get("decision_telemetry") or {}).get("selection") or {}
        if sel.get("gap_queries"):
            return "node_gap_fill_retrieve"
        return "node_clinical_synthesis"

    def node_gap_fill_retrieve(state: AgentState) -> dict:
        tc = TurnContext(**state["turn_context"])
        telemetry = dict(state.get("decision_telemetry") or {})
        sel = telemetry.get("selection") or {}
        plan_dict = telemetry.get("plan") or {}
        gap_queries = [
            PlannedQuery(
                q=str(g.get("q") or ""),
                scope=str(g.get("scope") or "medical"),  # type: ignore[arg-type]
                want_tables=bool(g.get("want_tables", True)),
            )
            for g in (sel.get("gap_queries") or [])[:2]
            if str(g.get("q") or "").strip()
        ]
        if not gap_queries:
            return {"decision_telemetry": telemetry}
        pool = _run_fanout_queries(
            gap_queries,
            intent=str(plan_dict.get("intent") or "general"),
            need_calculator=bool(plan_dict.get("need_calculator", False)),
            max_secs=8,
            max_tbls=4,
        )
        added_secs: list[str] = []
        added_tbls: list[str] = []
        if pool is not None:
            _record_pool_search_meta(pool, tc)
            # Reserve slots by replacing duplicate-topic tail items when the selector explicitly asked for a gap.
            if len(tc.fetched_sections) >= max_synthesis_sections:
                seen_topics: dict[str, int] = {}
                for sec in tc.fetched_sections:
                    seen_topics[sec.topic_id] = seen_topics.get(sec.topic_id, 0) + 1
                removable_idxs = [
                    idx for idx in range(len(tc.fetched_sections) - 1, -1, -1)
                    if seen_topics.get(tc.fetched_sections[idx].topic_id, 0) > 1
                ]
                for idx in removable_idxs[: min(2, len(pool.sections))]:
                    dropped_tid = tc.fetched_sections[idx].topic_id
                    if seen_topics.get(dropped_tid, 0) > 1:
                        tc.fetched_sections.pop(idx)
                        seen_topics[dropped_tid] -= 1
            eff_rem_secs = max(0, max_synthesis_sections - len(tc.fetched_sections))
            eff_rem_tbls = max(0, max_synthesis_tables - len(tc.fetched_graphics))
            for s in pool.sections:
                if len(added_secs) >= eff_rem_secs:
                    break
                if _promote_section_candidate(s, tc):
                    added_secs.append(f"{s.topic_id}#{s.section_id} ({s.heading[:40]})")
            for t in pool.tables:
                if len(added_tbls) >= eff_rem_tbls:
                    break
                if _promote_table_candidate(t, tc):
                    added_tbls.append(f"{t.graphic_id} ({t.title[:45]})")
        telemetry["gap_fill"] = {
            "queries": [g.q for g in gap_queries],
            "added_sections": added_secs,
            "added_tables": added_tbls,
            "mode": pool.telemetry.get("mode") if pool is not None else "none",
            "total_ms": pool.telemetry.get("total_ms", 0.0) if pool is not None else 0.0,
        }
        return {"turn_context": tc.model_dump(), "decision_telemetry": telemetry}

    def node_local_prefetch(state: AgentState) -> dict:
        """Optional EmbeddingGemma 2 pre-Stage-1 hybrid search & auto-prefetch (OFF mode)."""
        user_question = str(state.get("user_question", "")).strip()
        if not local_prefetch_active or not user_question:
            return {}
        try:
            res = hybrid_retriever.prefetch(user_question)
        except Exception as exc:
            return {
                "decision_telemetry": {
                    **(state.get("decision_telemetry") or {}),
                    "local_prefetch": {"ok": False, "error": str(exc)},
                }
            }
        if res is None:
            return {}

        tc = TurnContext(**state["turn_context"])
        # Record search metadata (titles & M1 tables) without forcing a tool round.
        try:
            search_dict = json.loads(res.search_result_json)
        except Exception:
            search_dict = {}
        for item in (search_dict.get("results") or []):
            tid = str(item.get("id") or "").strip()
            title = str(item.get("title") or "").strip()
            if tid and title and not title.isdigit():
                tc.topic_titles[tid] = title
        for tbl in (search_dict.get("matchedTables") or []):
            gid = str(tbl.get("graphicId") or tbl.get("graphic_id") or "").strip()
            gtitle = str(tbl.get("title") or "").strip()
            pid = str(tbl.get("parentTopicId") or tbl.get("parent_topic_id") or "").strip()
            if gid:
                clean_gid = _clean_graphic_id(gid)
                if gtitle:
                    tc.graphic_titles.setdefault(gid, gtitle)
                    tc.graphic_titles.setdefault(clean_gid, gtitle)
                if pid:
                    tc.graphic_to_topic[gid] = pid
                    tc.graphic_to_topic[clean_gid] = pid

        # Seed every prefetched section/table tool result directly into TurnContext.
        for tool_name, args, raw, res_json, ok in res.deferred_calls:
            _record_tool_outcome(tool_name, dict(args), raw, res_json, bool(ok), tc)

        telemetry = dict(state.get("decision_telemetry") or {})
        telemetry["local_prefetch"] = {
            "ok": True,
            "manifest": res.manifest,
            **res.telemetry,
        }
        return {
            "turn_context": tc.model_dump(),
            "decision_telemetry": telemetry,
        }

    # ── Stage 1: Evidence Gathering Loop ───────────────────────────────

    def node_evidence_gathering(state: AgentState) -> dict:
        """Stage 1: Evidence Gathering using llm_with_tools."""
        messages = list(state["messages"])
        if rerank_active and messages and isinstance(messages[0], SystemMessage):
            sys_content = str(messages[0].content or "")
            if sys_content.startswith(RETRIEVAL_SYSTEM_PROMPT):
                updated_sys = RETRIEVAL_RERANK_SYSTEM_PROMPT + sys_content[len(RETRIEVAL_SYSTEM_PROMPT):]
                messages[0] = SystemMessage(content=updated_sys)
        lp = (state.get("decision_telemetry") or {}).get("local_prefetch") or {}
        manifest = str(lp.get("manifest") or "").strip()
        if manifest:
            for idx in range(len(messages) - 1, -1, -1):
                if isinstance(messages[idx], HumanMessage):
                    orig = str(messages[idx].content or "")
                    if "<local_prefetch_manifest>" not in orig:
                        messages[idx] = HumanMessage(content=f"{orig}\n\n{manifest}")
                    break
        config = {"callbacks": callbacks} if callbacks else {}
        response = llm_with_tools.invoke(messages, config=config)
        return {"messages": [response]}

    def route_after_evidence_gathering(state: AgentState) -> str:
        """Route from evidence gathering: tool_calls -> execute_tools, else validate evidence."""
        last_message = state["messages"][-1]
        if isinstance(last_message, AIMessage) and last_message.tool_calls:
            return "execute_tools"

        tc_dict = state.get("turn_context") or {}
        has_evidence = bool(tc_dict.get("fetched_sections")) or bool(tc_dict.get("graphic_ids")) or bool(tc_dict.get("fetched_graphics"))
        if not has_evidence and state.get("premature_retries", 0) < effective_premature_retries:
            return "intercept_premature"

        return "validate_evidence"

    def intercept_premature(state: AgentState) -> dict:
        """Intercept premature response before tools were executed on clinical inquiry."""
        current_retries = state.get("premature_retries", 0) + 1
        prompt = build_premature_interception_prompt()
        return {
            "messages": [HumanMessage(content=prompt)],
            "premature_retries": current_retries,
        }

    def _find_tool_by_key(target_key: str) -> Optional[tuple[str, Callable]]:
        for reg_name, reg_tool in tool_map.items():
            if _tool_key(reg_name) == target_key:
                return reg_name, reg_tool
        return None

    def _serialize_tool_raw(raw: Any) -> str:
        if hasattr(raw, "model_dump_json"):
            return raw.model_dump_json()
        if isinstance(raw, str):
            return raw
        try:
            return json.dumps(raw, ensure_ascii=False)
        except TypeError:
            return str(raw)

    def _update_recorded_tool_result(
        tc: TurnContext,
        call_idx: int,
        res_idx: int,
        updated_json: str,
    ) -> None:
        if call_idx >= 0:
            tc.tool_calls[call_idx].result = updated_json
        if res_idx >= 0:
            tc.tool_results[res_idx] = updated_json

    def _record_tool_outcome(
        name: str,
        args: dict[str, Any],
        raw: Any,
        result_content: str,
        success: bool,
        tc: TurnContext,
    ) -> tuple[Any, str, bool, bool]:
        raw_dict = _to_dict(raw)
        if success and raw is not None:
            has_error = bool(raw_dict.get("error"))
            is_empty_sections = (
                _tool_key(name) == "gettopicsectionstext"
                and not raw_dict.get("markdown")
                and bool(raw_dict.get("invalidSections") or raw_dict.get("invalid_sections"))
            )
            if has_error or is_empty_sections:
                success = False

        tc.tool_calls.append(
            ToolCallRecord(
                tool_name=name,
                arguments=args,
                result=result_content,
                success=success,
            )
        )
        tc.tool_results.append(result_content)

        # Track candidate topic titles and FTS matched section/table hints from searchTopics
        if _tool_key(name) == "searchtopics":
            for item in (raw_dict.get("results") or []):
                item_dict = _to_dict(item)
                tid = str(item_dict.get("id") or "").strip()
                title = str(item_dict.get("title") or "").strip()
                if tid and title and not title.isdigit():
                    tc.topic_titles[tid] = title
            for sec in (raw_dict.get("matchedSections") or raw_dict.get("matched_sections") or []):
                sec_d = _to_dict(sec)
                tid = str(sec_d.get("topicId") or sec_d.get("topic_id") or "").strip()
                ttitle = str(sec_d.get("topicTitle") or sec_d.get("topic_title") or "").strip()
                sid = str(sec_d.get("sectionId") or sec_d.get("section_id") or "").strip()
                heading = str(sec_d.get("heading") or "").strip()
                if tid:
                    if ttitle and not ttitle.isdigit() and tid not in tc.topic_titles:
                        tc.topic_titles[tid] = ttitle
                    if sid and heading:
                        tc.outline_sections.setdefault(tid, {}).setdefault(sid, heading)
            for tbl in (raw_dict.get("matchedTables") or raw_dict.get("matched_tables") or []):
                tbl_d = _to_dict(tbl)
                gid = str(tbl_d.get("graphicId") or tbl_d.get("graphic_id") or "").strip()
                gtitle = str(tbl_d.get("title") or "").strip()
                pid = str(tbl_d.get("parentTopicId") or tbl_d.get("parent_topic_id") or "").strip()
                ptitle = str(tbl_d.get("parentTopicTitle") or tbl_d.get("parent_topic_title") or "").strip()
                if gid:
                    clean_gid = _clean_graphic_id(gid)
                    if gtitle:
                        tc.graphic_titles.setdefault(gid, gtitle)
                        tc.graphic_titles.setdefault(clean_gid, gtitle)
                    if pid:
                        tc.graphic_to_topic[gid] = pid
                        tc.graphic_to_topic[clean_gid] = pid
                        if ptitle and not ptitle.isdigit() and pid not in tc.topic_titles:
                            tc.topic_titles[pid] = ptitle

        # Track topic overview bundling
        if _tool_key(name) == "gettopicoverview":
            topic_id = str(
                raw_dict.get("topicId") or raw_dict.get("topic_id") or args.get("topic_id", args.get("topicId", ""))
            ).strip()
            topic_title = str(raw_dict.get("title") or raw_dict.get("topic_title") or "").strip()
            if not topic_id:
                topic_id = str(args.get("topic_id", args.get("topicId", ""))).strip()
            if topic_id and topic_title and not topic_title.isdigit():
                tc.topic_titles[topic_id] = topic_title

            sections = raw_dict.get("sections") or raw_dict.get("outline") or []
            if topic_id and sections:
                tc.outline_sections[topic_id] = {
                    str(_to_dict(s).get("id") or ""): str(_to_dict(s).get("title") or "").lstrip("-–— ")
                    for s in sections
                    if _to_dict(s).get("id")
                }

            graphics = raw_dict.get("graphics") or []
            for g in graphics:
                g_dict = _to_dict(g)
                gid = str(g_dict.get("id") or "").strip()
                if gid:
                    tc.graphic_to_topic[gid] = topic_id
                    clean_gid = _clean_graphic_id(gid)
                    tc.graphic_to_topic[clean_gid] = topic_id
                    g_title = g_dict.get("title")
                    if g_title:
                        tc.graphic_titles[gid] = str(g_title)
                        tc.graphic_titles[clean_gid] = str(g_title)

            topic_type = str(raw_dict.get("topicType") or raw_dict.get("topic_type") or "")
            if topic_id and topic_type.lower() == "drug":
                tc.outline_sections.setdefault(topic_id, {})
            if topic_type == "calc" and success:
                full_md = str(raw_dict.get("markdown") or "")
                if not tc.has_fetched_section(topic_id, "FULL"):
                    tc.fetched_sections.append(
                        FetchedSection(
                            topic_id=topic_id,
                            topic_title=tc.topic_titles.get(topic_id, topic_title),
                            section_id="FULL",
                            section_title="Calculator Tool Content",
                            content_snippet=full_md.strip(),
                            relevance_score=3.0,
                        )
                    )

        # Batch section tracking
        if _tool_key(name) == "gettopicsectionstext":
            resp_tid = str(raw_dict.get("topicId") or raw_dict.get("topic_id") or "").strip()
            topic_id = resp_tid or str(args.get("topic_id", args.get("topicId", ""))).strip()
            topic_title = str(raw_dict.get("topicTitle") or raw_dict.get("topic_title") or "")
            raw_section_titles = raw_dict.get("sectionTitles") or raw_dict.get("section_titles") or {}
            section_titles = (
                {str(k): str(v).lstrip("-–— ") for k, v in raw_section_titles.items()}
                if isinstance(raw_section_titles, dict)
                else {}
            )
            if topic_id and topic_title and not topic_title.isdigit():
                tc.topic_titles[topic_id] = topic_title
            if topic_id and section_titles:
                tc.outline_sections.setdefault(topic_id, {}).update(section_titles)

            if topic_id and (topic_id not in tc.topic_titles or str(tc.topic_titles[topic_id]).isdigit()):
                db_title = _lookup_db_topic_title(topic_id)
                if db_title:
                    tc.topic_titles[topic_id] = db_title

            section_map = tc.outline_sections.get(topic_id, section_titles)
            section_ids = (
                args.get("section_ids") or args.get("sectionIds")
                or args.get("section_id") or args.get("sectionId") or []
            )
            if isinstance(section_ids, str):
                section_ids = [section_ids]
            raw_markdown = str(raw_dict.get("markdown") or "")
            if success:
                for sid in section_ids:
                    if tc.has_fetched_section(topic_id, sid):
                        continue
                    snippet = extract_section_text_from_markdown(raw_markdown, sid)
                    default_score = 3.0 if sid.upper() == "FULL" else 0.0
                    tc.fetched_sections.append(
                        FetchedSection(
                            topic_id=topic_id,
                            topic_title=tc.topic_titles.get(topic_id, ""),
                            section_id=sid,
                            section_title=section_map.get(sid, "").lstrip("-–— "),
                            content_snippet=snippet if snippet else result_content[:2000],
                            relevance_score=default_score,
                        )
                    )

        # Graphic tracking
        if _tool_key(name) == "getgraphiccontent" and success:
            graphic_id = str(args.get("graphic_id", args.get("graphicId", ""))).strip()
            if graphic_id:
                clean_gid = _clean_graphic_id(graphic_id)
                if clean_gid not in tc.graphic_ids:
                    tc.graphic_ids.append(clean_gid)
                title = raw_dict.get("title")
                if not title:
                    m = re.match(r"### Graphic Table:\s*(.+)", result_content)
                    if m:
                        title = m.group(1).strip()
                if title:
                    tc.graphic_titles[graphic_id] = str(title)
                    tc.graphic_titles[clean_gid] = str(title)
                parent_topic_id = tc.graphic_to_topic.get(graphic_id) or tc.graphic_to_topic.get(clean_gid, "")
                if not any(g.graphic_id == clean_gid for g in tc.fetched_graphics):
                    tc.fetched_graphics.append(
                        FetchedGraphic(
                            graphic_id=clean_gid,
                            title=str(title or ""),
                            markdown=result_content,
                            topic_id=parent_topic_id,
                            topic_title=tc.topic_titles.get(parent_topic_id, ""),
                            relevance_score=2.0,
                        )
                    )

        return raw, result_content, success, False

    def _run_and_record_tool(
        name: str,
        args: dict[str, Any],
        tc: TurnContext,
    ) -> tuple[Any, str, bool, bool]:
        """Execute a tool call (with deduplication) and record evidence into TurnContext."""
        args_key = json.dumps(args, sort_keys=True)
        cached = next(
            (tc2 for tc2 in tc.tool_calls
             if tc2.tool_name == name and json.dumps(tc2.arguments, sort_keys=True) == args_key),
            None,
        )
        if cached is not None:
            return None, cached.result, cached.success, True

        tool = tool_map.get(name)
        if tool is None:
            tool_entry = _find_tool_by_key(_tool_key(name))
            if tool_entry is not None:
                tool = tool_entry[1]
        if tool is None:
            result_content = json.dumps({"error": f"Unknown tool: {name}"})
            success = False
            raw = None
        else:
            success = True
            try:
                raw = None
                if rerank_active and _tool_key(name) == "searchtopics":
                    import clinref.data.tools as _tools_mod
                    if (
                        getattr(tool, "func", None) is getattr(_tools_mod.search_topics, "func", None)
                        and _tools_mod._db is not None
                    ):
                        q_val = _extract_search_query(args)
                        raw = _tools_mod.search_topics_pool(q_val, limit=_tools_mod.RERANK_SEARCH_POOL_SIZE)
                if raw is None:
                    raw = tool.invoke(args)
                result_content = _serialize_tool_raw(raw)
            except Exception as e:
                result_content = json.dumps({"error": str(e)})
                success = False
                raw = None

        return _record_tool_outcome(name, args, raw, result_content, success, tc)

    def _build_prefetched_preview(
        sections_md: str,
        tables_md: str,
        needs_drug_monograph: bool,
    ) -> Optional[str]:
        if needs_drug_monograph:
            combined = "\n\n".join(p for p in (sections_md.strip(), tables_md.strip()) if p)
            clipped = combined[:2500].strip()
            return clipped or None
        return build_prefetched_digest(sections_md, tables_md)

    def _try_allocate_prefetch(topic_id: str, telemetry: dict[str, Any]) -> bool:
        norm_id = _norm_topic_id(topic_id)
        prefetched_ids: list[str] = telemetry.setdefault("prefetched_topic_ids", [])
        if norm_id in prefetched_ids:
            return True
        if len(prefetched_ids) >= dec_cfg.max_prefetched_topics_per_turn:
            return False
        prefetched_ids.append(norm_id)
        return True

    def _release_prefetch(topic_id: str, telemetry: dict[str, Any]) -> None:
        norm_id = _norm_topic_id(topic_id)
        prefetched_ids: list[str] = telemetry.setdefault("prefetched_topic_ids", [])
        if norm_id in prefetched_ids:
            prefetched_ids.remove(norm_id)

    def _extract_sections_list(sections_raw: list[Any]) -> list[dict[str, Any]]:
        return [
            {
                "id": str(_to_dict(s).get("id") or "").strip(),
                "title": str(_to_dict(s).get("title") or "").strip(),
                "level": int(_to_dict(s).get("level") or 1),
                "parentId": _to_dict(s).get("parentId") or _to_dict(s).get("parent_id"),
            }
            for s in sections_raw
        ]

    def _extract_search_query(args: dict[str, Any]) -> str:
        return str(
            args.get("query") or args.get("search_query") or args.get("q")
            or args.get("keyword") or args.get("query_text")
            or args.get("queryText") or args.get("searchQuery") or ""
        ).strip()

    def _update_overview_tool_record(tc: TurnContext, topic_id: str, updated_json: str) -> None:
        norm_tid = _norm_topic_id(topic_id)
        for idx in range(len(tc.tool_calls) - 1, -1, -1):
            call_rec = tc.tool_calls[idx]
            if _tool_key(call_rec.tool_name) == "gettopicoverview":
                arg_tid = _norm_topic_id(
                    call_rec.arguments.get("topic_id")
                    or call_rec.arguments.get("topicId")
                    or call_rec.arguments.get("id")
                    or ""
                )
                if arg_tid == norm_tid:
                    res_idx = idx if idx < len(tc.tool_results) else -1
                    _update_recorded_tool_result(tc, idx, res_idx, updated_json)
                    break

    def _record_search_metadata(
        telemetry: dict[str, Any],
        query_str: str,
        items: list[Any],
        matched_secs: list[dict[str, Any]],
        matched_tbls: list[dict[str, Any]],
    ) -> None:
        if query_str:
            q_by_topic = telemetry.setdefault("search_query_by_topic", {})
            for item in items:
                tid = _norm_topic_id(_to_dict(item).get("id") or "")
                if tid and tid not in q_by_topic:
                    q_by_topic[tid] = query_str
        fts_sec_by_topic = telemetry.setdefault("fts_matched_sections_by_topic", {})
        for s in matched_secs:
            sd = _to_dict(s)
            tid = _norm_topic_id(sd.get("topicId") or sd.get("topic_id") or "")
            sid = str(sd.get("sectionId") or sd.get("section_id") or "").strip()
            if tid and sid:
                lst = fts_sec_by_topic.setdefault(tid, [])
                if not any(str(x.get("sectionId") or x.get("section_id") or "").strip() == sid for x in lst):
                    lst.append(sd)
        fts_tbl_by_topic = telemetry.setdefault("fts_matched_tables_by_topic", {})
        for tb in matched_tbls:
            td = _to_dict(tb)
            pid = _norm_topic_id(td.get("parentTopicId") or td.get("parent_topic_id") or "")
            gid = str(td.get("graphicId") or td.get("graphic_id") or "").strip()
            if pid and gid:
                lst = fts_tbl_by_topic.setdefault(pid, [])
                if not any(str(x.get("graphicId") or x.get("graphic_id") or "").strip() == gid for x in lst):
                    lst.append(td)

    def _rerank_and_prefetch_overview(
        topic_id: str,
        raw_dict: dict[str, Any],
        result_content: str,
        tc: TurnContext,
        user_question: str,
        telemetry: dict[str, Any],
        *,
        search_requires_table_data: bool,
        already_chained_ids: Optional[set[str]] = None,
        fallback_drug_needed: bool = False,
        fallback_title: str = "",
        fallback_type: str = "",
    ) -> dict[str, Any]:
        norm_tid = _norm_topic_id(topic_id)
        topic_title = str(raw_dict.get("title") or raw_dict.get("topic_title") or fallback_title).strip()
        topic_type = str(raw_dict.get("topicType") or raw_dict.get("topic_type") or fallback_type).strip()
        actual_type = topic_type.lower()
        is_calc = actual_type == "calc"
        is_drug = actual_type == "drug"

        inspected_ids: list[str] = telemetry.setdefault("inspected_topic_ids", [])
        if norm_tid and norm_tid not in inspected_ids:
            inspected_ids.append(norm_tid)
        if is_drug and norm_tid:
            drug_ids: list[str] = telemetry.setdefault("drug_topic_ids", [])
            if norm_tid not in drug_ids:
                drug_ids.append(norm_tid)

        sections_raw = raw_dict.get("sections") or raw_dict.get("outline") or []
        graphics_raw = raw_dict.get("graphics") or []
        related_raw = raw_dict.get("relatedTopics") or raw_dict.get("related_topics") or []

        sections = _extract_sections_list(sections_raw)
        graphics = [
            {
                "id": str(_to_dict(g).get("id") or "").strip(),
                "title": str(_to_dict(g).get("title") or "").strip(),
                "isTable": bool(_to_dict(g).get("isTable", True)),
            }
            for g in graphics_raw
        ]
        related = [
            {
                "id": str(_to_dict(r).get("id") or "").strip(),
                "title": str(_to_dict(r).get("title") or "").strip(),
            }
            for r in related_raw
        ]

        sr_id = (
            next((s["id"] for s in sections if is_summary_and_recommendations_title(s["title"])), None)
            if (not is_calc and not is_drug)
            else None
        )
        summary_content: Optional[str] = None
        prefetched_sr_raw: Any = None
        prefetched_sr_dict: Optional[dict[str, Any]] = None
        if sr_id and not tc.has_fetched_section(topic_id, sr_id):
            sec_tool_entry = _find_tool_by_key("gettopicsectionstext")
            if sec_tool_entry is not None:
                try:
                    sr_raw = sec_tool_entry[1].invoke({"topic_id": topic_id, "section_ids": [sr_id]})
                    sr_dict = _to_dict(sr_raw)
                    if not sr_dict.get("error"):
                        md = str(sr_dict.get("markdown") or "").strip()
                        if md:
                            summary_content = md
                            prefetched_sr_raw = sr_raw
                            prefetched_sr_dict = sr_dict
                except Exception:
                    summary_content = None

        topic_matched_sections = _resolve_topic_matched_sections(topic_id, user_question, telemetry)
        fts_tbl_by_topic = telemetry.get("fts_matched_tables_by_topic") or {}
        ov_rerank = rank_overview_items(
            decision_client,
            user_question,
            topic_id=topic_id,
            topic_title=topic_title,
            topic_type=actual_type,
            sections=sections,
            graphics=graphics,
            related_topics=related,
            patient_profile=tc.patient_profile,
            config=dec_cfg,
            search_requires_table_data=search_requires_table_data,
            summary_content=summary_content,
            matched_sections=topic_matched_sections,
            matched_tables=fts_tbl_by_topic.get(topic_id),
        )

        excluded_related = set(already_chained_ids or set()) | set(inspected_ids) | set(tc.outline_sections.keys())
        uninspected_related = next(
            (r for r in ov_rerank.related_topic_scores if r.id != topic_id and r.id not in excluded_related),
            None,
        )
        best_sec_score = ov_rerank.section_scores[0].score if ov_rerank.section_scores else 0.0
        related_needed = (
            uninspected_related is not None
            and uninspected_related.score >= 2.6
            and (uninspected_related.score > best_sec_score or uninspected_related.score >= 2.8)
        )
        if related_needed and search_requires_table_data and uninspected_related is not None:
            tbl_ids: list[str] = telemetry.setdefault("table_data_topic_ids", [])
            if uninspected_related.id not in tbl_ids:
                tbl_ids.append(uninspected_related.id)

        prefetched_sec_md = ""
        prefetched_tbl_md: list[str] = []
        allow_prefetch = ov_rerank.ok and dec_cfg.auto_prefetch and not is_calc and _try_allocate_prefetch(topic_id, telemetry)

        if allow_prefetch:
            if ov_rerank.recommended_section_ids:
                sec_tool_entry = _find_tool_by_key("gettopicsectionstext")
                if sec_tool_entry is not None:
                    sec_name, sec_tool = sec_tool_entry
                    rec_sec_ids = ov_rerank.recommended_section_ids
                    if sr_id and prefetched_sr_dict is not None and sr_id in rec_sec_ids:
                        remaining_ids = [sid for sid in rec_sec_ids if sid != sr_id]
                        if not remaining_ids:
                            sec_raw, _, sec_ok, _ = _record_tool_outcome(
                                sec_name,
                                {"topic_id": topic_id, "section_ids": rec_sec_ids},
                                prefetched_sr_raw,
                                _serialize_tool_raw(prefetched_sr_raw),
                                True,
                                tc,
                            )
                        else:
                            try:
                                other_raw = sec_tool.invoke({"topic_id": topic_id, "section_ids": remaining_ids})
                                other_dict = _to_dict(other_raw)
                                if other_dict.get("error"):
                                    sec_raw, _, sec_ok, _ = _record_tool_outcome(
                                        sec_name,
                                        {"topic_id": topic_id, "section_ids": rec_sec_ids},
                                        other_raw,
                                        _serialize_tool_raw(other_raw),
                                        False,
                                        tc,
                                    )
                                else:
                                    merged_titles = dict(other_dict.get("sectionTitles") or other_dict.get("section_titles") or {})
                                    merged_titles.update(prefetched_sr_dict.get("sectionTitles") or prefetched_sr_dict.get("section_titles") or {})
                                    merged_md = "\n\n".join(
                                        part for part in (
                                            str(other_dict.get("markdown") or "").strip(),
                                            str(prefetched_sr_dict.get("markdown") or "").strip(),
                                        ) if part
                                    )
                                    merged_dict = {
                                        "topicId": other_dict.get("topicId") or prefetched_sr_dict.get("topicId") or topic_id,
                                        "topicTitle": other_dict.get("topicTitle") or prefetched_sr_dict.get("topicTitle") or topic_title,
                                        "sectionTitles": merged_titles,
                                        "markdown": merged_md,
                                        "invalidSections": other_dict.get("invalidSections") or [],
                                        "omittedSections": other_dict.get("omittedSections") or [],
                                    }
                                    sec_raw, _, sec_ok, _ = _record_tool_outcome(
                                        sec_name,
                                        {"topic_id": topic_id, "section_ids": rec_sec_ids},
                                        merged_dict,
                                        json.dumps(merged_dict, ensure_ascii=False),
                                        True,
                                        tc,
                                    )
                            except Exception as e:
                                sec_raw, _, sec_ok, _ = _record_tool_outcome(
                                    sec_name,
                                    {"topic_id": topic_id, "section_ids": rec_sec_ids},
                                    None,
                                    json.dumps({"error": str(e)}),
                                    False,
                                    tc,
                                )
                    else:
                        sec_raw, _, sec_ok, _ = _run_and_record_tool(
                            sec_name,
                            {"topic_id": topic_id, "section_ids": rec_sec_ids},
                            tc,
                        )
                    if sec_ok and sec_raw is not None:
                        prefetched_sec_md = str(
                            getattr(sec_raw, "markdown", (sec_raw.get("markdown", "") if isinstance(sec_raw, dict) else ""))
                        )

            if ov_rerank.recommended_graphic_ids:
                gfx_tool_entry = _find_tool_by_key("getgraphiccontent")
                if gfx_tool_entry is not None:
                    gfx_name, _ = gfx_tool_entry
                    for gid in ov_rerank.recommended_graphic_ids:
                        gfx_raw, _, gfx_ok, _ = _run_and_record_tool(
                            gfx_name,
                            {"graphic_id": gid},
                            tc,
                        )
                        if gfx_ok and gfx_raw is not None:
                            t_md = str(getattr(gfx_raw, "markdown", (gfx_raw.get("markdown", "") if isinstance(gfx_raw, dict) else "")))
                            if t_md:
                                prefetched_tbl_md.append(t_md)

            if not (prefetched_sec_md or prefetched_tbl_md):
                _release_prefetch(topic_id, telemetry)

        did_prefetch = bool(prefetched_sec_md or prefetched_tbl_md or is_calc)
        tables_joined = "\n\n".join(prefetched_tbl_md)
        has_fetched_table = bool(tables_joined.strip())
        effective_drug_needed = (
            False
            if is_drug
            else (ov_rerank.needs_drug_monograph if ov_rerank.ok else fallback_drug_needed)
        )
        needs_additional_source = bool(ov_rerank.ok and ov_rerank.needs_additional_source)
        needs_table_data = bool(search_requires_table_data and not has_fetched_table and not is_drug)
        preview_excerpt = (
            _build_prefetched_preview(prefetched_sec_md, tables_joined, effective_drug_needed)
            if did_prefetch
            else None
        )

        updated_ov = inject_overview_rerank_into_json(
            result_content,
            ov_rerank,
            auto_prefetched=did_prefetch,
            prefetched_sections_chars=len(prefetched_sec_md),
            prefetched_tables_chars=len(tables_joined),
            prune_low_scoring_sections=True,
            prefetched_preview=preview_excerpt,
            needs_related_topic=related_needed,
        )
        _update_overview_tool_record(tc, topic_id, updated_ov)

        return {
            "topic_id": norm_tid,
            "is_drug": is_drug,
            "is_calc": is_calc,
            "did_prefetch": did_prefetch,
            "needs_drug": effective_drug_needed,
            "satisfied_drug": is_drug and did_prefetch,
            "needs_table": needs_table_data,
            "satisfied_table": has_fetched_table,
            "needs_additional_source": needs_additional_source,
            "needs_related": related_needed,
            "dominant_related": uninspected_related if related_needed else None,
            "sections_md": prefetched_sec_md,
            "tables_md": tables_joined,
            "updated_json": updated_ov,
            "rerank": ov_rerank,
        }

    def _norm_topic_id(raw_tid: Any) -> str:
        trimmed = str(raw_tid or "").strip()
        for prefix in ("Topic-", "topic-"):
            if trimmed.startswith(prefix):
                rest = trimmed[len(prefix):]
                if rest.isdigit():
                    return rest
        return trimmed

    def _resolve_topic_matched_sections(
        topic_id: str,
        user_question: str,
        telemetry: dict[str, Any],
    ) -> list[dict[str, Any]]:
        import clinref.data.tools as _tools_mod
        norm_tid = _norm_topic_id(topic_id)
        q_by_topic = telemetry.get("search_query_by_topic") or {}
        search_query = str(
            q_by_topic.get(norm_tid) or q_by_topic.get(topic_id) or ""
        ).strip()
        scoped: list[dict[str, Any]] = []
        db_ref = getattr(_tools_mod, "_db", None)
        if db_ref is not None and hasattr(db_ref, "search_topic_sections_fts"):
            try:
                scoped = list(
                    db_ref.search_topic_sections_fts(
                        norm_tid,
                        user_question,
                        search_query=search_query,
                    )
                    or []
                )
            except Exception:
                scoped = []
        global_map = telemetry.get("fts_matched_sections_by_topic") or {}
        global_for_topic = list(global_map.get(norm_tid) or global_map.get(topic_id) or [])
        if not scoped:
            return global_for_topic
        if not global_for_topic:
            return scoped
        merged: list[dict[str, Any]] = []
        seen: set[str] = set()
        for item in scoped + global_for_topic:
            sid = str(item.get("sectionId") or item.get("section_id") or "").strip()
            if sid and sid not in seen:
                seen.add(sid)
                merged.append(item)
        return merged

    def _enrich_tool_result(
        name: str,
        args: dict[str, Any],
        raw: Any,
        result_content: str,
        tc: TurnContext,
        user_question: str,
        telemetry: dict[str, Any],
    ) -> str:
        """Apply Decision reranking (when active) and shared OFF-mode outline/FTS enrichment."""
        if raw is None:
            return result_content

        t_key = _tool_key(name)
        raw_dict = _to_dict(raw)

        # Record search query & FTS hints in both RERANK and OFF modes
        if t_key == "searchtopics":
            query_str = _extract_search_query(args)
            _record_search_metadata(
                telemetry,
                query_str,
                list(raw_dict.get("results") or []),
                list(raw_dict.get("matchedSections") or raw_dict.get("matched_sections") or []),
                list(raw_dict.get("matchedTables") or raw_dict.get("matched_tables") or []),
            )
            if decision_client is None or not dec_cfg.enable_retrieval_rerank:
                return result_content

        if decision_client is None or not dec_cfg.enable_retrieval_rerank:
            if t_key == "gettopicoverview" and not raw_dict.get("error"):
                topic_id = _norm_topic_id(
                    raw_dict.get("topicId") or raw_dict.get("topic_id") or args.get("topic_id", args.get("topicId", ""))
                )
                t_type = str(raw_dict.get("topicType") or raw_dict.get("topic_type") or "medical").strip()
                sections_raw = raw_dict.get("sections") or raw_dict.get("outline") or []
                sections = _extract_sections_list(sections_raw)
                topic_matched = _resolve_topic_matched_sections(topic_id, user_question, telemetry)
                enriched = enrich_overview_for_off_mode(
                    result_content,
                    topic_id,
                    sections,
                    topic_type=t_type,
                    matched_sections=topic_matched,
                )
                _update_overview_tool_record(tc, topic_id, enriched)
                return enriched
            return result_content

        return _apply_decision_rerank(name, args, raw, result_content, tc, user_question, telemetry)

    def _apply_decision_rerank(
        name: str,
        args: dict[str, Any],
        raw: Any,
        result_content: str,
        tc: TurnContext,
        user_question: str,
        telemetry: dict[str, Any],
    ) -> str:
        """Use `gemini-decision-2` for 3-tier chaining, Option A related-topic gating, and prefetch."""
        if decision_client is None or not dec_cfg.enable_retrieval_rerank or raw is None:
            return result_content

        t_key = _tool_key(name)
        raw_dict = _to_dict(raw)

        if t_key == "searchtopics":
            import clinref.data.tools as _tools_mod
            search_call_idx = len(tc.tool_calls) - 1
            search_res_idx = len(tc.tool_results) - 1
            raw_results = list(raw_dict.get("results") or [])
            refine_with = list(raw_dict.get("refine_with") or [])
            match_type = str(raw_dict.get("matchType") or raw_dict.get("match_type") or "").strip()
            query_str = _extract_search_query(args)

            matched_secs = [
                _to_dict(s) for s in (raw_dict.get("matchedSections") or raw_dict.get("matched_sections") or [])
            ]
            matched_tbls = [
                _to_dict(t) for t in (raw_dict.get("matchedTables") or raw_dict.get("matched_tables") or [])
            ]

            # Expand candidate pool using curated refine_with suggestions for broad or anchor_fallback queries
            if refine_with and (match_type == "anchor_fallback" or len(query_str.split()) <= 3):
                seen_ids = {
                    str(_to_dict(item).get("id") or "").strip()
                    for item in raw_results
                    if str(_to_dict(item).get("id") or "").strip()
                }
                seen_sec_keys = {
                    (str(s.get("topicId") or s.get("topic_id") or "").strip(), str(s.get("sectionId") or s.get("section_id") or "").strip())
                    for s in matched_secs
                }
                seen_tbl_ids = {str(t.get("graphicId") or t.get("graphic_id") or "").strip() for t in matched_tbls}
                for sugg in refine_with[:5]:
                    if len(raw_results) >= 35:
                        break
                    try:
                        sugg_resp = _tools_mod.search_topics_pool(str(sugg), limit=6)
                        sugg_items = [_to_dict(x) for x in (getattr(sugg_resp, "results", None) or [])]
                        for item in sugg_items:
                            iid = str(item.get("id") or "").strip()
                            if iid and iid not in seen_ids:
                                seen_ids.add(iid)
                                raw_results.append(item)
                                if len(raw_results) >= 35:
                                    break
                        for s in (getattr(sugg_resp, "matchedSections", None) or []):
                            if len(matched_secs) >= 20:
                                break
                            sd = _to_dict(s)
                            sk = (str(sd.get("topicId") or sd.get("topic_id") or "").strip(), str(sd.get("sectionId") or sd.get("section_id") or "").strip())
                            if sk[0] and sk[1] and sk not in seen_sec_keys:
                                seen_sec_keys.add(sk)
                                matched_secs.append(sd)
                        for tb in (getattr(sugg_resp, "matchedTables", None) or []):
                            if len(matched_tbls) >= 10:
                                break
                            td = _to_dict(tb)
                            gid = str(td.get("graphicId") or td.get("graphic_id") or "").strip()
                            if gid and gid not in seen_tbl_ids:
                                seen_tbl_ids.add(gid)
                                matched_tbls.append(td)
                    except Exception:
                        continue

            # Ensure topics surfaced by FTS section/table hints enter the rerank candidate pool
            pool_ids = {
                str(_to_dict(item).get("id") or "").strip()
                for item in raw_results
                if str(_to_dict(item).get("id") or "").strip()
            }
            for sec in matched_secs:
                if len(raw_results) >= 35:
                    break
                tid = str(sec.get("topicId") or sec.get("topic_id") or "").strip()
                ttitle = str(sec.get("topicTitle") or sec.get("topic_title") or "").strip()
                if tid and ttitle and tid not in pool_ids:
                    pool_ids.add(tid)
                    raw_results.append({"id": tid, "title": ttitle, "type": _tools_mod.infer_topic_type(ttitle)})
            for tb in matched_tbls:
                if len(raw_results) >= 35:
                    break
                pid = str(tb.get("parentTopicId") or tb.get("parent_topic_id") or "").strip()
                ptitle = str(tb.get("parentTopicTitle") or tb.get("parent_topic_title") or "").strip()
                if pid and ptitle and pid not in pool_ids:
                    pool_ids.add(pid)
                    raw_results.append({"id": pid, "title": ptitle, "type": _tools_mod.infer_topic_type(ptitle)})

            _record_search_metadata(telemetry, query_str, raw_results, matched_secs, matched_tbls)
            cand_dicts = [
                {
                    "id": str(_to_dict(item).get("id") or "").strip(),
                    "title": str(_to_dict(item).get("title") or "").strip(),
                    "type": str(_to_dict(item).get("type") or "medical").strip(),
                }
                for item in raw_results
            ]
            if not cand_dicts:
                return result_content

            rerank = rank_search_candidates(
                decision_client,
                user_question,
                cand_dicts,
                query=query_str,
                patient_profile=tc.patient_profile,
                config=dec_cfg,
                matched_sections=matched_secs,
                matched_tables=matched_tbls,
            )
            if not rerank.ok and not rerank.ranked_topics:
                # Truncate back to post-rerank budget (8) on fail-open
                try:
                    data = json.loads(result_content)
                    if isinstance(data, dict) and isinstance(data.get("results"), list) and len(data["results"]) > _tools_mod.RERANK_SEARCH_RESULTS:
                        data["results"] = data["results"][:_tools_mod.RERANK_SEARCH_RESULTS]
                        trimmed = json.dumps(data, ensure_ascii=False)
                        _update_recorded_tool_result(tc, search_call_idx, search_res_idx, trimmed)
                        return trimmed
                except Exception:
                    pass
                return result_content

            if rerank.requires_table_data:
                tbl_ids: list[str] = telemetry.setdefault("table_data_topic_ids", [])
                for c in cand_dicts:
                    norm_cid = _norm_topic_id(c["id"])
                    if norm_cid and norm_cid not in tbl_ids:
                        tbl_ids.append(norm_cid)

            # Reorder results by rerank score descending and slice back to top 8
            try:
                data = json.loads(result_content)
                if isinstance(data, dict) and isinstance(data.get("results"), list):
                    pool_items = list(data["results"])
                    seen_pool_ids = {str(_to_dict(r).get("id") or "").strip() for r in pool_items}
                    for item in raw_results:
                        iid = str(_to_dict(item).get("id") or "").strip()
                        if iid and iid not in seen_pool_ids:
                            seen_pool_ids.add(iid)
                            pool_items.append(item)
                    by_id = {str(_to_dict(r).get("id") or "").strip(): r for r in pool_items}
                    ordered = [by_id[r.id] for r in rerank.ranked_topics if r.id in by_id]
                    ordered_ids = {str(_to_dict(r).get("id") or "").strip() for r in ordered}
                    remainder = [r for r in pool_items if str(_to_dict(r).get("id") or "").strip() not in ordered_ids]
                    data["results"] = (ordered + remainder)[: _tools_mod.RERANK_SEARCH_RESULTS]
                    result_content = json.dumps(data, ensure_ascii=False)
            except Exception:
                pass

            top1 = rerank.top_topics[0] if rerank.top_topics else None
            top2 = rerank.top_topics[1] if len(rerank.top_topics) > 1 else None
            top3 = rerank.top_topics[2] if len(rerank.top_topics) > 2 else None

            score1 = top1.score if top1 else 0.0
            score2 = top2.score if top2 else 0.0
            score3 = top3.score if top3 else 0.0

            # Tier 1: Clear single winner
            is_tier1_single_winner = top1 is not None and score1 >= 2.5 and (
                top2 is None or score2 < 2.2 or (score1 - score2) >= 0.5
            )

            # Tier 2: 2 complementary co-winners
            is_tier2_co_winners = not is_tier1_single_winner and top1 is not None and top2 is not None and (
                score1 >= 2.5 and score2 >= 2.3 and (top3 is None or score3 < 2.2 or (score2 - score3) >= 0.3)
            )

            candidates_to_chain = (
                [top1] if is_tier1_single_winner
                else ([top1, top2] if is_tier2_co_winners else [])
            )

            if candidates_to_chain and dec_cfg.auto_prefetch:
                chained_ids = [c.id for c in candidates_to_chain]
                chained_set = set(chained_ids)
                any_drug_satisfied = False
                any_needs_drug = False
                any_needs_related = False
                any_needs_additional = False
                any_table_fetched = bool(tc.fetched_graphics)
                dominant_related_id = None
                dominant_related_summary = None
                all_prefetched = True
                prefetched_ids: list[str] = []
                sec_previews: list[str] = []
                tbl_previews: list[str] = []

                for cand in candidates_to_chain:
                    cand_id = cand.id
                    cand_type = getattr(cand, "kind", "medical")

                    ov_tool_entry = _find_tool_by_key("gettopicoverview")
                    if ov_tool_entry is None:
                        all_prefetched = False
                        continue
                    ov_name, _ = ov_tool_entry
                    ov_raw, ov_json, ov_ok, _ = _run_and_record_tool(ov_name, {"topic_id": cand_id}, tc)
                    if not ov_ok or ov_raw is None:
                        all_prefetched = False
                        continue

                    proc = _rerank_and_prefetch_overview(
                        cand_id,
                        _to_dict(ov_raw),
                        ov_json,
                        tc,
                        user_question,
                        telemetry,
                        search_requires_table_data=rerank.requires_table_data,
                        already_chained_ids=chained_set,
                        fallback_drug_needed=rerank.requires_drug_monograph,
                        fallback_title=cand.title,
                        fallback_type=cand_type,
                    )
                    if proc["did_prefetch"]:
                        prefetched_ids.append(cand_id)
                    else:
                        all_prefetched = False
                    if proc["satisfied_drug"]:
                        any_drug_satisfied = True
                    if proc["needs_drug"]:
                        any_needs_drug = True
                    if proc["satisfied_table"]:
                        any_table_fetched = True
                    if proc["needs_additional_source"]:
                        any_needs_additional = True
                    if proc["needs_related"]:
                        any_needs_related = True
                        if dominant_related_summary is None and proc["dominant_related"] is not None:
                            dom = proc["dominant_related"]
                            dominant_related_id = dom.id
                            dominant_related_summary = f"{dom.id} ({dom.title})"
                    if proc["sections_md"].strip():
                        sec_previews.append(proc["sections_md"].strip())
                    if proc["tables_md"].strip():
                        tbl_previews.append(proc["tables_md"].strip())

                effective_drug_needed = False if any_drug_satisfied else any_needs_drug
                effective_table_needed = bool(rerank.requires_table_data and not any_table_fetched and not any_drug_satisfied)
                combined_preview = (
                    _build_prefetched_preview("\n\n".join(sec_previews), "\n\n".join(tbl_previews), effective_drug_needed)
                    if prefetched_ids
                    else None
                )

                updated_search = inject_search_rerank_into_json(
                    result_content,
                    rerank,
                    auto_chained_topic_id=chained_ids[0] if chained_ids else None,
                    auto_chained_topic_ids=chained_ids,
                    auto_prefetched_topic_ids=prefetched_ids,
                    auto_prefetched=all_prefetched,
                    needs_drug_monograph=effective_drug_needed,
                    needs_related_topic=any_needs_related,
                    needs_additional_source=any_needs_additional,
                    needs_table_data=effective_table_needed,
                    promising_related_summary=dominant_related_summary,
                    prefetched_preview=combined_preview,
                )

                telemetry.setdefault("search_reranks", []).append({
                    "topTopics": [r.model_dump() for r in rerank.top_topics],
                    "autoChainedTopicIds": chained_ids,
                    "autoPrefetchedTopicIds": prefetched_ids,
                    "autoPrefetched": all_prefetched,
                    "requiresDrugMonograph": effective_drug_needed,
                    "satisfiedDrugMonograph": any_drug_satisfied,
                    "needsTableData": effective_table_needed,
                    "satisfiedTableData": any_table_fetched,
                    "needsAdditionalSource": any_needs_additional,
                    "needsRelatedTopic": any_needs_related,
                    "dominantRelatedTopicId": dominant_related_id,
                })
                _update_recorded_tool_result(tc, search_call_idx, search_res_idx, updated_search)
                return updated_search

            else:
                needs_tbl = bool(rerank.requires_table_data and not tc.fetched_graphics)
                updated_search = inject_search_rerank_into_json(
                    result_content,
                    rerank,
                    auto_prefetched=False,
                    needs_drug_monograph=rerank.requires_drug_monograph,
                    needs_table_data=needs_tbl,
                )
                telemetry.setdefault("search_reranks", []).append({
                    "topTopics": [r.model_dump() for r in rerank.top_topics],
                    "autoPrefetched": False,
                    "requiresDrugMonograph": rerank.requires_drug_monograph,
                    "requiresTableData": rerank.requires_table_data,
                    "needsTableData": needs_tbl,
                })
                _update_recorded_tool_result(tc, search_call_idx, search_res_idx, updated_search)
                return updated_search

        elif t_key == "gettopicoverview":
            topic_id = _norm_topic_id(
                raw_dict.get("topicId") or raw_dict.get("topic_id") or args.get("topic_id", args.get("topicId", ""))
            )
            proc = _rerank_and_prefetch_overview(
                topic_id,
                raw_dict,
                result_content,
                tc,
                user_question,
                telemetry,
                search_requires_table_data=topic_id in (telemetry.get("table_data_topic_ids") or []),
            )
            ov_rerank = proc["rerank"]
            dom = proc["dominant_related"]
            telemetry.setdefault("overview_reranks", []).append({
                "topicId": topic_id,
                "autoPrefetched": proc["did_prefetch"],
                "recommendedSectionIds": ov_rerank.recommended_section_ids,
                "recommendedGraphicIds": ov_rerank.recommended_graphic_ids,
                "needsDrugMonograph": proc["needs_drug"],
                "satisfiedDrugMonograph": proc["satisfied_drug"],
                "needsTableData": proc["needs_table"],
                "satisfiedTableData": proc["satisfied_table"],
                "needsAdditionalSource": proc["needs_additional_source"],
                "needsRelatedTopic": proc["needs_related"],
                "dominantRelatedTopicId": dom.id if dom is not None else None,
            })
            return proc["updated_json"]

        elif t_key == "gettopicsectionstext":
            tid = _norm_topic_id(
                raw_dict.get("topicId") or raw_dict.get("topic_id") or args.get("topic_id", args.get("topicId", ""))
            )
            if tid in (telemetry.get("drug_topic_ids") or []) and str(raw_dict.get("markdown") or "").strip():
                telemetry["satisfied_drug_in_round"] = True

        return result_content

    def execute_tools(state: AgentState) -> dict:
        """Execute requested tool calls with deduplication, strongly-typed serialization, and 3-tier chaining."""
        last_message = state["messages"][-1]
        tc = TurnContext(**state["turn_context"])
        new_messages: list[BaseMessage] = []
        telemetry = dict(state.get("decision_telemetry") or {})
        telemetry.pop("satisfied_drug_in_round", None)
        round_search_start = len(telemetry.get("search_reranks") or [])
        round_overview_start = len(telemetry.get("overview_reranks") or [])
        user_question = state.get("user_question", "")

        if not isinstance(last_message, AIMessage) or not last_message.tool_calls:
            return {}

        for tool_call in last_message.tool_calls:
            name = tool_call["name"]
            args = dict(tool_call["args"] or {})
            tool_call_id = tool_call.get("id", "")

            if _tool_key(name) == "gettopicsectionstext":
                tid = _norm_topic_id(args.get("topic_id") or args.get("topicId") or "")
                raw_sids = args.get("section_ids") or args.get("sectionIds") or args.get("section_id") or args.get("sectionId") or []
                if isinstance(raw_sids, str):
                    raw_sids = [raw_sids]
                raw_sids = [str(s).strip() for s in raw_sids if str(s).strip()]
                has_full = any(s.upper() in {"FULL", "ALL"} for s in raw_sids)
                is_drug = tid in (telemetry.get("drug_topic_ids") or []) or "drug information" in (tc.topic_titles.get(tid, "").lower())
                sr_id = next(
                    (sid for sid, stitle in (tc.outline_sections.get(tid) or {}).items() if is_summary_and_recommendations_title(stitle)),
                    None,
                )
                if (
                    raw_sids
                    and not has_full
                    and not is_drug
                    and sr_id
                    and sr_id not in raw_sids
                    and not tc.has_fetched_section(tid, sr_id)
                    and len(raw_sids) < 20
                ):
                    key = "sectionIds" if "sectionIds" in args else "section_ids"
                    args.pop("section_id", None)
                    args.pop("sectionId", None)
                    args[key] = raw_sids + [sr_id]

            raw, result_content, success, from_cache = _run_and_record_tool(name, args, tc)
            if not from_cache and success:
                result_content = _enrich_tool_result(
                    name, args, raw, result_content, tc, user_question, telemetry
                )

            new_messages.append(
                ToolMessage(content=result_content, tool_call_id=tool_call_id)
            )

        # Update turn-level pending obligations across rounds
        round_searches = (telemetry.get("search_reranks") or [])[round_search_start:]
        round_overviews = (telemetry.get("overview_reranks") or [])[round_overview_start:]
        round_items = round_searches + round_overviews

        satisfied_drug = bool(telemetry.get("satisfied_drug_in_round")) or any(
            it.get("satisfiedDrugMonograph") for it in round_items
        )
        if satisfied_drug:
            telemetry["pending_drug_monograph"] = False
        elif any(it.get("requiresDrugMonograph") or it.get("needsDrugMonograph") for it in round_items):
            telemetry["pending_drug_monograph"] = True

        if any(it.get("satisfiedTableData") or it.get("satisfiedDrugMonograph") for it in round_items):
            telemetry["pending_table_data"] = False
        elif any(it.get("needsTableData") for it in round_items):
            telemetry["pending_table_data"] = True

        inspected_set = {_norm_topic_id(t) for t in (telemetry.get("inspected_topic_ids") or [])}
        fetched_topic_ids = inspected_set | {_norm_topic_id(s.topic_id) for s in tc.fetched_sections if s.topic_id}
        prev_topic_count = int(telemetry.get("prev_fetched_topic_count", 0))
        added_new_source = len(fetched_topic_ids) > prev_topic_count or any(it.get("satisfiedTableData") for it in round_items)
        round_needs_additional = any(it.get("needsAdditionalSource") for it in round_items)
        prev_pending_additional = bool(telemetry.get("pending_additional_source"))
        telemetry["pending_additional_source"] = (
            True if round_needs_additional else (False if (added_new_source and prev_pending_additional) else prev_pending_additional)
        )
        telemetry["prev_fetched_topic_count"] = len(fetched_topic_ids)
        pending_related = [
            rid for rid in (telemetry.get("pending_related_topic_ids") or [])
            if _norm_topic_id(rid) not in inspected_set
        ]
        for it in round_items:
            dom_id = it.get("dominantRelatedTopicId")
            if it.get("needsRelatedTopic") and dom_id and _norm_topic_id(dom_id) not in inspected_set and dom_id not in pending_related:
                pending_related.append(dom_id)
        telemetry["pending_related_topic_ids"] = pending_related
        telemetry["last_round_all_prefetched"] = bool(round_items) and all(bool(it.get("autoPrefetched")) for it in round_items)

        out: dict[str, Any] = {
            "messages": new_messages,
            "turn_context": tc.model_dump(),
            "user_question": user_question,
            "tool_rounds": state.get("tool_rounds", 0) + 1,
        }
        if telemetry:
            out["decision_telemetry"] = telemetry
        return out

    def route_after_execute_tools(state: AgentState) -> str:
        """Route after tool execution: check round budget, short-circuit, or loop."""
        tc = TurnContext(**state["turn_context"])
        can_short_circuit = decision_client is not None and dec_cfg.auto_prefetch

        telemetry = state.get("decision_telemetry") or {}
        all_prefetched = bool(telemetry.get("last_round_all_prefetched"))
        pending_mono = bool(telemetry.get("pending_drug_monograph"))
        pending_related = bool(telemetry.get("pending_related_topic_ids"))
        pending_table = bool(telemetry.get("pending_table_data"))
        pending_additional = bool(telemetry.get("pending_additional_source"))

        if (
            can_short_circuit
            and all_prefetched
            and not pending_mono
            and not pending_related
            and not pending_table
            and not pending_additional
            and tc.has_evidence
        ):
            return "node_clinical_synthesis"

        if state.get("tool_rounds", 0) >= effective_max_tool_rounds:
            return "validate_evidence"

        return "node_evidence_gathering"

    def _evidence_summary_or_placeholder(tc: TurnContext) -> str:
        """Format discovered inventory summary when evidence is absent."""
        parts = []
        if tc.outline_sections:
            parts.append("Discovered Section Outlines (call getTopicSectionsText with these IDs):")
            for tid, s_map in tc.outline_sections.items():
                title = tc.topic_titles.get(tid, tid)
                items_str = ", ".join(f"{sid} ({stitle})" for sid, stitle in list(s_map.items())[:12])
                parts.append(f"- Topic [{tid}] '{title}': {items_str}")
        elif tc.topic_titles:
            parts.append("Discovered Candidate Topics (call getTopicOverview with a topicId):")
            for tid, title in list(tc.topic_titles.items())[:8]:
                parts.append(f"- [{tid}] {title}")
        if tc.graphic_titles:
            parts.append("Discovered Tables (call getGraphicContent with a graphicId):")
            for gid, title in list(tc.graphic_titles.items())[:6]:
                parts.append(f"- [{gid}] {title}")
        if parts:
            return "\n".join(parts)
        return NOTHING_RETRIEVED_PLACEHOLDER

    def validate_evidence(state: AgentState) -> dict:
        """Stage 1 evidence check: 1-pass pause retry if zero evidence, else proceed."""
        tc = TurnContext(**state["turn_context"])

        if tc.has_evidence:
            return {
                "validation_result": {"passed": True},
                "turn_context": tc.model_dump(),
            }

        # Zero evidence check with 1-pass retry budget
        if state.get("gate1_retries", 0) < 1:
            evidence_summary = _evidence_summary_or_placeholder(tc)
            correction_msg = HumanMessage(
                content=build_evidence_gate_pause_prompt(evidence_summary)
            )
            return {
                "messages": [correction_msg],
                "gate1_retries": state.get("gate1_retries", 0) + 1,
                "turn_context": tc.model_dump(),
                "validation_result": {"passed": False},
            }

        # Retry budget exhausted: proceed to synthesis which cleanly emits CANONICAL_ABSTENTION
        return {
            "validation_result": {"passed": True},
            "turn_context": tc.model_dump(),
        }

    def route_after_validate_evidence(state: AgentState) -> str:
        """Route from validate_evidence: loop back for 1-pass retry, or proceed to synthesis."""
        val = state.get("validation_result") or {}
        if not val.get("passed"):
            return "node_evidence_gathering"
        return "node_clinical_synthesis"

    # ── Stage 2: Closed-Book Clinical Synthesis ────────────────────────

    def node_clinical_synthesis(state: AgentState) -> dict:
        """Stage 2: Closed-Book Clinical Synthesis with zero tools bound in model schema."""
        tc = TurnContext(**state["turn_context"])
        user_question = str(state.get("user_question", "")).strip()

        # If zero evidence exists after retrieval rounds and retry, cleanly abstain
        if not tc.has_evidence:
            abstention = CANONICAL_ABSTENTION
            synth_msg = AIMessage(content=abstention)
            tc.answer = abstention
            _auto_populate_refs(tc, abstention)
            return {
                "messages": [synth_msg],
                "turn_context": tc.model_dump(),
                "validation_result": {
                    "passed": True,
                    "topic_refs": [r.model_dump() for r in tc.structured_topic_refs],
                    "graphic_refs": [r.model_dump() for r in tc.structured_graphic_refs],
                },
            }

        telemetry = dict(state.get("decision_telemetry") or {})
        synth_tc = tc
        if planned_mode:
            plan_intent = str((telemetry.get("plan") or {}).get("intent") or "general").lower()
            eff_max_chars = 72_000 if (plan_intent == "ddx" and max_evidence_chars == 56_000) else max_evidence_chars
            capped_secs, capped_tbls, budget_stats = pack_evidence_budget(
                tc.fetched_sections,
                tc.fetched_graphics,
                max_total_chars=eff_max_chars,
                max_sections=max_synthesis_sections,
                max_tables=max_synthesis_tables,
            )
            synth_tc = tc.model_copy(
                update={
                    "fetched_sections": capped_secs,
                    "fetched_graphics": capped_tbls,
                }
            )
            telemetry["budget"] = {
                "sections_in": budget_stats.sections_in,
                "sections_out": budget_stats.sections_out,
                "sections_trimmed": budget_stats.sections_trimmed,
                "tables_in": budget_stats.tables_in,
                "tables_out": budget_stats.tables_out,
                "tables_trimmed": budget_stats.tables_trimmed,
                "total_chars": budget_stats.total_chars,
                "dropped_stubs": budget_stats.dropped_stubs,
            }

        synthesis_prompt = format_synthesis_prompt(user_question, synth_tc)
        synthesis_messages = [
            SystemMessage(content=SYNTHESIS_SYSTEM_PROMPT),
            HumanMessage(content=synthesis_prompt),
        ]

        config = {"callbacks": callbacks} if callbacks else {}
        response = invoke_llm_resilient(
            llm_tool_free,
            synthesis_messages,
            config=config,
            pacer=rate_pacer,
            max_retries=2,
            backoff_s=4.0,
            label="synthesis",
        )
        raw_content = response.content if isinstance(response, AIMessage) else (response if isinstance(response, str) else "")
        clean_content = strip_reasoning(content_to_text(raw_content))

        if not clean_content.strip():
            clean_content = CANONICAL_ABSTENTION

        if planned_mode:
            tc.fetched_sections = synth_tc.fetched_sections
            tc.fetched_graphics = synth_tc.fetched_graphics
            tc.graphic_ids = [_clean_graphic_id(g.graphic_id) for g in synth_tc.fetched_graphics]
        tc.answer = clean_content
        _auto_populate_refs(tc, clean_content)
        synth_msg = AIMessage(content=clean_content)

        return {
            "messages": [synth_msg],
            "turn_context": tc.model_dump(),
            "decision_telemetry": telemetry,
            "validation_result": {
                "passed": True,
                "topic_refs": [r.model_dump() for r in tc.structured_topic_refs],
                "graphic_refs": [r.model_dump() for r in tc.structured_graphic_refs],
            },
        }

    # ── Build the Graph Topology ───────────────────────────────────────

    workflow = StateGraph(AgentState)

    workflow.add_node("small_talk_reply", node_small_talk_reply)
    workflow.add_node("node_plan_retrieval", node_plan_retrieval)
    workflow.add_node("node_fanout_retrieve", node_fanout_retrieve)
    workflow.add_node("node_select_evidence", node_select_evidence)
    workflow.add_node("node_gap_fill_retrieve", node_gap_fill_retrieve)
    workflow.add_node("node_local_prefetch", node_local_prefetch)
    workflow.add_node("node_evidence_gathering", node_evidence_gathering)
    workflow.add_node("execute_tools", execute_tools)
    workflow.add_node("intercept_premature", intercept_premature)
    workflow.add_node("validate_evidence", validate_evidence)
    workflow.add_node("node_clinical_synthesis", node_clinical_synthesis)

    # Stage 0 entry point
    workflow.set_conditional_entry_point(route_after_question, {
        "small_talk_reply": "small_talk_reply",
        "node_plan_retrieval": "node_plan_retrieval",
        "node_local_prefetch": "node_local_prefetch",
        "node_evidence_gathering": "node_evidence_gathering",
    })
    workflow.add_edge("small_talk_reply", END)

    # Planned retrieval pipeline
    workflow.add_edge("node_plan_retrieval", "node_fanout_retrieve")
    workflow.add_conditional_edges("node_fanout_retrieve", route_after_fanout, {
        "node_select_evidence": "node_select_evidence",
        "node_clinical_synthesis": "node_clinical_synthesis",
    })
    workflow.add_conditional_edges("node_select_evidence", route_after_select, {
        "node_gap_fill_retrieve": "node_gap_fill_retrieve",
        "node_clinical_synthesis": "node_clinical_synthesis",
    })
    workflow.add_edge("node_gap_fill_retrieve", "node_clinical_synthesis")

    workflow.add_edge("node_local_prefetch", "node_evidence_gathering")

    # Stage 1 evidence gathering loop
    workflow.add_conditional_edges("node_evidence_gathering", route_after_evidence_gathering, {
        "execute_tools": "execute_tools",
        "intercept_premature": "intercept_premature",
        "validate_evidence": "validate_evidence",
    })
    workflow.add_edge("intercept_premature", "node_evidence_gathering")
    workflow.add_conditional_edges("execute_tools", route_after_execute_tools, {
        "node_evidence_gathering": "node_evidence_gathering",
        "validate_evidence": "validate_evidence",
        "node_clinical_synthesis": "node_clinical_synthesis",
    })
    workflow.add_conditional_edges("validate_evidence", route_after_validate_evidence, {
        "node_evidence_gathering": "node_evidence_gathering",
        "node_clinical_synthesis": "node_clinical_synthesis",
    })

    # Stage 2 synthesis terminates directly without post-hoc regex gating
    workflow.add_edge("node_clinical_synthesis", END)

    return workflow.compile()


def _clean_section_title(title: str) -> str:
    return str(title or "").lstrip("-—– \t").strip()


def _auto_populate_refs(tc: TurnContext, result: str = "") -> None:
    """Auto-populate topicRefs and graphicRefs from fetched sections and graphics.

    Mirrors Kotlin TurnContextAccumulator.buildTurnContext().
    """
    valid_sections = [
        s for s in tc.fetched_sections
        if _clean_section_title(s.section_title) or _clean_section_title(tc.outline_sections.get(s.topic_id, {}).get(s.section_id, ""))
    ]
    candidate_sections = valid_sections if valid_sections else tc.fetched_sections

    seen_pairs: set[tuple[str, str]] = set()
    auto_topic_refs: list[TopicRef] = []

    for sec in candidate_sections:
        pair = (sec.topic_id, sec.section_id)
        if pair in seen_pairs:
            continue
        seen_pairs.add(pair)
        clean_sec_id = "" if sec.section_id.upper() == "FULL" else sec.section_id
        resolved_sec_title = _clean_section_title(sec.section_title) or _clean_section_title(
            tc.outline_sections.get(sec.topic_id, {}).get(sec.section_id, "")
        )
        label = resolved_sec_title or sec.topic_title or sec.topic_id
        auto_topic_refs.append(
            TopicRef(
                topic_id=sec.topic_id,
                section_id=clean_sec_id,
                label=label,
                topic_title=sec.topic_title,
                is_graphic=False,
            )
        )

    # Ensure parent topics for graphic tables are attributed in topic refs
    final_topic_refs = list(auto_topic_refs)
    existing_topic_ids = {r.topic_id for r in final_topic_refs}

    for gid in tc.graphic_ids:
        clean_gid = _clean_graphic_id(gid)
        parent_topic_id = tc.graphic_to_topic.get(gid) or tc.graphic_to_topic.get(clean_gid)
        if parent_topic_id and parent_topic_id not in existing_topic_ids:
            resolved_title = tc.topic_titles.get(parent_topic_id, parent_topic_id)
            existing_topic_ids.add(parent_topic_id)
            final_topic_refs.append(
                TopicRef(
                    topic_id=parent_topic_id,
                    section_id="",
                    label=resolved_title,
                    topic_title=resolved_title,
                    is_graphic=False,
                )
            )

    auto_graphic_refs: list[GraphicRef] = []
    seen_gids: set[str] = set()
    for gid in tc.graphic_ids:
        clean_gid = _clean_graphic_id(gid)
        if clean_gid in seen_gids:
            continue
        seen_gids.add(clean_gid)
        title = tc.graphic_titles.get(clean_gid) or tc.graphic_titles.get(gid) or f"Table {clean_gid}"
        parent_topic_id = tc.graphic_to_topic.get(gid) or tc.graphic_to_topic.get(clean_gid)
        auto_graphic_refs.append(
            GraphicRef(
                graphic_id=clean_gid,
                label=title,
                topic_id=parent_topic_id,
            )
        )

    tc.structured_topic_refs = final_topic_refs
    tc.structured_graphic_refs = auto_graphic_refs


def create_initial_state(
    user_message: str,
    system_prompt: str,
    patient_profile: Optional[Union[PatientProfile, dict]] = None,
) -> dict:
    """Create initial agent state for a new turn."""
    if isinstance(patient_profile, dict):
        patient_profile = PatientProfile(**patient_profile) if patient_profile else None
    return {
        "messages": [
            SystemMessage(content=system_prompt),
            HumanMessage(content=user_message),
        ],
        "system_prompt": system_prompt,
        "turn_context": TurnContext(patient_profile=patient_profile).model_dump(),
        "user_question": user_message,
        "gate1_retries": 0,
        "gate2_revisions": 0,
        "gate2_escalations": 0,
        "validation_result": None,
        "tool_rounds": 0,
        "premature_retries": 0,
        "decision_telemetry": {},
    }
