"""Structured Plan-Then-Retrieve helpers for ClinRef's clinical orchestrator.

Provides:
- Zero-regex, multilingual-safe clinical query planning (`RetrievalPlan`, `PlannedQuery`)
- Opaque-key listwise candidate selection + 1-pass gap filling (`SelectionDecision`)
- Deterministic Stage 2 evidence budget packing (`pack_evidence_budget`)
- Rate-limit pacing & transient-disconnect retry helpers (`RatePacer`, `invoke_llm_resilient`)
"""

from __future__ import annotations

import json
import re
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Iterable, Literal, Optional, Sequence

from clinref.core.models import FetchedGraphic, FetchedSection
from clinref.core.reasoning import content_to_text, strip_reasoning

QueryScope = Literal["medical", "drug", "both"]

VALID_SCOPES = frozenset({"medical", "drug", "both"})
VALID_INTENTS = frozenset({
    "ddx",
    "diagnosis",
    "workup",
    "treatment",
    "dosing",
    "interaction",
    "adverse_effect",
    "contraindication",
    "monitoring",
    "calculator",
    "general",
})

SUBSUMED_MARKER = "(Content included in section ["
CODE_FENCE_RE = re.compile(r"(?is)```(?:json)?\s*([\s\S]*?)\s*```")

DEFAULT_CANDIDATE_SECTIONS = 36
EXPANDED_CANDIDATE_SECTIONS = 48
DEFAULT_CANDIDATE_TABLES = 16
DEFAULT_MAX_INLINE_TABLES = 8
DEFAULT_MAX_EVIDENCE_CHARS = 256_000
DEFAULT_MAX_SYNTHESIS_SECTIONS = 12
COMPLEX_MAX_SYNTHESIS_SECTIONS = 16
DEFAULT_MAX_SYNTHESIS_TABLES = 6
COMPLEX_MAX_SYNTHESIS_TABLES = 8
DEFAULT_MAX_GAPS = 2
COMPLEX_MAX_GAPS = 3


def is_complex_query(intent: str, query_count: int) -> bool:
    return (intent or "").strip().lower() == "ddx" or query_count >= 4


def default_scope_for_intent(intent: str) -> QueryScope:
    """Return default query scope implied by a planner intent."""
    clean = (intent or "").strip().lower()
    if clean in {"ddx", "diagnosis", "workup"}:
        return "medical"
    if clean in {"dosing", "interaction"}:
        return "drug"
    return "both"


def candidate_sections_for_plan(intent: str, query_count: int = 1) -> int:
    """Return Stage 1 candidate section cap: 48 for DDx or >=3 subqueries, 36 otherwise."""
    if (intent or "").strip().lower() == "ddx" or query_count >= 3:
        return EXPANDED_CANDIDATE_SECTIONS
    return DEFAULT_CANDIDATE_SECTIONS


def synthesis_caps_for_plan(
    intent: str,
    query_count: int = 1,
    configured_max_sections: Optional[int] = None,
    configured_max_tables: Optional[int] = None,
) -> tuple[int, int, int]:
    """Return `(max_sections, max_tables, max_gaps)` scaled for complex DDx / multi-query plans."""
    complex_q = is_complex_query(intent, query_count)
    secs = (
        configured_max_sections
        if configured_max_sections is not None
        else (COMPLEX_MAX_SYNTHESIS_SECTIONS if complex_q else DEFAULT_MAX_SYNTHESIS_SECTIONS)
    )
    tbls = (
        configured_max_tables
        if configured_max_tables is not None
        else (COMPLEX_MAX_SYNTHESIS_TABLES if complex_q else DEFAULT_MAX_SYNTHESIS_TABLES)
    )
    gaps = COMPLEX_MAX_GAPS if complex_q else DEFAULT_MAX_GAPS
    return secs, tbls, gaps


@dataclass(frozen=True)
class PlannedQuery:
    q: str
    scope: QueryScope = "both"
    want_tables: bool = True


@dataclass(frozen=True)
class RetrievalPlan:
    intent: str = "general"
    facets: tuple[str, ...] = ()
    queries: tuple[PlannedQuery, ...] = ()
    need_calculator: bool = False
    resolved_question: str = ""
    raw_ok: bool = True


@dataclass(frozen=True)
class SelectionDecision:
    keep_sections: tuple[str, ...] = ()
    keep_tables: tuple[str, ...] = ()
    gap_queries: tuple[PlannedQuery, ...] = ()
    raw_ok: bool = True


@dataclass(frozen=True)
class EvidenceBudgetStats:
    sections_in: int
    sections_out: int
    sections_trimmed: int
    tables_in: int
    tables_out: int
    tables_trimmed: int
    total_chars: int
    dropped_stubs: int


PLANNER_SYSTEM_PROMPT = """You are ClinRef's clinical retrieval planner for an offline UpToDate database.
Do NOT answer the medical question. Return strict JSON only (no prose or markdown outside JSON).

Schema:
{
  "intent": "ddx|diagnosis|workup|treatment|dosing|interaction|adverse_effect|contraindication|monitoring|calculator|general",
  "resolved_question": "",
  "facets": ["2-6 concise clinical facets covering key findings, risk factors, life stage, constraints, and urgent exclusions"],
  "queries": [
    {"q": "1-5 canonical English UpToDate keywords", "scope": "medical|drug|both", "want_tables": true}
  ],
  "need_calculator": false
}

Rules:
1. Normalize abbreviations, lay wording, typos, and non-English text into canonical English keywords. Strip filler words and irrelevant exact ages/sex—keep qualifiers that change guidance (e.g., neonate, pediatric, adolescent, pregnant, postpartum, lactation, elderly, immunocompromised, renal/hepatic impairment).
2. Emit 1-5 focused subqueries, each <=5 words—never combine unrelated entities or paste a vignette:
   - Bare single drug or disease name: 1 short query (1-3 words; do not add filler qualifiers).
   - Single-entity question: 1 focused query.
   - Drug-drug interaction or multi-drug lookup: 1 scope="drug" query per drug.
   - Comparing multiple drugs for a condition: 1 scope="medical" query for the condition guideline plus 1 scope="drug" query per drug (within the 5-query limit).
   - Score, calculator, or formula alongside a drug/condition: add 1 dedicated subquery (want_tables=false).
   - Broad DDx or complex multi-system vignette: 3-5 queries covering primary presentation, key etiologic buckets, population context, and urgent mimics.
3. Scope: "medical" for clinical reviews (DDx, diagnosis, workup, guidelines, management); "drug" for standalone drug monographs and drug-drug interactions; "both" when pairing a drug with a condition or when unsure.
4. Set need_calculator=true when the inquiry asks for a clinical score, risk calculator, severity score, or equation/formula.
5. If `<recent_conversation>` is absent, always leave `resolved_question` as "". Otherwise, if the inquiry depends on prior context, rewrite it as a self-contained question in the inquiry's language, carrying forward only needed constraints/diagnoses/medications."""


SELECTOR_SYSTEM_PROMPT = """You are ClinRef's clinical evidence selector. Given the inquiry, facets, and UpToDate candidate sections (S1..Sn) and tables (T1..Tm), choose the most relevant, non-redundant bundle for synthesis.
Do NOT answer the medical question. Return strict JSON only.

Schema:
{
  "keep_sections": ["S1", "S4"],
  "keep_tables": ["T1", "T2"],
  "gap_queries": [
    {"q": "1-5 canonical English keywords for a missing clinical facet", "scope": "medical|drug|both", "want_tables": true}
  ]
}

Rules:
1. Rank `keep_sections` most-relevant first (respect `max_sections` in `<limits>`). Fewer is better when fewer suffice; drop off-topic or duplicate noise ruthlessly.
2. Rank `keep_tables` most-relevant first (respect `max_tables` in `<limits>`). Keep only tables that directly answer the inquiry; skip staging/scoring tables unless grading or scoring is asked.
3. Cover all relevant clinical facets, including life-stage constraints, key differential categories (when DDx), and urgent exclusions.
4. Emit `gap_queries` (0 to `max_gaps` in `<limits>`) only if a major clinical facet, named drug, population guideline, or urgent mimic is genuinely absent. Each `gap_query` must be <=5 canonical English keywords (no filler words like `drugs`, `choices`, or `management`). Do NOT emit `gap_queries` for non-clinical details outside a medical reference. Otherwise set `"gap_queries": []`.
5. Use only exact keys listed in `<candidate_evidence>` (e.g., "S3", "T2"). Never invent keys."""


def _extract_balanced_json_object(text: str) -> Optional[str]:
    start = text.find("{")
    if start == -1:
        return None
    depth = 0
    in_string = False
    escaped = False
    for idx in range(start, len(text)):
        ch = text[idx]
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return text[start : idx + 1]
    return None


def parse_json_object(raw: Any) -> Optional[dict[str, Any]]:
    """Parse a JSON object from raw LLM output, stripping thoughts and markdown fences."""
    text = strip_reasoning(content_to_text(raw)).strip()
    if not text:
        return None
    candidates = [text]
    for match in CODE_FENCE_RE.finditer(text):
        fenced = match.group(1).strip()
        if fenced:
            candidates.insert(0, fenced)
    for cand in candidates:
        try:
            obj = json.loads(cand)
            if isinstance(obj, dict):
                return obj
        except Exception:
            pass
        balanced = _extract_balanced_json_object(cand)
        if balanced:
            try:
                obj = json.loads(balanced)
                if isinstance(obj, dict):
                    return obj
            except Exception:
                continue
    return None


def _clean_planned_queries(
    raw_queries: Any,
    *,
    max_queries: int = 5,
    default_scope: QueryScope = "both",
) -> list[PlannedQuery]:
    if not isinstance(raw_queries, list):
        return []
    out: list[PlannedQuery] = []
    seen: set[tuple[str, str]] = set()
    for item in raw_queries:
        if isinstance(item, str):
            q_str = " ".join(item.split()).strip()
            scope: QueryScope = default_scope
            want_tables = True
        elif isinstance(item, dict):
            q_str = " ".join(str(item.get("q") or item.get("query") or "").split()).strip()
            raw_scope = str(item.get("scope") or default_scope).strip().lower()
            scope = raw_scope if raw_scope in VALID_SCOPES else default_scope  # type: ignore[assignment]
            want_tables = bool(item.get("want_tables", item.get("wantTables", True)))
        else:
            continue
        if not q_str:
            continue
        key = (q_str.lower(), scope)
        if key in seen:
            continue
        seen.add(key)
        out.append(PlannedQuery(q=q_str, scope=scope, want_tables=want_tables))
        if len(out) >= max_queries:
            break
    return out


def parse_retrieval_plan(
    raw: Any,
    fallback_query: str,
    *,
    max_queries: int = 5,
) -> RetrievalPlan:
    """Parse planner JSON safely, falling back to the raw query if malformed."""
    fallback = (fallback_query or "").strip()
    obj = parse_json_object(raw)
    if obj is None:
        return RetrievalPlan(
            intent="general",
            facets=(fallback[:120],) if fallback else (),
            queries=(PlannedQuery(q=fallback, scope="both", want_tables=True),) if fallback else (),
            raw_ok=False,
        )

    raw_intent = str(obj.get("intent") or "general").strip().lower()
    intent = raw_intent if raw_intent in VALID_INTENTS else "general"

    facets_raw = obj.get("facets")
    facets: list[str] = []
    if isinstance(facets_raw, list):
        for f in facets_raw:
            fs = " ".join(str(f or "").split()).strip()
            if fs and fs not in facets:
                facets.append(fs)
            if len(facets) >= 8:
                break

    default_scope: QueryScope = default_scope_for_intent(intent)
    queries = _clean_planned_queries(
        obj.get("queries"),
        max_queries=max_queries,
        default_scope=default_scope,
    )
    if not queries and fallback:
        queries = [PlannedQuery(q=fallback, scope=default_scope, want_tables=True)]

    raw_resolved = obj.get("resolved_question", obj.get("resolvedQuestion", ""))
    resolved_question = " ".join(str(raw_resolved or "").split()).strip()
    return RetrievalPlan(
        intent=intent,
        facets=tuple(facets),
        queries=tuple(queries),
        need_calculator=bool(obj.get("need_calculator", obj.get("needCalculator", False))),
        resolved_question=resolved_question,
        raw_ok=True,
    )


def parse_selection_decision(
    raw: Any,
    valid_section_keys: Iterable[str],
    valid_table_keys: Iterable[str],
    *,
    max_sections: int = DEFAULT_MAX_SYNTHESIS_SECTIONS,
    max_tables: int = DEFAULT_MAX_SYNTHESIS_TABLES,
    max_gaps: int = DEFAULT_MAX_GAPS,
    default_gap_scope: QueryScope = "both",
) -> SelectionDecision:
    """Parse listwise selector JSON using opaque keys (`S1..Sn`, `T1..Tm`)."""
    sec_set = set(valid_section_keys)
    tbl_set = set(valid_table_keys)
    obj = parse_json_object(raw)
    if obj is None:
        return SelectionDecision(raw_ok=False)

    def _filter_keys(raw_list: Any, allowed: set[str], limit: int) -> tuple[str, ...]:
        if not isinstance(raw_list, list):
            return ()
        out: list[str] = []
        seen: set[str] = set()
        for item in raw_list:
            k = str(item or "").strip()
            if k in allowed and k not in seen:
                seen.add(k)
                out.append(k)
                if len(out) >= limit:
                    break
        return tuple(out)

    keep_sections = _filter_keys(
        obj.get("keep_sections", obj.get("keepSections")),
        sec_set,
        max_sections,
    )
    keep_tables = _filter_keys(
        obj.get("keep_tables", obj.get("keepTables")),
        tbl_set,
        max_tables,
    )
    gap_queries = _clean_planned_queries(
        obj.get("gap_queries", obj.get("gapQueries")),
        max_queries=max_gaps,
        default_scope=default_gap_scope,
    )
    return SelectionDecision(
        keep_sections=keep_sections,
        keep_tables=keep_tables,
        gap_queries=tuple(gap_queries),
        raw_ok=True,
    )


def format_recent_history(
    messages: Sequence[Any],
    *,
    current_question: str = "",
    max_turns: int = 4,
    max_assistant_chars: int = 400,
    max_user_chars: int = 300,
) -> str:
    """Format the last `max_turns` prior user/assistant turns for Planner/Selector context only.

    Excludes system messages, tool messages, and the trailing current user question.
    """
    filtered: list[tuple[str, str]] = []
    for msg in messages:
        role = getattr(msg, "type", "") or ""
        if role not in ("human", "ai"):
            continue
        text = " ".join(strip_reasoning(content_to_text(getattr(msg, "content", ""))).split()).strip()
        if not text:
            continue
        filtered.append((role, text))

    # Drop the trailing current user message so it isn't duplicated inside <recent_conversation>.
    cur_norm = " ".join((current_question or "").split()).strip()
    if filtered and filtered[-1][0] == "human" and (not cur_norm or filtered[-1][1] == cur_norm):
        filtered.pop()

    if not filtered:
        return ""
    # Keep at most max_turns user+assistant pairs (2 * max_turns messages).
    window = filtered[-(max(1, max_turns) * 2) :]
    lines: list[str] = []
    for role, text in window:
        cap = max_user_chars if role == "human" else max_assistant_chars
        clipped = text if len(text) <= cap else text[: max(0, cap - 3)].rstrip() + "..."
        label = "Clinician" if role == "human" else "Assistant"
        lines.append(f"{label}: {clipped}")
    return "\n".join(lines)


def format_planner_user_prompt(question: str, patient_block: str = "", history_block: str = "") -> str:
    parts: list[str] = []
    if patient_block.strip():
        parts.extend(["<active_patient_profile>", patient_block.strip(), "</active_patient_profile>", ""])
    if history_block.strip():
        parts.extend(["<recent_conversation>", history_block.strip(), "</recent_conversation>", ""])
    parts.extend(["<clinical_inquiry>", (question or "").strip(), "</clinical_inquiry>"])
    return "\n".join(parts)


def format_selector_user_prompt(
    question: str,
    plan: RetrievalPlan,
    section_entries: Sequence[tuple[str, str]],
    table_entries: Sequence[tuple[str, str]],
    patient_block: str = "",
    history_block: str = "",
    *,
    max_sections: int = DEFAULT_MAX_SYNTHESIS_SECTIONS,
    max_tables: int = DEFAULT_MAX_SYNTHESIS_TABLES,
    max_gaps: int = DEFAULT_MAX_GAPS,
) -> str:
    """Format compact candidate manifest with opaque keys (`S1..Sn`, `T1..Tm`)."""
    parts: list[str] = []
    if patient_block.strip():
        parts.extend(["<active_patient_profile>", patient_block.strip(), "</active_patient_profile>", ""])
    if history_block.strip():
        parts.extend(["<recent_conversation>", history_block.strip(), "</recent_conversation>", ""])
    parts.extend([
        "<clinical_inquiry>",
        (question or "").strip(),
        "</clinical_inquiry>",
        "",
        f"<intent>{plan.intent}</intent>",
        f"<limits>max_sections={max_sections}, max_tables={max_tables}, max_gaps={max_gaps}</limits>",
        "<facets>",
        *(f"- {f}" for f in plan.facets),
        "</facets>",
        "",
        "<candidate_evidence>",
    ])
    if section_entries:
        parts.append("SECTIONS:")
        for key, desc in section_entries:
            parts.append(f"[{key}] {desc}")
    if table_entries:
        parts.append("TABLES:")
        for key, desc in table_entries:
            parts.append(f"[{key}] {desc}")
    if not section_entries and not table_entries:
        parts.append("(no candidates found)")
    parts.append("</candidate_evidence>")
    return "\n".join(parts)


def _trim_at_boundary(text: str, limit: int) -> tuple[str, bool]:
    """Trim markdown/plain text cleanly at newline or sentence boundary within `limit` chars."""
    s = (text or "").strip()
    if limit <= 0:
        return "", bool(s)
    if len(s) <= limit:
        return s, False
    nl_marker = "\n[... truncated for evidence budget ...]"
    sp_marker = " [... truncated for evidence budget ...]"
    marker_len = max(len(nl_marker), len(sp_marker))
    if limit <= marker_len:
        return s[:limit], True
    inner_limit = limit - marker_len
    head = s[:inner_limit]
    # Prefer a newline break in the last 30% of the window (keeps table rows & bullets intact).
    min_cut = int(inner_limit * 0.70)
    nl = head.rfind("\n", min_cut)
    if nl != -1:
        return head[:nl].rstrip() + nl_marker, True
    sent = max(head.rfind(". ", min_cut), head.rfind("; ", min_cut))
    if sent != -1:
        return head[: sent + 1].rstrip() + sp_marker, True
    ws = head.rfind(" ", min_cut)
    cut = ws if ws != -1 else inner_limit
    return head[:cut].rstrip() + sp_marker, True


def _water_fill_caps(lengths: Sequence[int], max_total_chars: int) -> list[int]:
    caps = [0] * len(lengths)
    if not lengths or max_total_chars <= 0:
        return caps
    if sum(lengths) <= max_total_chars:
        return list(lengths)
    order = sorted(range(len(lengths)), key=lambda i: lengths[i])
    remaining_budget = max_total_chars
    remaining_count = len(order)
    k = 0
    while k < len(order):
        idx = order[k]
        fair_share = remaining_budget // remaining_count
        if lengths[idx] <= fair_share:
            caps[idx] = lengths[idx]
            remaining_budget -= lengths[idx]
            remaining_count -= 1
            k += 1
        else:
            break
    if remaining_count > 0:
        base, extra = divmod(remaining_budget, remaining_count)
        while k < len(order):
            idx = order[k]
            caps[idx] = base + (1 if extra > 0 else 0)
            if extra > 0:
                extra -= 1
            k += 1
    return caps


def pack_evidence_budget(
    sections: Sequence[FetchedSection],
    graphics: Sequence[FetchedGraphic],
    *,
    max_total_chars: int = DEFAULT_MAX_EVIDENCE_CHARS,
    max_sections: int = 12,
    max_tables: int = 6,
) -> tuple[list[FetchedSection], list[FetchedGraphic], EvidenceBudgetStats]:
    """Pack Stage 2 evidence under `max_total_chars` via equal max-min fair (water-filling) allocation."""
    has_real_sections = any(
        not (s.content_snippet or "").strip().startswith(SUBSUMED_MARKER)
        for s in sections
    )
    dropped_stubs = 0
    candidate_secs: list[FetchedSection] = []
    for s in sections:
        if has_real_sections and (s.content_snippet or "").strip().startswith(SUBSUMED_MARKER):
            dropped_stubs += 1
            continue
        candidate_secs.append(s)

    keep_secs = candidate_secs[:max_sections]
    keep_tbls = list(graphics)[:max_tables]

    sec_texts = [(s.content_snippet or "").strip() for s in keep_secs]
    tbl_texts = [(g.markdown or "").strip() for g in keep_tbls]
    caps = _water_fill_caps([len(t) for t in sec_texts] + [len(t) for t in tbl_texts], max_total_chars)

    trimmed_secs = 0
    trimmed_tbls = 0
    out_secs: list[FetchedSection] = []
    out_tbls: list[FetchedGraphic] = []
    used_chars = 0

    for i, sec in enumerate(keep_secs):
        snippet, was_trimmed = _trim_at_boundary(sec_texts[i], caps[i])
        if was_trimmed:
            trimmed_secs += 1
        out_secs.append(sec.model_copy(update={"content_snippet": snippet}))
        used_chars += len(snippet)

    sec_count = len(keep_secs)
    for i, gfx in enumerate(keep_tbls):
        md, was_trimmed = _trim_at_boundary(tbl_texts[i], caps[sec_count + i])
        if was_trimmed:
            trimmed_tbls += 1
        out_tbls.append(gfx.model_copy(update={"markdown": md}))
        used_chars += len(md)

    stats = EvidenceBudgetStats(
        sections_in=len(sections),
        sections_out=len(out_secs),
        sections_trimmed=trimmed_secs,
        tables_in=len(graphics),
        tables_out=len(out_tbls),
        tables_trimmed=trimmed_tbls,
        total_chars=used_chars,
        dropped_stubs=dropped_stubs,
    )
    return out_secs, out_tbls, stats


class RatePacer:
    """Thread-safe minimum-interval call pacer for low-RPM APIs (e.g., Google 5 RPM)."""

    def __init__(self, min_interval_s: float = 0.0) -> None:
        self.min_interval_s = max(0.0, float(min_interval_s))
        self._lock = threading.Lock()
        self._last_call_ts: float = 0.0

    def wait(self) -> float:
        if self.min_interval_s <= 0.0:
            return 0.0
        slept = 0.0
        with self._lock:
            now = time.monotonic()
            if self._last_call_ts > 0.0:
                delta = now - self._last_call_ts
                if delta < self.min_interval_s:
                    slept = self.min_interval_s - delta
                    time.sleep(slept)
            self._last_call_ts = time.monotonic()
        return slept


_TRANSIENT_MARKERS = (
    "server disconnected",
    "remoteprotocolerror",
    "connection reset",
    "connection aborted",
    "temporarily unavailable",
    "service unavailable",
    "resource_exhausted",
    "rate limit",
    "too many requests",
    "bad gateway",
    "gateway timeout",
    "internal server error",
    "timed out",
    "timeout",
    "readerror",
)
_TRANSIENT_HTTP_STATUS_RE = re.compile(
    r"(?i)(?:(?:http|status|code|error|returned|response)[^\n\d]{0,12}\b(?:429|500|502|503|504)\b|\b(?:429|500|502|503|504)\s+(?:too many requests|internal server error|bad gateway|service unavailable|gateway timeout)\b)"
)


def _is_transient_error(exc: BaseException) -> bool:
    name = type(exc).__name__.lower()
    if any(k in name for k in ("timeout", "connection", "remoteprotocol", "readerror")):
        return True
    msg = str(exc).lower()
    return any(m in msg for m in _TRANSIENT_MARKERS) or bool(_TRANSIENT_HTTP_STATUS_RE.search(msg))


def invoke_llm_resilient(
    llm: Any,
    messages: list[Any],
    *,
    config: Optional[dict[str, Any]] = None,
    pacer: Optional[RatePacer] = None,
    max_retries: int = 2,
    backoff_s: float = 4.0,
    label: str = "LLM",
    on_retry: Optional[Callable[[int, float, BaseException], None]] = None,
) -> Any:
    """Invoke a LangChain chat model with optional RPM pacing and transient-error retry."""
    cfg = config or {}
    attempts = max(1, max_retries + 1)
    last_exc: Optional[BaseException] = None
    for attempt in range(attempts):
        if pacer is not None:
            pacer.wait()
        try:
            return llm.invoke(messages, config=cfg)
        except BaseException as exc:
            last_exc = exc
            if attempt + 1 >= attempts or not _is_transient_error(exc):
                raise
            delay = backoff_s * (2 ** attempt)
            if on_retry is not None:
                on_retry(attempt + 1, delay, exc)
            time.sleep(delay)
    assert last_exc is not None
    raise last_exc
