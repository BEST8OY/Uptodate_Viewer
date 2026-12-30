"""ClinRef planned clinical retrieval orchestrator — mirrors Kotlin ClinicalOrchestrator.kt.

Single deterministic pipeline (zero user-query wordlists):
  Stage 0: Small-talk regex router (zero LLM calls)
  Stage 1: Plan -> Subtype-Aware Parallel Hybrid/Lexical Fan-Out -> Fast-Path (single-entity
           exact hit) OR Opaque-Key Listwise Selector (S1..Sn / T1..Tm) + optional 1-pass Gap-Fill
  Stage 2: Budget-capped (256 KB flat water-filling) closed-book clinical synthesis with
           transient-error retry, RPM pacing, and strictly synced citation refs
"""

from __future__ import annotations

import json
import re
import uuid
from typing import Annotated, Any, Optional, TypedDict, Union
from typing_extensions import NotRequired

from langchain_core.messages import AIMessage, BaseMessage, HumanMessage, SystemMessage
from langgraph.graph import END, StateGraph
from langgraph.graph.message import add_messages

from clinref.agent.planner import (
    DEFAULT_CANDIDATE_TABLES,
    DEFAULT_MAX_EVIDENCE_CHARS,
    DEFAULT_MAX_SYNTHESIS_SECTIONS,
    DEFAULT_MAX_SYNTHESIS_TABLES,
    PLANNER_SYSTEM_PROMPT,
    SELECTOR_SYSTEM_PROMPT,
    PlannedQuery,
    RetrievalPlan,
    candidate_sections_for_plan,
    default_scope_for_intent,
    format_planner_user_prompt,
    format_recent_history,
    format_selector_user_prompt,
    invoke_llm_resilient,
    pack_evidence_budget,
    parse_retrieval_plan,
    parse_selection_decision,
    synthesis_caps_for_plan,
)
from clinref.agent.prompts import (
    CANONICAL_ABSTENTION,
    SYNTHESIS_SYSTEM_PROMPT,
    format_synthesis_prompt,
)
from clinref.core.models import (
    FetchedGraphic,
    FetchedSection,
    GraphicRef,
    PatientProfile,
    ToolCallRecord,
    TopicRef,
    TurnContext,
)
from clinref.core.reasoning import content_to_text, strip_reasoning
from clinref.core.router import CANNED_SMALL_TALK_REPLY, small_talk

GRAPHIC_PREFIX_RE = re.compile(r"(?i)^(?:graphic[-_]?(?:table[-_]?)?|table[-_]?)")


def _clean_graphic_id(gid: Any) -> str:
    return GRAPHIC_PREFIX_RE.sub("", str(gid or "")).strip()


def _to_dict(obj: Any) -> dict[str, Any]:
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
    turn_context: dict
    user_question: str
    validation_result: Optional[dict]
    telemetry: NotRequired[dict]


def create_clinical_agent(
    llm: Any = None,
    tools: Optional[list[Any]] = None,
    system_prompt: str = "",
    callbacks: Optional[list] = None,
    llm_tool_free: Any = None,
    hybrid_retriever: Any = None,
    llm_planner: Any = None,
    rate_pacer: Any = None,
    max_evidence_chars: int = DEFAULT_MAX_EVIDENCE_CHARS,
    max_synthesis_sections: Optional[int] = None,
    max_synthesis_tables: Optional[int] = None,
):
    """Create the planned clinical retrieval & closed-book synthesis LangGraph."""
    if llm_tool_free is None:
        if llm is None:
            raise ValueError("Either llm or llm_tool_free must be provided")
        llm_tool_free = llm

    planner_llm = llm_planner if llm_planner is not None else llm_tool_free
    ephemeral_pools: dict[str, Any] = {}

    def node_small_talk_reply(state: AgentState) -> dict:
        return {"messages": [AIMessage(content=CANNED_SMALL_TALK_REPLY)]}

    def route_after_question(state: AgentState) -> str:
        if small_talk(str(state.get("user_question", ""))):
            return "small_talk_reply"
        return "node_plan_retrieval"

    def _patient_block_from_tc(tc: TurnContext) -> str:
        return tc.patient_profile.to_system_block() if tc.patient_profile else ""

    def _run_fanout_queries(
        queries: list[PlannedQuery],
        intent: str,
        need_calculator: bool,
        max_secs: int,
        max_tbls: int,
        max_per_topic_override: Optional[int] = None,
        allow_deferred_backfill: bool = True,
        strict_table_cap: bool = False,
    ):
        import clinref.data.tools as tools_mod
        from clinref.embeddings.hybrid import fanout_lexical_only

        active_db = tools_mod._db
        if active_db is None:
            return None
        max_per_topic = max_per_topic_override if max_per_topic_override is not None else (2 if len(queries) > 1 else 3)
        if hybrid_retriever is not None and bool(getattr(hybrid_retriever, "is_ready", False)):
            return hybrid_retriever.search_hybrid_batch(
                queries,
                db=active_db,
                intent=intent,
                need_calculator=need_calculator,
                max_candidate_sections=max_secs,
                max_candidate_tables=max_tbls,
                max_sections_per_topic=max_per_topic,
                allow_deferred_backfill=allow_deferred_backfill,
                strict_table_cap=strict_table_cap,
                tools_mod=tools_mod,
            )
        return fanout_lexical_only(
            queries,
            db=active_db,
            intent=intent,
            need_calculator=need_calculator,
            max_candidate_sections=max_secs,
            max_candidate_tables=max_tbls,
            max_sections_per_topic=max_per_topic,
            allow_deferred_backfill=allow_deferred_backfill,
            strict_table_cap=strict_table_cap,
            tools_mod=tools_mod,
        )

    def _record_pool_search_meta(pool: Any, tc: TurnContext) -> None:
        if pool is None:
            return
        for q_text, raw_dict, res_json in pool.search_records:
            tc.tool_calls.append(
                ToolCallRecord(tool_name="searchTopics", arguments={"query": q_text}, result=res_json, success=True)
            )
            tc.tool_results.append(res_json)
            for item in (raw_dict.get("results") or []):
                item_d = _to_dict(item)
                tid = str(item_d.get("id") or "").strip()
                title = str(item_d.get("title") or "").strip()
                if tid and title and not title.isdigit():
                    tc.topic_titles[tid] = title
            for tbl in (raw_dict.get("matchedTables") or raw_dict.get("matched_tables") or []):
                tbl_d = _to_dict(tbl)
                gid = _clean_graphic_id(tbl_d.get("graphicId") or tbl_d.get("graphic_id") or "")
                gtitle = str(tbl_d.get("title") or "").strip()
                pid = str(tbl_d.get("parentTopicId") or tbl_d.get("parent_topic_id") or "").strip()
                if gid:
                    if gtitle:
                        tc.graphic_titles.setdefault(gid, gtitle)
                    if pid:
                        tc.graphic_to_topic[gid] = pid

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
            planner_llm, messages, config=config, pacer=rate_pacer, max_retries=2, backoff_s=4.0, label="planner"
        )
        raw_content = response.content if isinstance(response, AIMessage) else response
        plan = parse_retrieval_plan(raw_content, fallback_query=user_question, max_queries=5)
        telemetry = dict(state.get("telemetry") or {})
        eff_max_secs, eff_max_tbls, eff_max_gaps = synthesis_caps_for_plan(
            plan.intent, len(plan.queries), max_synthesis_sections, max_synthesis_tables
        )
        telemetry["plan"] = {
            "ok": plan.raw_ok,
            "intent": plan.intent,
            "facets": list(plan.facets),
            "queries": [{"q": q.q, "scope": q.scope, "want_tables": q.want_tables} for q in plan.queries],
            "need_calculator": plan.need_calculator,
            "resolved_question": plan.resolved_question,
            "caps": {"max_sections": eff_max_secs, "max_tables": eff_max_tbls, "max_gaps": eff_max_gaps},
        }
        return {"telemetry": telemetry}

    def node_fanout_retrieve(state: AgentState) -> dict:
        tc = TurnContext(**state["turn_context"])
        telemetry = dict(state.get("telemetry") or {})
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
        plan_intent = str(plan_dict.get("intent") or "general")
        pool = _run_fanout_queries(
            queries,
            intent=plan_intent,
            need_calculator=bool(plan_dict.get("need_calculator", False)),
            max_secs=candidate_sections_for_plan(plan_intent, len(queries)),
            max_tbls=DEFAULT_CANDIDATE_TABLES,
        )
        _record_pool_search_meta(pool, tc)
        pool_key = uuid.uuid4().hex
        if pool is not None:
            ephemeral_pools[pool_key] = pool
        telemetry["fanout"] = pool.telemetry if pool is not None else {"mode": "none", "candidate_sections": 0, "candidate_tables": 0}
        telemetry["_pool_key"] = pool_key

        fast_path = False
        if pool is not None and len(queries) == 1 and str(plan_dict.get("intent") or "") != "ddx" and pool.sections:
            pq = (pool.telemetry.get("per_query") or [{}])[0] if pool.telemetry.get("per_query") else {}
            is_exact = str(pq.get("match_type") or "").lower() in {"exact", "normalized"}
            max_sim = float(pq.get("max_topic_sim") or 0.0)
            if (max_sim >= 0.86) if pool.telemetry.get("mode") == "hybrid" else is_exact:
                fast_path = True
                fast_max_secs = max_synthesis_sections if max_synthesis_sections is not None else DEFAULT_MAX_SYNTHESIS_SECTIONS
                fast_max_tbls = max_synthesis_tables if max_synthesis_tables is not None else DEFAULT_MAX_SYNTHESIS_TABLES
                for sec in pool.sections[: min(12, fast_max_secs)]:
                    _promote_section_candidate(sec, tc)
                for tbl in pool.tables[: min(4, fast_max_tbls)]:
                    _promote_table_candidate(tbl, tc)
                ephemeral_pools.pop(pool_key, None)
                telemetry.pop("_pool_key", None)
        telemetry["fast_path_skipped_selector"] = fast_path
        return {"turn_context": tc.model_dump(), "telemetry": telemetry}

    def route_after_fanout(state: AgentState) -> str:
        telemetry = state.get("telemetry") or {}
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
        telemetry = dict(state.get("telemetry") or {})
        pool_key = telemetry.pop("_pool_key", None)
        pool = ephemeral_pools.pop(pool_key, None) if pool_key else None
        if pool is None:
            return {"turn_context": tc.model_dump(), "telemetry": telemetry}

        plan_dict = telemetry.get("plan") or {}
        plan_intent = str(plan_dict.get("intent") or "general")
        caps = plan_dict.get("caps") or {}
        eff_max_secs = int(caps.get("max_sections") or DEFAULT_MAX_SYNTHESIS_SECTIONS)
        eff_max_tbls = int(caps.get("max_tables") or DEFAULT_MAX_SYNTHESIS_TABLES)
        eff_max_gaps = int(caps.get("max_gaps") or 2)
        plan = RetrievalPlan(intent=plan_intent, facets=tuple(plan_dict.get("facets") or ()))
        def _sec_tag(sec: Any) -> str:
            if sec.query_origin == "relatedCalculator":
                return " [linked_calc]"
            if str(sec.topic_subtype).startswith("calc_") or sec.section_id == "FULL":
                return " [calc]"
            return ""

        sec_entries = [
            (s.key, f"{s.topic_title} ({s.topic_subtype}) > {s.heading}{_sec_tag(s)} | {s.excerpt}")
            for s in pool.sections
        ]
        tbl_entries = [
            (t.key, f"{t.title}{' [linked_in_text]' if t.from_m1 else ''} | {t.excerpt}")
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
                    max_sections=eff_max_secs,
                    max_tables=eff_max_tbls,
                    max_gaps=eff_max_gaps,
                )
            ),
        ]
        response = invoke_llm_resilient(
            planner_llm, messages, config=config, pacer=rate_pacer, max_retries=2, backoff_s=4.0, label="selector"
        )
        raw_content = response.content if isinstance(response, AIMessage) else response
        sec_by_key = {s.key: s for s in pool.sections}
        tbl_by_key = {t.key: t for t in pool.tables}
        decision = parse_selection_decision(
            raw_content,
            sec_by_key.keys(),
            tbl_by_key.keys(),
            max_sections=eff_max_secs,
            max_tables=eff_max_tbls,
            max_gaps=eff_max_gaps,
            default_gap_scope=default_scope_for_intent(plan_intent),
        )
        planned_q_keys = {
            (str(q.get("q") or "").strip().lower(), str(q.get("scope") or "both").strip().lower())
            for q in (plan_dict.get("queries") or [])
        }
        fanout_tel = telemetry.get("fanout") or {}
        max_topic_sim_across_plan = max(
            (float(pq.get("max_topic_sim") or 0.0) for pq in (fanout_tel.get("per_query") or [])),
            default=0.0,
        )
        suppress_gap_on_low_sim_empty_keep = (
            fanout_tel.get("mode") == "hybrid"
            and decision.raw_ok
            and not decision.keep_sections
            and not decision.keep_tables
            and max_topic_sim_across_plan < 0.76
        )
        deduped_gap_queries = (
            []
            if suppress_gap_on_low_sim_empty_keep
            else [
                g for g in decision.gap_queries
                if (g.q.strip().lower(), str(g.scope).strip().lower()) not in planned_q_keys
            ]
        )
        used_fallback = False
        if not decision.raw_ok or (
            not suppress_gap_on_low_sim_empty_keep
            and not decision.keep_sections
            and not decision.keep_tables
            and decision.gap_queries
            and not deduped_gap_queries
        ):
            used_fallback = True
            picked_secs = pool.sections[:eff_max_secs]
            picked_tbls = pool.tables[:eff_max_tbls]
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
            "gap_queries": [{"q": g.q, "scope": g.scope, "want_tables": g.want_tables} for g in deduped_gap_queries],
        }
        return {"turn_context": tc.model_dump(), "telemetry": telemetry}

    def route_after_select(state: AgentState) -> str:
        sel = (state.get("telemetry") or {}).get("selection") or {}
        if sel.get("gap_queries"):
            return "node_gap_fill_retrieve"
        return "node_clinical_synthesis"

    def node_gap_fill_retrieve(state: AgentState) -> dict:
        tc = TurnContext(**state["turn_context"])
        telemetry = dict(state.get("telemetry") or {})
        sel = telemetry.get("selection") or {}
        plan_dict = telemetry.get("plan") or {}
        plan_intent = str(plan_dict.get("intent") or "general")
        default_gap_scope = default_scope_for_intent(plan_intent)
        gap_queries = [
            PlannedQuery(
                q=str(g.get("q") or ""),
                scope=str(g.get("scope") or default_gap_scope),  # type: ignore[arg-type]
                want_tables=bool(g.get("want_tables", True)),
            )
            for g in (sel.get("gap_queries") or [])
            if str(g.get("q") or "").strip()
        ]
        if not gap_queries:
            return {"telemetry": telemetry}
        pool = _run_fanout_queries(
            gap_queries,
            intent=plan_intent,
            need_calculator=False,
            max_secs=len(gap_queries) * 2,
            max_tbls=len(gap_queries),
            max_per_topic_override=1,
            allow_deferred_backfill=False,
            strict_table_cap=True,
        )
        added_secs: list[str] = []
        added_tbls: list[str] = []
        if pool is not None:
            _record_pool_search_meta(pool, tc)
            existing_topics = {sec.topic_id for sec in tc.fetched_sections}
            same_topic_added: set[str] = set()
            for s in pool.sections:
                if s.topic_id not in existing_topics and _promote_section_candidate(s, tc):
                    added_secs.append(f"{s.topic_id}#{s.section_id} ({s.heading[:40]})")
            for s in pool.sections:
                if s.topic_id in existing_topics and s.topic_id not in same_topic_added and _promote_section_candidate(s, tc):
                    same_topic_added.add(s.topic_id)
                    added_secs.append(f"{s.topic_id}#{s.section_id} ({s.heading[:40]})")
            for t in pool.tables:
                if _promote_table_candidate(t, tc):
                    added_tbls.append(f"{t.graphic_id} ({t.title[:45]})")
        telemetry["gap_fill"] = {
            "queries": [g.q for g in gap_queries],
            "added_sections": added_secs,
            "added_tables": added_tbls,
            "mode": pool.telemetry.get("mode") if pool is not None else "none",
            "total_ms": pool.telemetry.get("total_ms", 0.0) if pool is not None else 0.0,
        }
        return {"turn_context": tc.model_dump(), "telemetry": telemetry}

    def node_clinical_synthesis(state: AgentState) -> dict:
        tc = TurnContext(**state["turn_context"])
        user_question = str(state.get("user_question", "")).strip()
        if not tc.has_evidence:
            abstention = CANONICAL_ABSTENTION
            tc.answer = abstention
            _auto_populate_refs(tc)
            return {
                "messages": [AIMessage(content=abstention)],
                "turn_context": tc.model_dump(),
                "validation_result": {
                    "passed": True,
                    "topic_refs": [r.model_dump() for r in tc.structured_topic_refs],
                    "graphic_refs": [r.model_dump() for r in tc.structured_graphic_refs],
                },
            }

        telemetry = dict(state.get("telemetry") or {})
        plan_dict = telemetry.get("plan") or {}
        caps = plan_dict.get("caps") or {}
        eff_max_secs = int(caps.get("max_sections") or DEFAULT_MAX_SYNTHESIS_SECTIONS)
        eff_max_tbls = int(caps.get("max_tables") or DEFAULT_MAX_SYNTHESIS_TABLES)
        capped_secs, capped_tbls, budget_stats = pack_evidence_budget(
            tc.fetched_sections,
            tc.fetched_graphics,
            max_total_chars=max_evidence_chars,
            max_sections=max(eff_max_secs, len(tc.fetched_sections)),
            max_tables=max(eff_max_tbls, len(tc.fetched_graphics)),
        )
        synth_tc = tc.model_copy(
            update={"fetched_sections": capped_secs, "fetched_graphics": capped_tbls}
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

        history_block = format_recent_history(state.get("messages") or [], current_question=user_question, max_turns=4)
        resolved_q = str(plan_dict.get("resolved_question") or "").strip()
        followup_context = (
            resolved_q
            if history_block and resolved_q and resolved_q.lower() != user_question.lower()
            else ""
        )
        synthesis_messages = [
            SystemMessage(content=SYNTHESIS_SYSTEM_PROMPT),
            HumanMessage(content=format_synthesis_prompt(user_question, synth_tc, followup_context=followup_context)),
        ]
        config = {"callbacks": callbacks} if callbacks else {}
        response = invoke_llm_resilient(
            llm_tool_free, synthesis_messages, config=config, pacer=rate_pacer, max_retries=2, backoff_s=4.0, label="synthesis"
        )
        raw_content = response.content if isinstance(response, AIMessage) else (response if isinstance(response, str) else "")
        clean_content = strip_reasoning(content_to_text(raw_content)) or CANONICAL_ABSTENTION

        # Citations strictly reflect the budgeted evidence actually fed to Stage 2.
        tc.fetched_sections = synth_tc.fetched_sections
        tc.fetched_graphics = synth_tc.fetched_graphics
        tc.graphic_ids = [_clean_graphic_id(g.graphic_id) for g in synth_tc.fetched_graphics]
        tc.answer = clean_content
        _auto_populate_refs(tc)
        return {
            "messages": [AIMessage(content=clean_content)],
            "turn_context": tc.model_dump(),
            "telemetry": telemetry,
            "validation_result": {
                "passed": True,
                "topic_refs": [r.model_dump() for r in tc.structured_topic_refs],
                "graphic_refs": [r.model_dump() for r in tc.structured_graphic_refs],
            },
        }

    workflow = StateGraph(AgentState)
    workflow.add_node("small_talk_reply", node_small_talk_reply)
    workflow.add_node("node_plan_retrieval", node_plan_retrieval)
    workflow.add_node("node_fanout_retrieve", node_fanout_retrieve)
    workflow.add_node("node_select_evidence", node_select_evidence)
    workflow.add_node("node_gap_fill_retrieve", node_gap_fill_retrieve)
    workflow.add_node("node_clinical_synthesis", node_clinical_synthesis)

    workflow.set_conditional_entry_point(route_after_question, {
        "small_talk_reply": "small_talk_reply",
        "node_plan_retrieval": "node_plan_retrieval",
    })
    workflow.add_edge("small_talk_reply", END)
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
    workflow.add_edge("node_clinical_synthesis", END)
    return workflow.compile()


def _clean_section_title(title: str) -> str:
    return str(title or "").lstrip("-—– \t").strip()


def _auto_populate_refs(tc: TurnContext) -> None:
    """Deterministically build topicRefs and graphicRefs from budgeted Stage 2 evidence."""
    valid_sections = [
        s for s in tc.fetched_sections
        if _clean_section_title(s.section_title)
        or _clean_section_title(tc.outline_sections.get(s.topic_id, {}).get(s.section_id, ""))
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
            TopicRef(topic_id=sec.topic_id, section_id=clean_sec_id, label=label, topic_title=sec.topic_title, is_graphic=False)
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
        if parent_topic_id and not tc.topic_titles.get(parent_topic_id):
            try:
                import clinref.data.tools as tools_mod
                if tools_mod._db is not None:
                    db_title = tools_mod._db.get_topic_title(parent_topic_id)
                    if isinstance(db_title, str) and db_title.strip():
                        tc.topic_titles[parent_topic_id] = db_title.strip()
            except Exception:
                pass
        auto_graphic_refs.append(GraphicRef(graphic_id=clean_gid, label=title, topic_id=parent_topic_id))

    tc.structured_topic_refs = auto_topic_refs
    tc.structured_graphic_refs = auto_graphic_refs


def create_initial_state(
    user_message: str,
    system_prompt: str = "",
    patient_profile: Optional[Union[PatientProfile, dict]] = None,
) -> dict:
    if isinstance(patient_profile, dict):
        patient_profile = PatientProfile(**patient_profile) if patient_profile else None
    return {
        "messages": (
            [SystemMessage(content=system_prompt), HumanMessage(content=user_message)]
            if system_prompt
            else [HumanMessage(content=user_message)]
        ),
        "system_prompt": system_prompt,
        "turn_context": TurnContext(patient_profile=patient_profile).model_dump(),
        "user_question": user_message,
        "validation_result": None,
        "telemetry": {},
    }
