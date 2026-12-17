"""ClinRef Phase 1 retrieval reranking via `gemini-decision-2`.

Uses calibrated scoring over titles and outline headings to accelerate Phase 1
tool discovery:
  1. Search result reranking (`rank_search_candidates`) inside `searchTopics`
  2. Topic outline / table / related-topic reranking (`rank_overview_items`)
     inside `getTopicOverview` (plus optional inline auto-prefetch)

Mirrors Kotlin DecisionGates.kt exactly.
"""

from __future__ import annotations

import json
import re
from typing import Any, Optional, Union

from pydantic import BaseModel, Field

from decision_client import (
    DecisionClient,
    make_text_blocks,
    noul_question,
    sanitize_question_key,
    score_question,
)
from evidence_models import PatientProfile

# Ordered 4-level relevance rubric for search topics, outline sections, and tables (mirrors Kotlin DecisionGates.RELEVANCE_RUBRIC).
_RELEVANCE_RUBRIC = [
    "Irrelevant.",
    "Tangential: background only or wrong patient population.",
    "Supporting: secondary detail or indirect context.",
    "Essential: directly answers the inquiry (rule, dose, workup, monitoring, or criteria) for this patient.",
]

# Dedicated 4-level rubric for related topics (mirrors Kotlin DecisionGates.RELATED_TOPIC_RUBRIC).
_RELATED_TOPIC_RUBRIC = [
    "Irrelevant.",
    "Redundant: already covered by the open topic, or background only.",
    "Supplemental: useful extra context beyond the open topic.",
    "Essential missing source: specifically answers the question or patient population better than the open topic.",
]

_BOILERPLATE_SECTION_TITLES = {
    "references",
    "literature review",
    "contributor disclosures",
    "author and editor disclosures",
    "author",
    "authors",
    "contributors",
    "section editor",
    "section editors",
    "deputy editor",
    "deputy editors",
    "acknowledgment",
    "acknowledgments",
    "society guideline links",
    "society guidelines links",
    "information for patients",
    "information for patients and families",
    "patient information",
    "topic outline",
}


def is_boilerplate_section(title: str, level: int = 1) -> bool:
    clean = (title or "").strip().lower()
    if clean == "disclosures" and level == 1:
        return True
    return clean in _BOILERPLATE_SECTION_TITLES


def build_section_breadcrumbs(sections: list[dict[str, Any]]) -> dict[str, str]:
    """Build full ancestor breadcrumb paths (`Level 1 > Level 2 > ...`) for every section ID."""
    by_id = {str(s.get("id")): s for s in sections if s.get("id")}
    out: dict[str, str] = {}
    for sec in sections:
        sid = str(sec.get("id") or "").strip()
        if not sid:
            continue
        parts: list[str] = []
        visited: set[str] = set()
        cur: Optional[dict[str, Any]] = sec
        while cur is not None:
            cid = str(cur.get("id") or "").strip()
            if not cid or cid in visited:
                break
            visited.add(cid)
            t = str(cur.get("title") or "").strip()
            if t:
                parts.append(t)
            pid = cur.get("parentId")
            cur = by_id.get(str(pid)) if pid else None
        out[sid] = " > ".join(reversed(parts)) if parts else str(sec.get("title") or "").strip()
    return out


def compute_descendants_map(sections: list[dict[str, Any]]) -> dict[str, list[dict[str, Any]]]:
    """Compute nested descendants (`level > sec.level` up to next `level <= sec.level`) per section ID."""
    out: dict[str, list[dict[str, Any]]] = {}
    for i, sec in enumerate(sections):
        sid = str(sec.get("id") or "").strip()
        if not sid:
            continue
        lv = int(sec.get("level", 1))
        desc: list[dict[str, Any]] = []
        for nxt in sections[i + 1 :]:
            if int(nxt.get("level", 1)) <= lv:
                break
            if nxt.get("id"):
                desc.append(nxt)
        out[sid] = desc
    return out


def compute_descendant_counts(sections: list[dict[str, Any]]) -> dict[str, int]:
    return {sid: len(desc) for sid, desc in compute_descendants_map(sections).items()}


def _norm_topic_id(raw_tid: Any) -> str:
    trimmed = str(raw_tid or "").strip()
    for prefix in ("Topic-", "topic-"):
        if trimmed.startswith(prefix):
            rest = trimmed[len(prefix):]
            if rest.isdigit():
                return rest
    return trimmed


def build_section_fts_maps(
    topic_id: str,
    sections: list[dict[str, Any]],
    matched_sections: Optional[list[dict[str, Any]]],
) -> tuple[dict[str, str], dict[str, tuple[str, str]], list[str]]:
    """Map FTS5 section hits onto exact section IDs and ancestor headings."""
    norm_topic_id = _norm_topic_id(topic_id)
    by_id = {str(s.get("id")): s for s in sections if s.get("id")}
    direct: dict[str, str] = {}
    descendant_notes: dict[str, tuple[str, str]] = {}
    digest_lines: list[str] = []

    for sec in matched_sections or []:
        tid = _norm_topic_id(sec.get("topicId") or sec.get("topic_id") or "")
        sid = str(sec.get("sectionId") or sec.get("section_id") or "").strip()
        if tid != norm_topic_id or not sid or sid in direct:
            continue
        matched_item = by_id.get(sid)
        if matched_item is not None and is_boilerplate_section(
            str(matched_item.get("title", "")), int(matched_item.get("level", 1))
        ):
            continue
        snip = _clip_snippet_hint(sec.get("snippet", ""), max_chars=110)
        direct[sid] = snip
        if len(digest_lines) < 5:
            heading = str(sec.get("heading") or "").strip()
            snip_note = f': "{snip}"' if snip else ""
            digest_lines.append(f"- section [{sid}] {heading}{snip_note}")

        leaf_title = (
            str(matched_item.get("title") or "").strip()
            if matched_item is not None
            else str(sec.get("heading") or "").rsplit(">", 1)[-1].strip()
        )
        pid = matched_item.get("parentId") if matched_item is not None else None
        visited: set[str] = set()
        while pid:
            pid_str = str(pid)
            if pid_str in visited:
                break
            visited.add(pid_str)
            parent = by_id.get(pid_str)
            if parent is None:
                break
            descendant_notes.setdefault(pid_str, (leaf_title, snip))
            pid = parent.get("parentId")

    return direct, descendant_notes, digest_lines


def _format_section_fts_hint(
    sid: str,
    direct: dict[str, str],
    descendant_notes: dict[str, tuple[str, str]],
) -> str:
    if sid in direct:
        snip = direct[sid]
        return f' [FTS match: "{snip}"]' if snip else " [FTS match]"
    note = descendant_notes.get(sid)
    if not note:
        return ""
    child_title, snip = note
    if snip:
        return f""" [FTS match in '{child_title}': "{snip}"]"""
    return f" [FTS match in '{child_title}']"


def is_summary_and_recommendations_title(title: str) -> bool:
    normalized = _COLLAPSE_WS_RE.sub(" ", (title or "").strip().lower().replace("&", "and"))
    return normalized in {"summary and recommendations", "summary and recommendation"}


def filter_subsumed_sections(
    candidate_section_ids: list[str],
    all_sections: list[dict[str, Any]],
    precomputed_descendants: Optional[dict[str, list[dict[str, Any]]]] = None,
) -> list[str]:
    """Eliminates redundant parent/child section pairs from candidate section IDs."""
    if len(candidate_section_ids) <= 1:
        return candidate_section_ids
    level_desc = precomputed_descendants if precomputed_descendants is not None else compute_descendants_map(all_sections)
    parent_map: dict[str, Optional[str]] = {
        str(s.get("id")): s.get("parentId") for s in all_sections if s.get("id")
    }
    descendants_ids: dict[str, set[str]] = {}
    for pid, items in level_desc.items():
        if items:
            descendants_ids[pid] = {str(d.get("id")) for d in items if d.get("id")}
    for s in all_sections:
        sid = str(s.get("id") or "")
        if not sid:
            continue
        p = s.get("parentId")
        visited: set[str] = set()
        while p:
            p_str = str(p)
            if p_str in visited:
                break
            visited.add(p_str)
            descendants_ids.setdefault(p_str, set()).add(sid)
            p = parent_map.get(p_str)
    ancestors_ids: dict[str, set[str]] = {}
    for pid, children in descendants_ids.items():
        for cid in children:
            ancestors_ids.setdefault(cid, set()).add(pid)

    result: list[str] = []
    result_set: set[str] = set()

    for sid in candidate_section_ids:
        anc = ancestors_ids.get(sid)
        if anc and any(a in result_set for a in anc):
            continue
        desc = descendants_ids.get(sid)
        if desc and any(d in result_set for d in desc):
            continue
        result.append(sid)
        result_set.add(sid)
    return result


_MAX_OUTLINE_SECTIONS_TO_SCORE = 250
_MAX_TABLE_GRAPHICS_TO_SCORE = 25
_MAX_RELATED_TOPICS_TO_SCORE = 25
_DEFAULT_MAX_OVERFLOW_SECTIONS = 12

_SECTION_SPLIT_RE = re.compile(r"(?=^===\s*Section:)", re.MULTILINE)
_TABLE_SPLIT_RE = re.compile(r"(?=^###\s*Graphic Table:)", re.MULTILINE)
_COLLAPSE_WS_RE = re.compile(r"\s+")


class DecisionConfig(BaseModel):
    """Configuration controlling Gemini Decisions API Phase 1 reranking."""

    enable_retrieval_rerank: bool = True
    auto_prefetch: bool = False

    section_score_threshold: float = 1.8
    table_score_threshold: float = 1.7
    topic_score_threshold: float = 1.5

    top_k_sections: int = 10
    top_k_tables: int = 4
    top_k_topics: int = 5

    search_drug_monograph_threshold: float = 0.70
    overview_drug_monograph_threshold: float = 0.75
    table_data_threshold: float = 0.70
    max_prefetched_topics_per_turn: int = 3

    @classmethod
    def rerank(cls, *, auto_prefetch: bool = True) -> "DecisionConfig":
        return cls(
            enable_retrieval_rerank=True,
            auto_prefetch=auto_prefetch,
        )

    @classmethod
    def from_mode(cls, mode: str, *, auto_prefetch: bool = True) -> Optional["DecisionConfig"]:
        normalized = (mode or "off").strip().lower()
        if normalized == "off":
            return None
        if normalized == "rerank":
            return cls.rerank(auto_prefetch=auto_prefetch)
        raise ValueError(f"Unknown decision mode: {mode!r} (expected 'off' or 'rerank')")


def _format_patient_profile(profile: Optional[Union[PatientProfile, dict, str]]) -> str:
    if not profile:
        return ""
    if isinstance(profile, str):
        return profile.strip()
    if isinstance(profile, PatientProfile):
        return profile.to_system_block()
    if isinstance(profile, dict):
        return PatientProfile(**profile).to_system_block()
    return str(profile).strip()


def _build_clinical_context_blocks(
    question: str,
    patient_profile: Optional[Union[PatientProfile, dict, str]] = None,
    extra_blocks: Optional[list[str]] = None,
) -> list[dict[str, str]]:
    blocks = [f"QUESTION:\n{question.strip()}"]
    profile_text = _format_patient_profile(patient_profile)
    if profile_text:
        blocks.append(profile_text)
    if extra_blocks:
        blocks.extend(b for b in extra_blocks if b)
    return make_text_blocks(blocks)


# ── 1. Phase 1 Retrieval Acceleration ────────────────────────────────────────


class RankedItem(BaseModel):
    id: str
    title: str
    score: float
    confidence: float = 0.9
    kind: str = "topic"  # "topic", "section", "table", "related_topic"


class SearchRerankResult(BaseModel):
    ok: bool = True
    error: Optional[str] = None
    ranked_topics: list[RankedItem] = Field(default_factory=list)
    top_topics: list[RankedItem] = Field(default_factory=list)
    requires_drug_monograph: bool = False
    drug_monograph_prob: float = 0.0
    monograph_confidence: float = 0.0
    requires_table_data: bool = False
    table_data_prob: float = 0.0
    table_confidence: float = 0.0
    hint: str = ""
    input_tokens: int = 0


class OverviewRerankResult(BaseModel):
    ok: bool = True
    error: Optional[str] = None
    topic_id: str = ""
    topic_title: str = ""
    recommended_section_ids: list[str] = Field(default_factory=list)
    overflow_section_ids: list[RankedItem] = Field(default_factory=list)
    recommended_graphic_ids: list[str] = Field(default_factory=list)
    recommended_related_topic_ids: list[str] = Field(default_factory=list)
    section_scores: list[RankedItem] = Field(default_factory=list)
    graphic_scores: list[RankedItem] = Field(default_factory=list)
    related_topic_scores: list[RankedItem] = Field(default_factory=list)
    needs_drug_monograph: bool = False
    needs_related_topic: bool = False
    needs_additional_source: bool = False
    drug_monograph_prob: float = 0.0
    additional_source_prob: float = 0.0
    monograph_confidence: float = 0.0
    hint: str = ""
    input_tokens: int = 0


def _clip_snippet_hint(snippet: Any, max_chars: int = 90) -> str:
    cleaned = re.sub(r"\s+", " ", str(snippet or "").replace("\x01", "").replace("\x02", "")).strip()
    if not cleaned:
        return ""
    return cleaned if len(cleaned) <= max_chars else cleaned[:max_chars].rstrip() + "…"


def _build_topic_match_hint_map(
    matched_sections: Optional[list[dict[str, Any]]] = None,
    matched_tables: Optional[list[dict[str, Any]]] = None,
) -> dict[str, str]:
    per_topic: dict[str, list[str]] = {}
    for tbl in matched_tables or []:
        pid = str(tbl.get("parentTopicId") or tbl.get("parent_topic_id") or "").strip()
        if pid:
            gid = str(tbl.get("graphicId") or tbl.get("graphic_id") or "").strip()
            title = str(tbl.get("title") or "").strip()
            snip = _clip_snippet_hint(tbl.get("snippet", ""))
            snip_part = f' ("{snip}")' if snip else ""
            per_topic.setdefault(pid, []).append(f"table [{gid}] {title}{snip_part}")
    for sec in matched_sections or []:
        tid = str(sec.get("topicId") or sec.get("topic_id") or "").strip()
        sid = str(sec.get("sectionId") or sec.get("section_id") or "").strip()
        if tid and sid:
            heading = str(sec.get("heading") or "").strip()
            snip = _clip_snippet_hint(sec.get("snippet", ""))
            snip_part = f' ("{snip}")' if snip else ""
            per_topic.setdefault(tid, []).append(f"section [{sid}] {heading}{snip_part}")
    return {tid: "; ".join(list(dict.fromkeys(items))[:3]) for tid, items in per_topic.items()}


def rank_search_candidates(
    client: DecisionClient,
    question: str,
    candidates: list[dict[str, Any]],
    *,
    query: str = "",
    patient_profile: Optional[Union[PatientProfile, dict, str]] = None,
    config: Optional[DecisionConfig] = None,
    matched_sections: Optional[list[dict[str, Any]]] = None,
    matched_tables: Optional[list[dict[str, Any]]] = None,
) -> SearchRerankResult:
    """Score searchTopics candidate topics and detect drug-monograph / table intent in one pass."""
    cfg = config or DecisionConfig()
    if not candidates:
        return SearchRerankResult(ok=True)

    hint_map = _build_topic_match_hint_map(matched_sections, matched_tables)
    candidate_lines = []
    for c in candidates:
        cid = str(c.get("id", ""))
        if not cid:
            continue
        hint = f" — {hint_map[cid]}" if cid in hint_map else ""
        candidate_lines.append(f"- [{cid}] {c.get('title', '')} ({c.get('type', 'medical')}){hint}")
    if not candidate_lines:
        return SearchRerankResult(ok=True)

    profile_text = _format_patient_profile(patient_profile)
    task_instruction = (
        "TASK: Score each candidate's relevance to answering QUESTION"
        + (" for PATIENT PROFILE." if profile_text else ".")
    )
    extra_blocks = []
    if query.strip():
        extra_blocks.append(f"SEARCH QUERY:\n{query.strip()}")
    extra_blocks.append("SEARCH CANDIDATES:\n" + "\n".join(candidate_lines))
    extra_blocks.append(task_instruction)

    input_blocks = _build_clinical_context_blocks(
        question,
        patient_profile=patient_profile,
        extra_blocks=extra_blocks,
    )

    questions: dict[str, dict[str, Any]] = {
        "requires_drug_monograph": noul_question(
            "Does answering this clinical question accurately require consulting a dedicated drug dosing / Lexidrug monograph topic?",
            true_description="Directly asks about a specific drug, or requires monograph-level details (renal/hepatic dose adjustment, pediatric weight dosing, formulation, boxed warnings, contraindications, or drug-drug interactions).",
            false_description="Disease diagnosis, workup, or standard first-line management/regimens normally covered inside a clinical disease topic.",
        ),
        "requires_table_data": noul_question(
            "Does answering this question require checking structured clinical tables (e.g., risk scores, grading criteria, comparative regimens, diagnostic thresholds, or composition/reference lists)?",
            true_description="Structured comparison tables, dosing tables, classification criteria, diagnostic scorecards, or specific reference value lists are important.",
            false_description="Narrative section prose alone is sufficient without table lookup.",
        ),
    }

    key_to_cand: dict[str, tuple[str, str, str]] = {}
    for idx, cand in enumerate(candidates):
        cid = str(cand.get("id", "")).strip()
        title = str(cand.get("title", "")).strip()
        cand_type = str(cand.get("type", "medical")).strip()
        if not cid:
            continue
        q_key = sanitize_question_key(f"topic_{idx}_{cid}", prefix="topic", index=idx)
        key_to_cand[q_key] = (cid, title, cand_type)
        hint_suffix = f" ({hint_map[cid]})" if cid in hint_map else ""
        questions[q_key] = score_question(
            f"Relevance of topic '{title}' (id={cid}, type={cand_type}){hint_suffix} to answering QUESTION.",
            _RELEVANCE_RUBRIC,
        )

    batch = client.decide(input_blocks, questions)
    if not batch.ok and not batch.answers:
        return SearchRerankResult(ok=False, error=batch.error, input_tokens=batch.usage.total_input_tokens)

    ranked: list[RankedItem] = []
    for q_key, (cid, title, cand_type) in key_to_cand.items():
        ans = batch.get_score(q_key)
        if ans is not None:
            ranked.append(
                RankedItem(
                    id=cid,
                    title=title,
                    score=round(ans.score, 3),
                    confidence=round(ans.confidence, 3),
                    kind=cand_type,
                )
            )
    ranked.sort(key=lambda item: (item.score, item.confidence), reverse=True)

    mono_ans = batch.get_noul("requires_drug_monograph")
    table_ans = batch.get_noul("requires_table_data")
    drug_prob = mono_ans.noul if mono_ans else 0.0
    table_prob = table_ans.noul if table_ans else 0.0
    needs_mono = bool(drug_prob >= cfg.search_drug_monograph_threshold)
    needs_table = bool(table_prob >= cfg.table_data_threshold)

    top_items = [r for r in ranked if r.score >= cfg.topic_score_threshold][: cfg.top_k_topics]

    hint_parts = []
    if top_items:
        hint_parts.append(
            "Top topic candidates: "
            + ", ".join(f"[{r.id}] {r.title} (score={r.score:.2f})" for r in top_items)
        )
    elif ranked:
        hint_parts.append(
            f"No search candidates scored >= {cfg.topic_score_threshold:.2f}; refine searchTopics or inspect relatedTopics."
        )
    if needs_mono:
        hint_parts.append(
            "Dosing/adjustment intent detected: ensure a `drug` monograph topic is also consulted if the disease topic omits exact doses."
        )
    if needs_table:
        hint_parts.append(
            "Tabular data likely relevant: check `graphics` (`isTable: true`) in getTopicOverview."
        )

    return SearchRerankResult(
        ok=batch.ok,
        error=batch.error,
        ranked_topics=ranked,
        top_topics=top_items,
        requires_drug_monograph=needs_mono,
        drug_monograph_prob=round(drug_prob, 3),
        monograph_confidence=round(mono_ans.confidence, 3) if mono_ans else 0.0,
        requires_table_data=needs_table,
        table_data_prob=round(table_prob, 3),
        table_confidence=round(table_ans.confidence, 3) if table_ans else 0.0,
        hint=" | ".join(hint_parts),
        input_tokens=batch.usage.total_input_tokens,
    )


def rank_overview_items(
    client: DecisionClient,
    question: str,
    *,
    topic_id: str,
    topic_title: str,
    topic_type: str,
    sections: list[dict[str, Any]],
    graphics: list[dict[str, Any]],
    related_topics: list[dict[str, Any]],
    patient_profile: Optional[Union[PatientProfile, dict, str]] = None,
    config: Optional[DecisionConfig] = None,
    search_requires_table_data: bool = False,
    summary_content: Optional[str] = None,
    matched_sections: Optional[list[dict[str, Any]]] = None,
    matched_tables: Optional[list[dict[str, Any]]] = None,
) -> OverviewRerankResult:
    """Rank outline sections, table graphics, and related topics in one parallel forward pass."""
    cfg = config or DecisionConfig()
    if topic_type == "calc":
        calc_title = topic_title or "Calculator Tool Content"
        return OverviewRerankResult(
            topic_id=topic_id,
            topic_title=topic_title,
            section_scores=[RankedItem(id="FULL", title=calc_title, score=3.0, confidence=1.0, kind="section")],
            ok=True,
        )

    trimmed_sections = [
        s for s in sections
        if s.get("id") and not is_boilerplate_section(str(s.get("title", "")), int(s.get("level", 1)))
    ][:_MAX_OUTLINE_SECTIONS_TO_SCORE]
    trimmed_graphics = [
        g for g in graphics
        if g.get("id") and g.get("isTable", True)
    ][:_MAX_TABLE_GRAPHICS_TO_SCORE]
    trimmed_related = [
        r for r in related_topics
        if r.get("id")
    ][:_MAX_RELATED_TOPICS_TO_SCORE]

    if not trimmed_sections and not trimmed_graphics:
        return OverviewRerankResult(topic_id=topic_id, topic_title=topic_title, ok=True)

    h1_headings = [s for s in sections if int(s.get("level", 1)) == 1][:100]
    h1_digest = (
        "\n\nMajor Heading Outline:\n" + "\n".join(f"- {s.get('title', '')}" for s in h1_headings)
        if h1_headings
        else ""
    )
    table_digest = (
        "\n\nAvailable Tables:\n" + "\n".join(f"- {g.get('title', '')}" for g in trimmed_graphics)
        if trimmed_graphics
        else ""
    )
    norm_topic_id = _norm_topic_id(topic_id)
    overview_gid_set = {str(g.get("id") or "").strip() for g in trimmed_graphics if g.get("id")}
    fts_sec_snippets, fts_desc_notes, fts_match_lines = build_section_fts_maps(
        topic_id, sections, matched_sections
    )
    fts_tbl_snippets: dict[str, str] = {}
    fts_tbl_count = 0
    for tbl in matched_tables or []:
        gid = str(tbl.get("graphicId") or tbl.get("graphic_id") or "").strip()
        pid = _norm_topic_id(tbl.get("parentTopicId") or tbl.get("parent_topic_id") or "")
        if gid and (pid == norm_topic_id or gid in overview_gid_set) and gid not in fts_tbl_snippets:
            snip = _clip_snippet_hint(tbl.get("snippet", ""), max_chars=110)
            fts_tbl_snippets[gid] = snip
            if fts_tbl_count < 4:
                title = str(tbl.get("title") or "").strip()
                snip_note = f': "{snip}"' if snip else ""
                fts_match_lines.append(f"- table [{gid}] {title}{snip_note}")
                fts_tbl_count += 1
    fts_digest = (
        "\n\nFTS Query Matches Inside This Topic:\n" + "\n".join(fts_match_lines)
        if fts_match_lines
        else ""
    )

    clean_summary = (summary_content or "").strip()
    if clean_summary.startswith("=== Section:"):
        clean_summary = clean_summary.partition("\n")[2].strip()
    summary_digest = f"\n\nSummary and Recommendations:\n{clean_summary}" if clean_summary else ""
    topic_block = f"OPEN TOPIC:\n[{topic_id}] {topic_title} (type={topic_type or 'topic'}){h1_digest}{table_digest}{fts_digest}{summary_digest}"
    profile_text = _format_patient_profile(patient_profile)
    task_instruction = (
        "TASK: Score each item's relevance to answering QUESTION"
        + (" for PATIENT PROFILE." if profile_text else ".")
    )
    input_blocks = _build_clinical_context_blocks(
        question,
        patient_profile=patient_profile,
        extra_blocks=[topic_block, task_instruction],
    )

    questions: dict[str, dict[str, Any]] = {}
    questions["is_topic_relevant"] = noul_question(
        f"Is topic '{topic_title}' relevant to answering the clinical question?",
        true_description="This topic contains clinical information pertinent to the inquiry.",
        false_description="This topic is unrelated or off-target for the clinical question.",
    )

    is_drug_topic = (topic_type or "").lower() == "drug"
    if not is_drug_topic:
        questions["needs_drug_monograph"] = noul_question(
            f"While inspecting topic '{topic_title}', does the question also require a separate dedicated drug dosing monograph (renal dosing, interactions, formulation, or pediatric weight dosing)?",
            true_description="A dedicated drug monograph is needed in addition to this disease/management topic.",
            false_description="This topic (or its sections/tables) likely contains sufficient information without an external drug monograph.",
        )
    questions["needs_additional_source"] = noul_question(
        f"Does answering QUESTION require an additional topic or table search beyond what is in '{topic_title}'?",
        true_description="Yes — another topic or table search is needed to cover a separate clinical aspect, reference table, or cross-referenced topic not in this outline.",
        false_description="No — this topic's sections and tables cover the full inquiry.",
    )

    breadcrumbs = build_section_breadcrumbs(sections)
    sec_map: dict[str, tuple[str, str]] = {}
    for idx, sec in enumerate(trimmed_sections):
        sid = str(sec.get("id", "")).strip()
        stitle = str(sec.get("title", "")).strip()
        q_key = sanitize_question_key(f"sec_{idx}_{sid}", prefix="sec", index=idx)
        sec_map[q_key] = (sid, stitle)
        hierarchical_label = breadcrumbs.get(sid) or stitle
        fts_hint = _format_section_fts_hint(sid, fts_sec_snippets, fts_desc_notes)
        questions[q_key] = score_question(
            f"Relevance of section '{hierarchical_label}'{fts_hint} to answering QUESTION.",
            _RELEVANCE_RUBRIC,
        )

    gfx_map: dict[str, tuple[str, str]] = {}
    for idx, gfx in enumerate(trimmed_graphics):
        gid = str(gfx.get("id", "")).strip()
        gtitle = str(gfx.get("title", "")).strip()
        q_key = sanitize_question_key(f"gfx_{idx}_{gid}", prefix="gfx", index=idx)
        gfx_map[q_key] = (gid, gtitle)
        fts_hint = ""
        if gid in fts_tbl_snippets:
            snip = fts_tbl_snippets[gid]
            fts_hint = f' [FTS match: "{snip}"]' if snip else " [FTS match]"
        questions[q_key] = score_question(
            f"Relevance of table '{gtitle}'{fts_hint} to answering QUESTION.",
            _RELEVANCE_RUBRIC,
        )

    rel_map: dict[str, tuple[str, str]] = {}
    for idx, rel in enumerate(trimmed_related):
        rid = str(rel.get("id", "")).strip()
        rtitle = str(rel.get("title", "")).strip()
        q_key = sanitize_question_key(f"rel_{idx}_{rid}", prefix="rel", index=idx)
        rel_map[q_key] = (rid, rtitle)
        questions[q_key] = score_question(
            f"Relevance of linked topic '{rtitle}' to answering QUESTION.",
            _RELATED_TOPIC_RUBRIC,
        )

    batch = client.decide(input_blocks, questions)
    if not batch.ok and not batch.answers:
        return OverviewRerankResult(
            topic_id=topic_id,
            topic_title=topic_title,
            ok=False,
            error=batch.error,
            input_tokens=batch.usage.total_input_tokens,
        )

    def _extract_items(mapping: dict[str, tuple[str, str]], kind: str) -> list[RankedItem]:
        items = []
        for q_key, (item_id, item_title) in mapping.items():
            ans = batch.get_score(q_key)
            if ans is not None:
                items.append(
                    RankedItem(
                        id=item_id,
                        title=item_title,
                        score=round(ans.score, 3),
                        confidence=round(ans.confidence, 3),
                        kind=kind,
                    )
                )
        items.sort(key=lambda it: (it.score, it.confidence), reverse=True)
        return items

    sec_scores = _extract_items(sec_map, "section")
    gfx_scores = _extract_items(gfx_map, "table")
    rel_scores = _extract_items(rel_map, "related_topic")

    # Leaf-first parent penalty (mirrors Kotlin DecisionGates.kt).
    section_level_map = {str(s.get("id")): int(s.get("level", 1)) for s in sections if s.get("id")}
    descendants_map = compute_descendants_map(sections)
    direct_children_map: dict[str, list[dict[str, Any]]] = {}
    for s in sections:
        if s.get("id") and s.get("parentId"):
            direct_children_map.setdefault(str(s["parentId"]), []).append(s)
    score_by_id = {s.id: s.score for s in sec_scores}

    penalized_parents: set[str] = set()
    retained_parents: set[str] = set()

    for sec in sec_scores:
        if sec.score < cfg.section_score_threshold:
            continue
        descendants = descendants_map.get(sec.id) or []
        if not descendants:
            continue
        desc_scores = [(d, score_by_id[str(d["id"])]) for d in descendants if str(d.get("id")) in score_by_id]
        qualifying_desc = [(d, sc) for d, sc in desc_scores if sc >= cfg.section_score_threshold]
        if not qualifying_desc:
            continue

        lv = section_level_map.get(sec.id, 1)
        if lv == 1:
            penalized_parents.add(sec.id)
            continue

        direct_children = direct_children_map.get(sec.id) or descendants
        direct_passing = sum(
            1 for d in direct_children if score_by_id.get(str(d.get("id")), 0.0) >= cfg.section_score_threshold
        )
        mostly_all_pass = bool(direct_children) and (direct_passing * 4 >= len(direct_children) * 3)
        if mostly_all_pass:
            retained_parents.add(sec.id)
        else:
            penalized_parents.add(sec.id)

    def _sec_sort_key(item: RankedItem) -> tuple[float, float]:
        level = section_level_map.get(item.id, 1)
        if item.id in retained_parents:
            specificity_bonus = 0.26
        elif level <= 1:
            specificity_bonus = 0.0
        elif level == 2:
            specificity_bonus = 0.20
        elif level == 3:
            specificity_bonus = 0.22
        else:
            specificity_bonus = 0.24
        ancestor_penalty = -1.25 if item.id in penalized_parents else 0.0
        return (item.score + specificity_bonus + ancestor_penalty, item.confidence)

    qualifying_sections = [
        item for item in sec_scores if item.score >= cfg.section_score_threshold
    ]
    qualifying_sections.sort(key=_sec_sort_key, reverse=True)
    sections_passing = [item.id for item in qualifying_sections]

    # Guard-railed all-leaf parent roll-up: when any multi-child parent (level >= 1) has
    # descendants that are ALL direct leaf children (level == parent_level + 1, count >= 2)
    # and >= 75% pass threshold, emit the parent once at the highest child's sorted position.
    rollup_child_to_parent: dict[str, str] = {}
    rollup_parent_ids: set[str] = set()
    rollup_best_child_score: dict[str, float] = {}
    section_title_map = {str(s.get("id")): str(s.get("title") or "") for s in sections if s.get("id")}
    for sid in score_by_id:
        parent_level = section_level_map.get(sid, 1)
        if parent_level < 1 or is_summary_and_recommendations_title(section_title_map.get(sid, "")):
            continue
        descendants = descendants_map.get(sid) or []
        if not descendants:
            continue
        direct_children = direct_children_map.get(sid) or []
        if len(direct_children) < 2 or len(descendants) != len(direct_children):
            continue
        direct_ids: list[str] = []
        all_direct_leaf_children = True
        for desc in descendants:
            did = str(desc.get("id") or "").strip()
            if not did:
                all_direct_leaf_children = False
                break
            if (
                int(desc.get("level", 1)) != parent_level + 1
                or str(desc.get("parentId") or "") != sid
                or descendants_map.get(did)
            ):
                all_direct_leaf_children = False
                break
            direct_ids.append(did)
        if not all_direct_leaf_children or len(direct_ids) < 2 or len(direct_ids) != len(direct_children):
            continue
        direct_passing = sum(
            1 for did in direct_ids if score_by_id.get(did, 0.0) >= cfg.section_score_threshold
        )
        if direct_passing * 4 >= len(direct_ids) * 3:
            rollup_parent_ids.add(sid)
            rollup_best_child_score[sid] = max(score_by_id.get(did, 0.0) for did in direct_ids)
            for did in direct_ids:
                rollup_child_to_parent[did] = sid

    def _apply_leaf_group_rollup(sorted_ids: list[str]) -> list[str]:
        if not rollup_child_to_parent and not rollup_parent_ids:
            return sorted_ids
        rolled: list[str] = []
        emitted_parents: set[str] = set()
        for sid in sorted_ids:
            parent = rollup_child_to_parent.get(sid)
            if parent is not None:
                if parent not in emitted_parents:
                    emitted_parents.add(parent)
                    rolled.append(parent)
                continue
            if sid in rollup_parent_ids:
                if sid not in emitted_parents:
                    emitted_parents.add(sid)
                    rolled.append(sid)
                continue
            rolled.append(sid)
        return rolled

    rel_ans = batch.get_noul("is_topic_relevant")
    is_topic_relevant = rel_ans.noul if rel_ans else 1.0

    sr_item = (
        next((item for item in sec_scores if is_summary_and_recommendations_title(item.title)), None)
        if (not is_drug_topic and is_topic_relevant >= 0.50)
        else None
    )
    sections_passing_without_sr = (
        [sid for sid in sections_passing if sid != sr_item.id]
        if sr_item is not None
        else sections_passing
    )
    sections_passing_without_sr = _apply_leaf_group_rollup(sections_passing_without_sr)
    sections_passing = _apply_leaf_group_rollup(sections_passing)

    full_filtered_without_sr = filter_subsumed_sections(sections_passing_without_sr, sections, descendants_map)
    dedup_passing = (
        full_filtered_without_sr[: cfg.top_k_sections]
        or filter_subsumed_sections(sections_passing, sections, descendants_map)[: cfg.top_k_sections]
    )
    if dedup_passing:
        base_rec_sections = dedup_passing
    elif is_topic_relevant >= 0.35 and sec_scores and sec_scores[0].score >= 1.0 and sec_scores[0].confidence >= 0.50:
        fallback_candidates = [item.id for item in sec_scores[: min(3, len(sec_scores))]]
        base_rec_sections = filter_subsumed_sections(fallback_candidates, sections, descendants_map)
    else:
        base_rec_sections = []

    sec_item_by_id = {item.id: item for item in sec_scores}
    overflow_section_ids: list[RankedItem] = []
    for sid in full_filtered_without_sr[cfg.top_k_sections:]:
        item = sec_item_by_id.get(sid)
        if item is None or is_summary_and_recommendations_title(item.title):
            continue
        boosted = rollup_best_child_score.get(sid)
        if boosted is not None and boosted > item.score:
            item = item.model_copy(update={"score": boosted})
        overflow_section_ids.append(item)
        if len(overflow_section_ids) >= _DEFAULT_MAX_OVERFLOW_SECTIONS:
            break

    if (
        sr_item is not None
        and base_rec_sections
        and sr_item.id not in base_rec_sections
        and (sr_item.score >= 0.8 or any(s.score >= 1.0 for s in sec_scores))
    ):
        rec_sections = filter_subsumed_sections(base_rec_sections + [sr_item.id], sections, descendants_map)
    else:
        rec_sections = base_rec_sections

    effective_table_threshold = (
        max(1.0, cfg.table_score_threshold - 0.3)
        if search_requires_table_data
        else cfg.table_score_threshold
    )
    rec_graphics = [
        item.id for item in gfx_scores if item.score >= effective_table_threshold
    ][: cfg.top_k_tables]

    rec_related = [
        item.id for item in rel_scores if item.score >= cfg.topic_score_threshold
    ][: cfg.top_k_topics]

    mono_ans = batch.get_noul("needs_drug_monograph")
    drug_prob = mono_ans.noul if (mono_ans and not is_drug_topic) else 0.0
    needs_mono = bool(drug_prob >= cfg.overview_drug_monograph_threshold)

    add_ans = batch.get_noul("needs_additional_source")
    add_prob = add_ans.noul if add_ans else 0.0
    needs_additional = bool(add_prob >= 0.70)

    best_section_score = sec_scores[0].score if sec_scores else 0.0
    dominant_related = next(
        (r for r in rel_scores if r.id != topic_id and r.score >= 2.6 and (r.score > best_section_score or r.score >= 2.8)),
        None
    )
    needs_related_topic = dominant_related is not None

    hint_lines = []
    if rec_sections:
        top_sec_str = ", ".join(rec_sections)
        hint_lines.append(f"Recommended sectionIds for getTopicSectionsText: {top_sec_str}.")
    elif sec_scores and all(s.score < 1.0 for s in sec_scores):
        hint_lines.append(
            "All sections in this topic scored low relevance (<1.0); check relatedTopics or refine searchTopics."
        )
    if rec_graphics:
        top_gfx_str = ", ".join(rec_graphics)
        hint_lines.append(f"Recommended table graphicIds: {top_gfx_str}.")
    if rec_related:
        top_rel_str = ", ".join(
            f"[{item.id}] {item.title} ({item.score:.2f})"
            for item in rel_scores
            if item.id in rec_related
        )
        hint_lines.append(f"High-signal relatedTopics: {top_rel_str}.")
    if needs_mono:
        hint_lines.append(
            "Consider checking a dedicated Lexidrug monograph if exact dosing is required."
        )
    if needs_related_topic:
        hint_lines.append("Dedicated specialty related topic likely needed.")
    if needs_additional:
        hint_lines.append(
            "Current topic leaves part of the question uncovered; run another searchTopics or getGraphicContent call for missing details."
        )

    return OverviewRerankResult(
        ok=batch.ok,
        error=batch.error,
        topic_id=topic_id,
        topic_title=topic_title,
        recommended_section_ids=rec_sections,
        overflow_section_ids=overflow_section_ids,
        recommended_graphic_ids=rec_graphics,
        recommended_related_topic_ids=rec_related,
        section_scores=sec_scores,
        graphic_scores=gfx_scores,
        related_topic_scores=rel_scores,
        needs_drug_monograph=needs_mono,
        needs_related_topic=needs_related_topic,
        needs_additional_source=needs_additional,
        drug_monograph_prob=round(drug_prob, 3),
        additional_source_prob=round(add_prob, 3),
        monograph_confidence=round(mono_ans.confidence, 3) if mono_ans else 0.0,
        hint=" ".join(hint_lines),
        input_tokens=batch.usage.total_input_tokens,
    )


def _preview_hint_note(prefetched_preview: Optional[str], needs_drug_monograph: bool) -> str:
    if not prefetched_preview:
        return ""
    if needs_drug_monograph:
        return " Regimen excerpt included in 'prefetchedPreview' to identify drug monographs."
    return " Prefetched evidence digest included in 'prefetchedPreview'."


def build_prefetched_digest(
    sections_markdown: Optional[str],
    tables_markdown: Optional[str],
    *,
    max_chars: int = 2000,
) -> Optional[str]:
    """Build a compact digest of auto-prefetched sections and tables for Stage 1 visibility."""
    entries: list[str] = []
    sec_raw = (sections_markdown or "").strip()
    if sec_raw:
        blocks = [b for b in _SECTION_SPLIT_RE.split(sec_raw) if b.strip()]
        for block in blocks:
            lines = block.strip().splitlines()
            header = lines[0].strip() if lines else ""
            body = _COLLAPSE_WS_RE.sub(" ", " ".join(lines[1:])).strip()
            snippet = (body[:180].rstrip() + "…") if len(body) > 180 else body
            if header.startswith("===") and snippet:
                line = f"{header} {snippet}"
            else:
                flat = _COLLAPSE_WS_RE.sub(" ", block).strip()
                line = (flat[:200].rstrip() + "…") if len(flat) > 200 else flat
            if line:
                entries.append(line)

    tbl_raw = (tables_markdown or "").strip()
    if tbl_raw:
        blocks = [b for b in _TABLE_SPLIT_RE.split(tbl_raw) if b.strip()]
        for block in blocks:
            lines = [ln for ln in block.strip().splitlines() if ln.strip()][:3]
            summary = _COLLAPSE_WS_RE.sub(" ", " | ".join(lines)).strip()
            clipped = (summary[:200].rstrip() + "…") if len(summary) > 200 else summary
            if clipped:
                entries.append(clipped)

    if not entries:
        return None
    joined = "\n".join(entries)
    return (joined[:max_chars].rstrip() + "…") if len(joined) > max_chars else joined


def inject_search_rerank_into_json(
    raw_json: str,
    rerank: SearchRerankResult,
    *,
    auto_chained_topic_id: Optional[str] = None,
    auto_chained_topic_ids: Optional[list[str]] = None,
    auto_prefetched_topic_ids: Optional[list[str]] = None,
    auto_prefetched: bool = False,
    needs_drug_monograph: Optional[bool] = None,
    needs_related_topic: bool = False,
    needs_additional_source: bool = False,
    needs_table_data: bool = False,
    promising_related_summary: Optional[str] = None,
    prefetched_preview: Optional[str] = None,
    overflow_by_topic: Optional[dict[str, list[RankedItem]]] = None,
) -> str:
    """Injects calibrated search rerank and auto-chaining outcomes into searchTopics response JSON."""
    try:
        data = json.loads(raw_json)
    except Exception:
        return raw_json
    if not isinstance(data, dict):
        return raw_json

    chained_ids = list(auto_chained_topic_ids or ([auto_chained_topic_id] if auto_chained_topic_id else []))
    prefetched_ids = (
        list(auto_prefetched_topic_ids)
        if auto_prefetched_topic_ids
        else (chained_ids if auto_prefetched else [])
    )
    unprefetched_ids = [tid for tid in chained_ids if tid not in prefetched_ids]

    effective_drug = rerank.requires_drug_monograph if needs_drug_monograph is None else needs_drug_monograph
    hint_parts = []
    if chained_ids:
        tid_str = ", ".join(f"[{t}]" for t in chained_ids)
        hint_parts.append(f"Auto-selected candidate(s) {tid_str} based on top Decision API relevance scores.")
    elif rerank.ranked_topics:
        hint_parts.append("No search candidates passed relevance threshold; refine searchTopics or check relatedTopics.")

    if effective_drug:
        hint_parts.append("Dosing/adjustment intent detected: ensure a `drug` monograph topic is also consulted.")
    if needs_related_topic:
        rel_note = f" (e.g. {promising_related_summary})" if promising_related_summary else ""
        hint_parts.append(f"Specialized clinical sub-topic needed{rel_note}.")
    if needs_additional_source:
        hint_parts.append(
            "Current topic does not fully cover all parts of the question; run another searchTopics or getGraphicContent call for missing details."
        )
    if needs_table_data:
        hint_parts.append(
            "Structured table data still needed (not yet retrieved—search for the relevant table or call getGraphicContent)."
        )
    non_empty_overflow = {
        tid: items for tid, items in (overflow_by_topic or {}).items() if items
    }
    if non_empty_overflow:
        ov_summary = "; ".join(
            f"{tid}: {', '.join(it.id for it in items)}" for tid, items in non_empty_overflow.items()
        )
        hint_parts.append(f"Additional relevant sections (overflowSectionIds): {ov_summary}.")

    preview_note = _preview_hint_note(prefetched_preview, effective_drug)
    if auto_prefetched:
        hint_parts.append(f"Sections and tables already prefetched into context.{preview_note}")
    elif prefetched_ids:
        pref_str = ", ".join(prefetched_ids)
        rem_str = ", ".join(unprefetched_ids)
        hint_parts.append(
            f"Auto-prefetched top evidence for topic(s) {pref_str}; call getTopicOverview for remaining topic(s) {rem_str}.{preview_note}"
        )

    is_chained = bool(chained_ids)
    payload: dict[str, Any] = {
        "topTopics": [
            {"id": item.id, "title": item.title, "score": item.score}
            for item in rerank.top_topics
        ],
        "requiresDrugMonograph": (
            False if (is_chained and auto_prefetched and not effective_drug) else (rerank.requires_drug_monograph or bool(effective_drug))
        ),
        "requiresTableData": rerank.requires_table_data,
        "hint": " ".join(hint_parts),
    }
    if is_chained:
        payload["autoChainedTopicId"] = chained_ids[0]
        if len(chained_ids) > 1:
            payload["autoChainedTopicIds"] = chained_ids
        if auto_prefetched:
            payload["autoPrefetched"] = True
        elif prefetched_ids:
            payload["autoPrefetchedTopicIds"] = prefetched_ids
        payload["needsDrugMonograph"] = bool(effective_drug)
        payload["needsRelatedTopic"] = needs_related_topic
        payload["needsAdditionalSource"] = needs_additional_source
        payload["needsTableData"] = needs_table_data
        if non_empty_overflow:
            payload["overflowSectionIds"] = [
                {"topicId": tid, "id": item.id, "title": item.title, "score": item.score}
                for tid, items in non_empty_overflow.items()
                for item in items
            ]
        if prefetched_preview:
            payload["prefetchedPreview"] = prefetched_preview

    data["decisionRerank"] = payload
    return json.dumps(data, ensure_ascii=False)


def inject_overview_rerank_into_json(
    raw_json: str,
    rerank: OverviewRerankResult,
    *,
    auto_prefetched: bool = False,
    prefetched_sections_chars: int = 0,
    prefetched_tables_chars: int = 0,
    prune_low_scoring_sections: bool = True,
    prefetched_preview: Optional[str] = None,
    needs_related_topic: bool = False,
) -> str:
    """Injects overview rerank into getTopicOverview response, optionally pruning low-scoring sections."""
    if not rerank.ok:
        return raw_json
    try:
        data = json.loads(raw_json)
    except Exception:
        return raw_json
    if not isinstance(data, dict) or data.get("error"):
        return raw_json

    has_any_rec = bool(
        rerank.recommended_section_ids
        or rerank.recommended_graphic_ids
        or (needs_related_topic and rerank.recommended_related_topic_ids)
        or rerank.needs_drug_monograph
        or rerank.overflow_section_ids
    )
    if not has_any_rec and not auto_prefetched:
        return raw_json

    hint_parts = []
    if rerank.recommended_section_ids:
        sec_prefix = "Auto-prefetched sectionIds" if auto_prefetched else "Recommended sectionIds for getTopicSectionsText"
        hint_parts.append(f"{sec_prefix}: {', '.join(rerank.recommended_section_ids)}.")
    elif rerank.section_scores and all(s.score < 1.0 for s in rerank.section_scores):
        hint_parts.append("All sections in this topic scored low relevance (<1.0); check relatedTopics or refine searchTopics.")

    if rerank.overflow_section_ids:
        overflow_ids_str = ", ".join(item.id for item in rerank.overflow_section_ids)
        hint_parts.append(f"Additional relevant sections (overflowSectionIds): {overflow_ids_str}.")

    if rerank.recommended_graphic_ids:
        gfx_prefix = "Auto-prefetched table graphicIds" if auto_prefetched else "Recommended table graphicIds for getGraphicContent"
        hint_parts.append(f"{gfx_prefix}: {', '.join(rerank.recommended_graphic_ids)}.")
    if needs_related_topic and rerank.recommended_related_topic_ids:
        rel_str = ", ".join(f"[{r.id}] {r.title}" for r in rerank.related_topic_scores if r.id in rerank.recommended_related_topic_ids)
        hint_parts.append(f"Consider related topics if initial sections lack needed depth: {rel_str}.")
    if rerank.needs_drug_monograph:
        hint_parts.append("Consider checking a dedicated Lexidrug monograph if exact dosing is required.")
    if rerank.needs_additional_source:
        hint_parts.append("Current topic leaves part of the question uncovered; run another searchTopics or getGraphicContent call for missing details.")
    if needs_related_topic:
        hint_parts.append("Dedicated specialty related topic likely needed.")
    if auto_prefetched:
        char_info = f" ({prefetched_sections_chars} chars text, {prefetched_tables_chars} chars tables)" if (prefetched_sections_chars > 0 or prefetched_tables_chars > 0) else ""
        preview_note = _preview_hint_note(prefetched_preview, rerank.needs_drug_monograph)
        hint_parts.append(f"Auto-prefetched evidence{char_info} is already added to retrieved evidence; only fetch additional sections if a gap remains.{preview_note}")

    exposed_related = (
        [
            {"id": item.id, "title": item.title, "score": item.score}
            for item in rerank.related_topic_scores
            if item.id in rerank.recommended_related_topic_ids
        ]
        if needs_related_topic
        else []
    )
    payload: dict[str, Any] = {
        "recommendedSectionIds": rerank.recommended_section_ids,
        "overflowSectionIds": [
            {"id": item.id, "title": item.title, "score": item.score}
            for item in rerank.overflow_section_ids
        ],
        "recommendedGraphicIds": rerank.recommended_graphic_ids,
        "recommendedRelatedTopics": exposed_related,
        "needsDrugMonograph": rerank.needs_drug_monograph,
        "needsRelatedTopic": needs_related_topic,
        "needsAdditionalSource": rerank.needs_additional_source,
        "hint": " ".join(hint_parts),
    }
    if auto_prefetched:
        payload["autoPrefetched"] = True
        payload["prefetchedSectionsChars"] = prefetched_sections_chars
        payload["prefetchedTablesChars"] = prefetched_tables_chars
        if prefetched_preview:
            payload["prefetchedPreview"] = prefetched_preview

    # Prune low-scoring sections whenever rerank scores exist and list is long
    sections_list = data.get("sections")
    if prune_low_scoring_sections and rerank.section_scores and isinstance(sections_list, list) and len(sections_list) > 15:
        kept_ids = (
            set(rerank.recommended_section_ids)
            | {s.id for s in rerank.overflow_section_ids}
            | {s.id for s in rerank.section_scores if s.score >= 1.0}
        )
        if kept_ids:
            data["sections"] = [
                s for s in sections_list
                if not isinstance(s, dict) or not s.get("id") or str(s.get("id")) in kept_ids
            ]

    data["decisionRerank"] = payload
    return json.dumps(data, ensure_ascii=False)


def enrich_overview_for_off_mode(
    raw_json: str,
    topic_id: str,
    sections: list[dict[str, Any]],
    *,
    topic_type: str = "medical",
    matched_sections: Optional[list[dict[str, Any]]] = None,
) -> str:
    """Enrich `getTopicOverview` JSON for `DecisionMode.OFF` (boilerplate strip, breadcrumbs, descendantCount, FTS hints)."""
    if (topic_type or "").lower() == "calc" or not sections:
        return raw_json
    try:
        data = json.loads(raw_json)
    except Exception:
        return raw_json
    if not isinstance(data, dict) or data.get("error"):
        return raw_json

    sec_list = data.get("sections")
    if not isinstance(sec_list, list):
        return raw_json

    desc_counts = compute_descendant_counts(sections)
    direct_fts, desc_notes, _ = build_section_fts_maps(topic_id, sections, matched_sections)
    level_by_id = {str(s.get("id")): int(s.get("level", 1)) for s in sections if s.get("id")}
    title_by_id = {str(s.get("id")): str(s.get("title", "")) for s in sections if s.get("id")}

    enriched_sections: list[dict[str, Any]] = []
    for item in sec_list:
        if not isinstance(item, dict):
            continue
        sid = str(item.get("id") or "").strip()
        title = str(item.get("title") or title_by_id.get(sid, "")).strip()
        lv = int(item.get("level") or level_by_id.get(sid, 1))
        if sid and is_boilerplate_section(title, lv):
            continue
        copy_item = dict(item)
        dc = desc_counts.get(sid, 0)
        if dc > 0:
            copy_item["descendantCount"] = dc
        if sid in direct_fts:
            copy_item["ftsMatch"] = direct_fts[sid] or "matched"
        elif sid in desc_notes:
            ctitle, csnip = desc_notes[sid]
            copy_item["ftsMatch"] = f"in '{ctitle}': {csnip}" if csnip else f"in '{ctitle}'"
        enriched_sections.append(copy_item)

    data["sections"] = enriched_sections
    return json.dumps(data, ensure_ascii=False)


def inject_rerank_into_tool_json(raw_json: str, rerank_payload: dict[str, Any]) -> str:
    """Attach a `decisionRerank` dictionary to a JSON tool payload (backwards-compatibility helper)."""
    try:
        data = json.loads(raw_json)
    except Exception:
        return raw_json
    if not isinstance(data, dict):
        return raw_json
    data["decisionRerank"] = rerank_payload
    return json.dumps(data, ensure_ascii=False)
