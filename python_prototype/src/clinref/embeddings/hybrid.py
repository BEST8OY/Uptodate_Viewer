"""Local EmbeddingGemma 2 hybrid retrieval & pre-Stage-1 prefetch for Python prototype.

Mirrors Kotlin's `EmbeddingDao`, `HybridSearchRanker`, `SemanticRetrievalService`,
and `ClinicalOrchestrator.preRunLocalHybridPrefetch` using the locked Milestone 3
full-corpus parameters (`docs/embeddinggemma-m3-decision-memo.md`) and Milestone 5/6
zero-regex triage contract.

Invariants:
- Read-only SQLite access to `clinref_embeddings.db` (fails open if missing/stale).
- Schema version must equal `EMBEDDING_SCHEMA_VERSION` (1).
- Effective tier is derived from actual row counts (not `embedding_meta.tier`, which
  can read `'core'` on merged shards).
- `kind = 4` (`graphic_algorithm`) is STRICTLY UI-only and never loaded or returned.
- Single cached `task: search result` `768-d` query vector per query, sliced in-memory
  to `256-d` MRL for topics and `kind = 1` sections.
- Zero hardcoded English negation or multi-entity word/regex lists.
"""

from __future__ import annotations

import json
import re
import sqlite3
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

import clinref.embeddings.core as embeddings
from clinref.agent.planner import DEFAULT_MAX_INLINE_TABLES

DEFAULT_EMBEDDINGS_DB = embeddings.PROJECT_ROOT / "clinref_embeddings.db"

KIND_SECTION = 1
KIND_TABLE = 2
KIND_CALC = 3
# KIND_UI_MEDIA = 4 is intentionally absent — strictly UI-only.

# Pure UpToDate DB metadata constants (zero English user-query regexes).
PATIENT_HANDOUT_SUBTYPES = frozenset({
    "medical_basics",
    "medical_patient",
    "drug_patient",
    "calc_patient",
})
DRUG_SUBTYPES = frozenset({
    "drug_general",
    "drug_pediatric",
    "drug_international",
    "drug_patient",
})
OOD_EARLY_EXIT_THRESHOLD = 0.72
M1_SECTION_SCORE_CAP = 0.80
M1_TABLE_SCORE_BOOST = 0.03
DRUG_DUP_JACCARD_THRESHOLD = 0.90
_PARENT_LEAD_IN_PREFIX_RE = re.compile(
    r"(?m)^(?:\[Parent context — [^\]]+\]:(?:\n(?!\n).*)*|\[Parent section: [^\]]+\])(?:\n{1,2}|$)"
)
_WORD_TOKEN_RE = re.compile(r"[a-z0-9]+")
_PATIENT_HANDOUT_TITLE_SUFFIXES = (
    "(the basics)",
    "(beyond the basics)",
    "patient drug information",
)


def _is_patient_handout_title(title: str) -> bool:
    lower = (title or "").strip().lower()
    return any(lower.endswith(s) or s in lower for s in _PATIENT_HANDOUT_TITLE_SUFFIXES)


def _subtype_allowed(subtype: str, scope: str, *, allow_handouts: bool = False) -> bool:
    sub = (subtype or "").strip().lower()
    if not allow_handouts and sub in PATIENT_HANDOUT_SUBTYPES:
        return False
    if scope == "medical" and sub in DRUG_SUBTYPES:
        return False
    return True


@dataclass(frozen=True)
class HybridFusionConfig:
    """Calibrated M3 fusion weights and low-confidence threshold."""

    w_sem: float = 1.0
    w_lex: float = 0.15
    pin_exact: bool = True
    pin_count: int = 2
    topic_candidate_pool: int = 80
    lexical_pool: int = 50
    tier2_shortlist_size: int = 30
    tier2_blend_weight: float = 0.25
    low_confidence_threshold: float = 0.76


@dataclass(frozen=True)
class VectorHit:
    id: str
    score: float
    topic_id: str = ""
    section_id: Optional[str] = None
    title: str = ""
    heading: str = ""
    kind: int = 0
    subtype: str = ""


@dataclass
class PlannedCandidateSection:
    key: str
    topic_id: str
    topic_title: str
    topic_subtype: str
    section_id: str
    heading: str
    excerpt: str
    score: float
    query_origin: str
    full_markdown: str = ""
    raw_obj: Any = None
    res_json: str = ""
    ok: bool = False


@dataclass
class PlannedCandidateTable:
    key: str
    graphic_id: str
    title: str
    parent_topic_id: str
    excerpt: str
    score: float
    query_origin: str
    from_m1: bool = False
    full_markdown: str = ""
    raw_obj: Any = None
    res_json: str = ""
    ok: bool = False


@dataclass
class PlannedCandidatePool:
    sections: list[PlannedCandidateSection]
    tables: list[PlannedCandidateTable]
    topics: list[dict[str, Any]]
    search_records: list[tuple[str, dict[str, Any], str]]
    telemetry: dict[str, Any]


@dataclass(frozen=True)
class HybridTopicRanking:
    ranked_ids: list[str]
    scores_by_id: dict[str, float]
    max_semantic_sim: float
    is_low_confidence: bool


@dataclass
class LocalHybridOutcome:
    ranked_topic_ids: list[str]
    topic_hits_by_id: dict[str, VectorHit]
    top_sections: list[VectorHit]
    top_tables: list[VectorHit]
    is_low_confidence: bool
    max_topic_sim: float


@dataclass(frozen=True)
class EmbeddingIndexStatus:
    db_path: str
    schema_version: int
    topic_count: int
    section_count: int
    table_count: int
    calc_count: int
    ui_media_count: int
    topic_dim: int
    table_dim: int
    effective_tier: str

    @property
    def has_tier1(self) -> bool:
        return (
            self.schema_version == embeddings.EMBEDDING_SCHEMA_VERSION
            and self.topic_count > 0
        )

    @property
    def has_tier2_sections(self) -> bool:
        return (
            self.schema_version == embeddings.EMBEDDING_SCHEMA_VERSION
            and self.section_count > 0
        )


_EXACT_MATCH_TYPES = frozenset({"exact", "normalized"})


def fuse_topics(
    lexical: Sequence[Mapping[str, Any]],
    semantic_topics: Sequence[VectorHit],
    match_type: str,
    semantic_calcs: Sequence[VectorHit] = (),
    config: HybridFusionConfig = HybridFusionConfig(),
) -> HybridTopicRanking:
    """Calibrated M3 linear+rank fusion with exact-match pinning."""
    lex_slice = list(lexical)[: config.lexical_pool]
    sem_slice = list(semantic_topics)[: config.topic_candidate_pool]
    calc_slice = list(semantic_calcs)[:10]

    lex_rank: dict[str, int] = {}
    for idx, item in enumerate(lex_slice):
        tid = str(item.get("id") or "").strip()
        if tid and tid not in lex_rank:
            lex_rank[tid] = idx + 1

    sem_score_by_id: dict[str, float] = {}
    for hit in sem_slice:
        prev = sem_score_by_id.get(hit.topic_id)
        if prev is None or hit.score > prev:
            sem_score_by_id[hit.topic_id] = hit.score
    for hit in calc_slice:
        prev = sem_score_by_id.get(hit.id)
        if prev is None or hit.score > prev:
            sem_score_by_id[hit.id] = hit.score

    max_sem = max((h.score for h in sem_slice), default=0.0)

    pool: list[str] = list(dict.fromkeys([*lex_rank.keys(), *sem_score_by_id.keys()]))
    scores_by_id: dict[str, float] = {}
    for tid in pool:
        s_sem = sem_score_by_id.get(tid, 0.0)
        r_lex = lex_rank.get(tid)
        s_lex = (11.0 / (10.0 + r_lex)) if r_lex is not None else 0.0
        scores_by_id[tid] = config.w_sem * s_sem + config.w_lex * s_lex

    ranked = _apply_exact_pins(
        sorted(pool, key=lambda tid: (-scores_by_id.get(tid, 0.0), tid)),
        lex_slice,
        match_type,
        config,
    )

    return HybridTopicRanking(
        ranked_ids=ranked,
        scores_by_id=scores_by_id,
        max_semantic_sim=max_sem,
        is_low_confidence=max_sem < config.low_confidence_threshold,
    )


def _apply_exact_pins(
    ranked: list[str],
    lexical: Sequence[Mapping[str, Any]],
    match_type: str,
    config: HybridFusionConfig,
) -> list[str]:
    if not config.pin_exact or match_type.lower() not in _EXACT_MATCH_TYPES or not lexical:
        return ranked
    pinned = list(
        dict.fromkeys(
            str(item.get("id") or "").strip()
            for item in lexical
            if str(item.get("id") or "").strip()
        )
    )[: config.pin_count]
    pinned_set = set(pinned)
    return pinned + [tid for tid in ranked if tid not in pinned_set]


def apply_tier2_section_boost(
    tier1: HybridTopicRanking,
    lexical: Sequence[Mapping[str, Any]],
    section_hits: Sequence[VectorHit],
    match_type: str,
    config: HybridFusionConfig = HybridFusionConfig(),
) -> list[str]:
    """Rerank top-`tier2_shortlist_size` topics using their best Tier 2 section score."""
    if not section_hits or not tier1.ranked_ids:
        return list(tier1.ranked_ids)

    shortlist = list(tier1.ranked_ids[: config.tier2_shortlist_size])
    shortlist_set = set(shortlist)
    best_sec_by_topic: dict[str, float] = {}
    for hit in section_hits:
        if hit.topic_id in shortlist_set:
            prev = best_sec_by_topic.get(hit.topic_id)
            if prev is None or hit.score > prev:
                best_sec_by_topic[hit.topic_id] = hit.score
    if not best_sec_by_topic:
        return list(tier1.ranked_ids)

    lex_rank: dict[str, int] = {}
    for idx, item in enumerate(list(lexical)[: config.lexical_pool]):
        tid = str(item.get("id") or "").strip()
        if tid and tid not in lex_rank:
            lex_rank[tid] = idx + 1

    base_score = tier1.scores_by_id
    w_sem_safe = max(config.w_sem, 1e-4)

    def _boosted(tid: str) -> tuple[float, str]:
        t1 = base_score.get(tid, 0.0)
        sec = best_sec_by_topic.get(tid)
        if sec is None:
            return (-t1, tid)
        r_lex = lex_rank.get(tid)
        s_lex = (11.0 / (10.0 + r_lex)) if r_lex is not None else 0.0
        approx_topic_sem = (t1 - config.w_lex * s_lex) / w_sem_safe
        blended_sem = (1.0 - config.tier2_blend_weight) * approx_topic_sem + config.tier2_blend_weight * sec
        return (-(config.w_sem * blended_sem + config.w_lex * s_lex), tid)

    reranked = sorted(shortlist, key=_boosted)
    final_shortlist = _apply_exact_pins(reranked, list(lexical)[: config.lexical_pool], match_type, config)
    seen = set(final_shortlist)
    return final_shortlist + [tid for tid in tier1.ranked_ids if tid not in seen]


_SUBSUMED_MARKER = "(Content included in section ["


def _is_descendant_heading(child_heading: str, parent_heading: str) -> bool:
    """Return True when `child_heading` sits strictly beneath `parent_heading` (`Parent > Child`)."""
    c = (child_heading or "").strip()
    p = (parent_heading or "").strip()
    return bool(c and p and c.startswith(p + " > "))


def _collapse_subsumed_candidates(section_hits: Sequence[VectorHit]) -> list[VectorHit]:
    """Drop child sections whose ancestor is already present in the candidate list (same topic).

    Keeping the higher-level ancestor prevents wasting prefetch slots on `(Content included in
    section [...] above)` stubs while still extracting full prose for both parent and children.
    """
    if len(section_hits) <= 1:
        return list(section_hits)
    # Collect all headings per topic from candidate hits that carry breadcrumb paths.
    by_topic: dict[str, list[VectorHit]] = {}
    for hit in section_hits:
        if hit.topic_id and hit.heading.strip():
            by_topic.setdefault(hit.topic_id, []).append(hit)

    kept: list[VectorHit] = []
    for hit in section_hits:
        siblings = by_topic.get(hit.topic_id)
        if not siblings or not hit.heading.strip():
            kept.append(hit)
            continue
        is_subsumed = any(
            other is not hit
            and other.topic_id == hit.topic_id
            and _is_descendant_heading(hit.heading, other.heading)
            for other in siblings
        )
        if not is_subsumed:
            kept.append(hit)
    return kept


def extract_section_excerpts(
    markdown: str,
    section_ids: Sequence[str],
) -> dict[str, str]:
    """Extract per-section excerpts cleanly from `=== Section: <id> ===` blocks."""
    if not section_ids or not (markdown or "").strip():
        return {}
    if "=== Section: " not in markdown:
        return {section_ids[0]: markdown.strip()} if len(section_ids) == 1 else {}
    out: dict[str, str] = {}
    for sid in section_ids:
        marker = f"=== Section: {sid} ==="
        start = markdown.find(marker)
        if start == -1:
            continue
        text_start = start + len(marker)
        nxt = markdown.find("=== Section: ", text_start)
        block = (markdown[text_start:nxt] if nxt != -1 else markdown[text_start:]).strip()
        if block:
            out[sid] = block
    return out


def _invoke_tool_safe(tool: Any, args: dict[str, Any]) -> tuple[Any, dict[str, Any], str, str, bool]:
    """Invoke a LangChain tool and return `(raw, raw_dict, markdown, res_json, ok)`."""
    try:
        raw = tool.invoke(args)
        res_json = raw.model_dump_json() if hasattr(raw, "model_dump_json") else json.dumps(raw, ensure_ascii=False)
        raw_dict = raw.model_dump() if hasattr(raw, "model_dump") else (raw if isinstance(raw, dict) else {})
        md = str(raw_dict.get("markdown") or "")
        ok = not raw_dict.get("error") and bool(md.strip())
        return raw, raw_dict, md, res_json, ok
    except Exception as exc:
        return None, {}, "", json.dumps({"error": str(exc)}), False


class _LoadedMatrix:
    """In-memory L2-normalized float32 matrix paired with entity metadata."""

    def __init__(
        self,
        matrix: np.ndarray,
        ids: list[str],
        titles: list[str],
        headings: list[str],
        dim: int,
        subtypes: Optional[list[str]] = None,
    ) -> None:
        self.matrix = matrix
        self.ids = ids
        self.titles = titles
        self.headings = headings
        self.dim = dim
        self.subtypes = subtypes if subtypes is not None else [""] * len(ids)
        self.row_indices_by_id: dict[str, list[int]] = {}
        for i, eid in enumerate(ids):
            if eid:
                self.row_indices_by_id.setdefault(eid, []).append(i)


def _dequantize_rows(rows: Sequence[tuple], vec_idx: int, scale_idx: int, dim_idx: int) -> tuple[np.ndarray, int]:
    if not rows:
        return np.zeros((0, 0), dtype=np.float32), 0
    dim = int(rows[0][dim_idx])
    mat = np.empty((len(rows), dim), dtype=np.float32)
    for i, row in enumerate(rows):
        row_dim = int(row[dim_idx])
        if row_dim != dim:
            raise ValueError(f"Mixed dimensions inside same matrix: {row_dim} vs {dim}")
        mat[i] = embeddings.dequantize_int8(row[vec_idx], float(row[scale_idx]), dim)
    return embeddings.normalize_matrix(mat), dim


class LocalHybridRetriever:
    """Read-only EmbeddingGemma 2 Tier 1 + Tier 2 hybrid retriever & pre-Stage-1 prefetcher."""

    def __init__(
        self,
        embeddings_db_path: Path | str = DEFAULT_EMBEDDINGS_DB,
        *,
        runtime: str = "litert",
        threads: int = 8,
        embedder: Any = None,
        config: HybridFusionConfig = HybridFusionConfig(),
        max_seq_len: int = 512,
    ) -> None:
        self.db_path = Path(embeddings_db_path)
        self.runtime = runtime
        self.threads = threads
        self.max_seq_len = max_seq_len
        self.config = config
        self._embedder = embedder
        self._owns_embedder = embedder is None
        self._conn: Optional[sqlite3.Connection] = None
        self.status: Optional[EmbeddingIndexStatus] = None
        self._topics: Optional[_LoadedMatrix] = None
        self._tables: Optional[_LoadedMatrix] = None
        self._calcs: Optional[_LoadedMatrix] = None
        self.load_ms: float = 0.0
        self.disabled_reason: Optional[str] = None
        self._open_and_load()

    @property
    def is_ready(self) -> bool:
        return self.status is not None and self.status.has_tier1 and self.disabled_reason is None

    def _open_and_load(self) -> None:
        if not self.db_path.exists():
            self.disabled_reason = f"Embeddings DB not found: {self.db_path}"
            return
        t0 = time.perf_counter()
        try:
            uri = f"file:{self.db_path.resolve()}?mode=ro"
            conn = sqlite3.connect(uri, uri=True, check_same_thread=False)
            conn.row_factory = sqlite3.Row
            meta = embeddings.read_meta(conn)
            schema_ver = int(meta.get("schema_version", "0") or "0")
            if schema_ver != embeddings.EMBEDDING_SCHEMA_VERSION:
                conn.close()
                self.disabled_reason = (
                    f"Unsupported embedding schema_version={schema_ver} "
                    f"(expected {embeddings.EMBEDDING_SCHEMA_VERSION})"
                )
                return

            topic_rows = conn.execute(
                "SELECT topic_id, topic_subtype, title, dim, scale, vector FROM topic_embeddings"
            ).fetchall()
            table_rows = conn.execute(
                "SELECT entity_id, topic_subtype, topic_title, heading, dim, scale, vector "
                "FROM doc_embeddings WHERE kind = ?",
                (KIND_TABLE,),
            ).fetchall()
            calc_rows = conn.execute(
                "SELECT entity_id, topic_subtype, topic_title, heading, dim, scale, vector "
                "FROM doc_embeddings WHERE kind = ?",
                (KIND_CALC,),
            ).fetchall()
            sec_count = int(
                conn.execute(
                    "SELECT COUNT(*) FROM doc_embeddings WHERE kind = ?",
                    (KIND_SECTION,),
                ).fetchone()[0]
            )
            ui_count = int(
                conn.execute(
                    "SELECT COUNT(*) FROM doc_embeddings WHERE kind = 4"
                ).fetchone()[0]
            )

            t_mat, t_dim = _dequantize_rows(topic_rows, 5, 4, 3)
            tbl_mat, tbl_dim = _dequantize_rows(table_rows, 6, 5, 4)
            c_mat, _ = _dequantize_rows(calc_rows, 6, 5, 4)

            self._topics = _LoadedMatrix(
                matrix=t_mat,
                ids=[str(r[0]) for r in topic_rows],
                titles=[str(r[2]) for r in topic_rows],
                headings=["" for _ in topic_rows],
                dim=t_dim,
                subtypes=[str(r[1] or "") for r in topic_rows],
            )
            self._topic_title_by_id: dict[str, str] = {
                str(r[0]): str(r[2]) for r in topic_rows
            }
            self._topic_subtype_by_id: dict[str, str] = {
                str(r[0]): str(r[1] or "") for r in topic_rows
            }
            self._tables = _LoadedMatrix(
                matrix=tbl_mat,
                ids=[str(r[0]) for r in table_rows],
                titles=[str(r[2]) for r in table_rows],
                headings=[str(r[3]) for r in table_rows],
                dim=tbl_dim,
                subtypes=[str(r[1] or "") for r in table_rows],
            )
            self._calcs = _LoadedMatrix(
                matrix=c_mat,
                ids=[str(r[0]) for r in calc_rows],
                titles=[str(r[2]) for r in calc_rows],
                headings=[str(r[3]) for r in calc_rows],
                dim=int(calc_rows[0][4]) if calc_rows else 0,
                subtypes=[str(r[1] or "") for r in calc_rows],
            )

            if sec_count > 0 and table_rows:
                eff_tier = "full"
            elif topic_rows and table_rows:
                eff_tier = "core"
            else:
                eff_tier = "minimal"

            self.status = EmbeddingIndexStatus(
                db_path=str(self.db_path),
                schema_version=schema_ver,
                topic_count=len(topic_rows),
                section_count=sec_count,
                table_count=len(table_rows),
                calc_count=len(calc_rows),
                ui_media_count=ui_count,
                topic_dim=t_dim,
                table_dim=tbl_dim,
                effective_tier=eff_tier,
            )
            self._conn = conn
            self.load_ms = (time.perf_counter() - t0) * 1000.0
        except Exception as exc:
            self.disabled_reason = f"Failed to load embeddings DB: {exc}"
            if self._conn is not None:
                try:
                    self._conn.close()
                except Exception:
                    pass
                self._conn = None

    def _ensure_embedder(self) -> Any:
        if self._embedder is None:
            self._embedder = embeddings.create_embedder(
                self.runtime,
                threads=self.threads,
                max_seq_len=self.max_seq_len,
            )
        return self._embedder

    def embed_search_vector_768(self, query: str) -> tuple[np.ndarray, float]:
        """Embed a single query with locked `search` task prefix; returns `(vec768, ms)`."""
        t0 = time.perf_counter()
        embedder = self._ensure_embedder()
        formatted = embeddings.format_query(query, task="search")
        vec = embedder.embed_texts([formatted], batch_size=1)[0].astype(np.float32)
        vec = embeddings.normalize_matrix(vec)[0]
        return vec, (time.perf_counter() - t0) * 1000.0

    def _search_matrix_maxpool(
        self,
        loaded: Optional[_LoadedMatrix],
        query_vec: np.ndarray,
        limit: int,
        kind: int,
        *,
        scope: str = "both",
        filter_subtypes: bool = False,
        boost_drug: bool = False,
    ) -> list[VectorHit]:
        if loaded is None or loaded.matrix.shape[0] == 0:
            return []
        q = query_vec
        if q.shape[0] > loaded.dim:
            q = embeddings.truncate_mrl(q, loaded.dim)[0]
        sims = loaded.matrix @ q
        best: dict[str, tuple[float, int]] = {}
        for idx in range(sims.shape[0]):
            sub = loaded.subtypes[idx] if idx < len(loaded.subtypes) else ""
            if filter_subtypes and not _subtype_allowed(sub, scope):
                continue
            eid = loaded.ids[idx]
            score = float(sims[idx])
            if boost_drug and sub in DRUG_SUBTYPES and sub not in PATIENT_HANDOUT_SUBTYPES:
                score += 0.05
            prev = best.get(eid)
            if prev is None or score > prev[0]:
                best[eid] = (score, idx)
        top = sorted(best.items(), key=lambda kv: (-kv[1][0], kv[0]))[:limit]
        return [
            VectorHit(
                id=eid,
                score=score,
                topic_id=eid if kind != KIND_TABLE else "",
                title=loaded.titles[idx],
                heading=loaded.headings[idx],
                kind=kind,
                subtype=loaded.subtypes[idx] if idx < len(loaded.subtypes) else "",
            )
            for eid, (score, idx) in top
        ]

    def _search_sections_for_topics(
        self,
        topic_ids: Sequence[str],
        query_vec: np.ndarray,
        limit: int = 24,
        *,
        intent: str = "general",
        scope: str = "both",
        filter_subtypes: bool = False,
    ) -> list[VectorHit]:
        if not self._conn or not topic_ids:
            return []
        clean_ids = [str(tid).strip() for tid in topic_ids if str(tid).strip()]
        if not clean_ids:
            return []
        placeholders = ",".join("?" for _ in clean_ids)
        rows = self._conn.execute(
            f"SELECT entity_id, section_id, topic_subtype, topic_title, heading, dim, scale, vector "
            f"FROM doc_embeddings WHERE kind = ? AND entity_id IN ({placeholders})",
            [KIND_SECTION, *clean_ids],
        ).fetchall()
        if not rows:
            return []
        dim = int(rows[0][5])
        q = embeddings.truncate_mrl(query_vec, dim)[0] if query_vec.shape[0] > dim else query_vec
        mat = np.empty((len(rows), dim), dtype=np.float32)
        for i, row in enumerate(rows):
            mat[i] = embeddings.dequantize_int8(row[7], float(row[6]), dim)
        mat = embeddings.normalize_matrix(mat)
        sims = mat @ q

        best: dict[tuple[str, str], tuple[float, int]] = {}
        for idx in range(len(rows)):
            sub = str(rows[idx][2] or "")
            if filter_subtypes and not _subtype_allowed(sub, scope):
                continue
            eid = str(rows[idx][0])
            sid = str(rows[idx][1] or "")
            heading = str(rows[idx][4])
            key = (eid, sid)
            score = float(sims[idx])
            prev = best.get(key)
            if prev is None or score > prev[0]:
                best[key] = (score, idx)
        top = sorted(best.items(), key=lambda kv: (-kv[1][0], kv[0]))[:limit]
        return [
            VectorHit(
                id=f"{eid}#{sid}",
                score=score,
                topic_id=eid,
                section_id=sid or None,
                title=str(rows[idx][3]) or self._topic_title_by_id.get(eid, ""),
                heading=str(rows[idx][4]),
                kind=KIND_SECTION,
                subtype=str(rows[idx][2] or ""),
            )
            for (eid, sid), (score, idx) in top
        ]

    def score_tables_by_id(
        self,
        table_ids: Sequence[str],
        query_vec_768: np.ndarray,
    ) -> dict[str, float]:
        """Compute max-pooled `768-d` cosine similarity for specific graphic table IDs (O(1) index)."""
        if self._tables is None or self._tables.matrix.shape[0] == 0 or not table_ids:
            return {}
        q = (
            embeddings.truncate_mrl(query_vec_768, self._tables.dim)[0]
            if query_vec_768.shape[0] > self._tables.dim
            else query_vec_768
        )
        out: dict[str, float] = {}
        for raw_gid in table_ids:
            gid = str(raw_gid).strip()
            if not gid or gid in out:
                continue
            idxs = self._tables.row_indices_by_id.get(gid)
            if not idxs:
                continue
            best = max(float(self._tables.matrix[idx] @ q) for idx in idxs)
            out[gid] = best
        return out

    def rerank_topics_and_sections(
        self,
        lexical: Sequence[Mapping[str, Any]],
        match_type: str,
        query_vec_768: np.ndarray,
    ) -> LocalHybridOutcome:
        if not self.is_ready:
            raise RuntimeError(self.disabled_reason or "LocalHybridRetriever is not ready")

        topic_dim = self._topics.dim if self._topics else 256
        q_topic = (
            embeddings.truncate_mrl(query_vec_768, topic_dim)[0]
            if query_vec_768.shape[0] > topic_dim
            else query_vec_768
        )
        sem_topics = self._search_matrix_maxpool(self._topics, q_topic, self.config.topic_candidate_pool, kind=0)
        sem_calcs = self._search_matrix_maxpool(self._calcs, query_vec_768, 12, kind=KIND_CALC)
        sem_tables = self._search_matrix_maxpool(self._tables, query_vec_768, 16, kind=KIND_TABLE)

        tier1 = fuse_topics(
            lexical=lexical,
            semantic_topics=sem_topics,
            match_type=match_type,
            semantic_calcs=sem_calcs,
            config=self.config,
        )
        shortlist = tier1.ranked_ids[: self.config.tier2_shortlist_size]
        sec_hits = (
            self._search_sections_for_topics(shortlist, q_topic, limit=24)
            if self.status and self.status.has_tier2_sections and shortlist
            else []
        )
        final_topic_ids = apply_tier2_section_boost(
            tier1=tier1,
            lexical=lexical,
            section_hits=sec_hits,
            match_type=match_type,
            config=self.config,
        )

        topic_hits_by_id: dict[str, VectorHit] = {}
        for hit in sem_topics:
            topic_hits_by_id.setdefault(hit.topic_id, hit)
        for hit in sem_calcs:
            topic_hits_by_id.setdefault(hit.id, hit)

        top_sections = _collapse_subsumed_candidates(sec_hits)[:6]
        return LocalHybridOutcome(
            ranked_topic_ids=final_topic_ids,
            topic_hits_by_id=topic_hits_by_id,
            top_sections=top_sections,
            top_tables=sem_tables,
            is_low_confidence=tier1.is_low_confidence,
            max_topic_sim=tier1.max_semantic_sim,
        )

    def search_hybrid_batch(
        self,
        queries: Sequence[Any],
        db: Any = None,
        *,
        intent: str = "general",
        need_calculator: bool = False,
        max_candidate_sections: int = 36,
        max_candidate_tables: int = 16,
        max_sections_per_topic: int = 2,
        excerpt_chars: int = 560,
        allow_deferred_backfill: bool = True,
        strict_table_cap: bool = False,
        tools_mod: Any = None,
    ) -> PlannedCandidatePool:
        """Execute decomposed subqueries via subtype-aware hybrid retrieval & facet-balanced merge.

        Unlike single-vignette `prefetch()`, nothing enters `TurnContext.fetched_sections` or
        `TurnContext.fetched_graphics` here — candidates are materialized with previews for the
        listwise selector and only promoted when selected.
        """
        if not self.is_ready:
            raise RuntimeError(self.disabled_reason or "LocalHybridRetriever is not ready")
        if tools_mod is None:
            import clinref.data.tools as tools_mod  # type: ignore[no-redef]
        active_db = db or tools_mod._db
        if active_db is None:
            raise RuntimeError("ClinRefDatabase is required for search_hybrid_batch")

        t_total = time.perf_counter()
        normalized_queries = _normalize_planned_queries(queries)
        if not normalized_queries:
            return PlannedCandidatePool(sections=[], tables=[], topics=[], search_records=[], telemetry={"total_ms": 0.0})

        embed_ms = 0.0
        lex_ms = 0.0
        rank_ms = 0.0
        filtered_handouts = 0
        filtered_drugs = 0

        topic_dim = self._topics.dim if self._topics else 256
        q_vecs: list[np.ndarray] = []
        per_q_sections: list[list[tuple[str, VectorHit]]] = []
        per_q_tables: list[list[tuple[str, VectorHit, bool]]] = []
        m1_table_meta: dict[str, dict[str, Any]] = {}
        topic_records: list[dict[str, Any]] = []
        seen_topic_ids: set[str] = set()
        search_records: list[tuple[str, dict[str, Any], str]] = []
        per_query_telemetry: list[dict[str, Any]] = []
        calc_candidates: list[tuple[str, VectorHit]] = []

        for q_text, scope, want_tables in normalized_queries:
            q_vec, e_ms = self.embed_search_vector_768(q_text)
            embed_ms += e_ms
            q_vecs.append(q_vec)
            q_topic = embeddings.truncate_mrl(q_vec, topic_dim)[0] if q_vec.shape[0] > topic_dim else q_vec

            # Lexical FTS5 / unidex pool (skip snippets & tables when unneeded; fast on 2-5 word subqueries)
            t_l = time.perf_counter()
            if hasattr(active_db, "search_topics_detailed"):
                try:
                    detailed = active_db.search_topics_detailed(
                        q_text,
                        limit=30,
                        include_snippets=False,
                        include_tables=want_tables,
                    )
                except TypeError:
                    detailed = active_db.search_topics_detailed(q_text, limit=30)
                raw_lex = list(detailed.get("results") or [])
                match_type = str(detailed.get("match_type") or ("exact" if raw_lex else "empty"))
                m1_sections = list(detailed.get("matched_sections") or [])
                m1_tables = list(detailed.get("matched_tables") or [])
            else:
                raw_lex = list(active_db.search_topics(q_text, limit=30) or [])
                match_type = "exact" if raw_lex else "empty"
                m1_sections = []
                m1_tables = []
            lex_ms += (time.perf_counter() - t_l) * 1000.0

            # Filter lexical results by DB-grounded topic_subtype.
            lex_filtered: list[dict[str, Any]] = []
            for item in raw_lex:
                tid = str(item.get("id") or "").strip()
                if not tid:
                    continue
                sub = self._topic_subtype_by_id.get(tid, "")
                if sub in PATIENT_HANDOUT_SUBTYPES:
                    filtered_handouts += 1
                    continue
                if scope == "medical" and sub in DRUG_SUBTYPES:
                    filtered_drugs += 1
                    continue
                lex_filtered.append(item)

            # Semantic recall with subtype gating (never lets patient handouts or unwanted drug monographs in).
            t_r = time.perf_counter()
            sem_topics = self._search_matrix_maxpool(
                self._topics,
                q_topic,
                limit=60,
                kind=0,
                scope=scope,
                filter_subtypes=True,
                boost_drug=(scope == "drug"),
            )
            sem_calcs = (
                self._search_matrix_maxpool(
                    self._calcs,
                    q_vec,
                    limit=6,
                    kind=KIND_CALC,
                    scope=scope,
                    filter_subtypes=True,
                )
                if need_calculator
                else []
            )
            sem_tables = (
                self._search_matrix_maxpool(
                    self._tables,
                    q_vec,
                    limit=12,
                    kind=KIND_TABLE,
                    scope=scope,
                    filter_subtypes=True,
                )
                if want_tables
                else []
            )

            tier1 = fuse_topics(
                lexical=lex_filtered,
                semantic_topics=sem_topics,
                match_type=match_type,
                semantic_calcs=sem_calcs if need_calculator else (),
                config=self.config,
            )
            shortlist = tier1.ranked_ids[:20]
            sec_hits = (
                self._search_sections_for_topics(
                    shortlist,
                    q_topic,
                    limit=24,
                    intent=intent,
                    scope=scope,
                    filter_subtypes=True,
                )
                if self.status and self.status.has_tier2_sections and shortlist
                else []
            )
            final_topic_ids = apply_tier2_section_boost(
                tier1=tier1,
                lexical=lex_filtered,
                section_hits=sec_hits,
                match_type=match_type,
                config=self.config,
            )
            rank_ms += (time.perf_counter() - t_r) * 1000.0

            # Merge direct M1 FTS5 matched sections using raw semantic cosine (capped at 0.80)
            # instead of fused tier1 score (+0.15*s_lex) so M1 cannot displace stronger Tier-2 hits.
            sem_topic_score_by_id: dict[str, float] = {}
            for hit in sem_topics:
                prev = sem_topic_score_by_id.get(hit.topic_id)
                if prev is None or hit.score > prev:
                    sem_topic_score_by_id[hit.topic_id] = hit.score
            merged_secs: list[VectorHit] = list(sec_hits)
            seen_sec_keys = {(h.topic_id, h.section_id or "") for h in merged_secs}
            for m_sec in m1_sections[:10]:
                tid = str(m_sec.get("topicId") or m_sec.get("topic_id") or "").strip()
                sid = str(m_sec.get("sectionId") or m_sec.get("section_id") or "").strip()
                if not tid or not sid or (tid, sid) in seen_sec_keys:
                    continue
                sub = str(m_sec.get("topicSubtype") or self._topic_subtype_by_id.get(tid, ""))
                if not _subtype_allowed(sub, scope):
                    continue
                heading = str(m_sec.get("heading") or "")
                ttitle = str(m_sec.get("topicTitle") or m_sec.get("topic_title") or self._topic_title_by_id.get(tid, tid))
                base_sc = min(M1_SECTION_SCORE_CAP, sem_topic_score_by_id.get(tid, 0.65))
                merged_secs.append(
                    VectorHit(
                        id=f"{tid}#{sid}",
                        score=base_sc,
                        topic_id=tid,
                        section_id=sid,
                        title=ttitle,
                        heading=heading,
                        kind=KIND_SECTION,
                        subtype=sub,
                    )
                )
                seen_sec_keys.add((tid, sid))
            merged_secs.sort(key=lambda h: (-h.score, h.id))
            merged_secs = _collapse_subsumed_candidates(merged_secs)

            # Optional calculator full-body candidate (prioritize calc_* over narrative_labi in kind=3).
            if need_calculator:
                prioritized_calcs = sorted(
                    sem_calcs,
                    key=lambda h: (0 if h.subtype.startswith("calc_") else 1, -h.score, h.id),
                )
                for chit in prioritized_calcs[:3]:
                    if chit.score >= 0.76:
                        calc_candidates.append((q_text, VectorHit(
                            id=f"{chit.id}#FULL",
                            score=chit.score + 0.05,
                            topic_id=chit.id,
                            section_id="FULL",
                            title=chit.title,
                            heading="Full Calculator",
                            kind=KIND_CALC,
                            subtype=chit.subtype,
                        )))

            # Collect M1 linked tables so we can score them against MAX across all subqueries.
            q_tbl_hits: list[tuple[str, VectorHit, bool]] = []
            for th in sem_tables:
                q_tbl_hits.append((q_text, th, False))
            if want_tables:
                for mt in m1_tables[:8]:
                    gid = str(mt.get("graphicId") or mt.get("graphic_id") or "").strip()
                    if not gid:
                        continue
                    prev = m1_table_meta.get(gid)
                    is_exact_tbl = match_type.lower() in _EXACT_MATCH_TYPES
                    if prev is None:
                        m1_table_meta[gid] = {
                            "graphic_id": gid,
                            "title": str(mt.get("title") or f"Table {gid}"),
                            "parent_topic_id": str(mt.get("parentTopicId") or mt.get("parent_topic_id") or ""),
                            "query_origin": q_text,
                            "exact": is_exact_tbl,
                        }
                    elif is_exact_tbl:
                        prev["exact"] = True

            # Record compact search payload for TurnContext topic_titles/graphic_titles attribution.
            top_items: list[dict[str, Any]] = []
            lex_title_by_id = {str(r.get("id")): str(r.get("title") or "") for r in lex_filtered if r.get("id")}
            for tid in final_topic_ids[:8]:
                title = lex_title_by_id.get(tid) or self._topic_title_by_id.get(tid, "")
                if not title and hasattr(active_db, "get_topic_title"):
                    title = str(active_db.get_topic_title(tid) or "")
                if title:
                    rec = {"id": tid, "title": title, "type": tools_mod.infer_topic_type(title)}
                    top_items.append(rec)
                    if tid not in seen_topic_ids:
                        seen_topic_ids.add(tid)
                        topic_records.append(rec)
            search_records.append((
                q_text,
                {
                    "query": q_text,
                    "results": top_items,
                    "matchType": match_type,
                    "matchedSections": m1_sections[:6],
                    "matchedTables": m1_tables[:6],
                },
                json.dumps({"query": q_text, "results": top_items, "matchType": match_type}, ensure_ascii=False),
            ))

            per_q_sections.append([(q_text, h) for h in merged_secs])
            per_q_tables.append(q_tbl_hits)
            per_query_telemetry.append({
                "q": q_text,
                "scope": scope,
                "match_type": match_type,
                "embed_ms": round(e_ms, 1),
                "max_topic_sim": round(tier1.max_semantic_sim, 4),
                "top_topics": [f"{x['id']}:{x['title'][:45]}" for x in top_items[:3]],
                "section_hits": len(merged_secs),
                "m1_tables": len(m1_tables),
            })

        # Stage 1 OOD early-exit: short-circuit before decompressing any topic/table assets
        # when ALL planned subqueries sit below 0.72 and none had an exact/normalized match.
        if per_query_telemetry and all(
            float(pq_t.get("max_topic_sim") or 0.0) < OOD_EARLY_EXIT_THRESHOLD
            and str(pq_t.get("match_type") or "").lower() not in _EXACT_MATCH_TYPES
            for pq_t in per_query_telemetry
        ):
            total_ms = (time.perf_counter() - t_total) * 1000.0
            return PlannedCandidatePool(
                sections=[],
                tables=[],
                topics=topic_records,
                search_records=search_records,
                telemetry={
                    "mode": "hybrid",
                    "embed_ms": round(embed_ms, 1),
                    "lex_ms": round(lex_ms, 1),
                    "rank_ms": round(rank_ms, 1),
                    "fetch_ms": 0.0,
                    "total_ms": round(total_ms, 1),
                    "filtered_handouts": filtered_handouts,
                    "filtered_drugs": filtered_drugs,
                    "candidate_sections": 0,
                    "candidate_tables": 0,
                    "is_low_confidence_ood": True,
                    "per_query": per_query_telemetry,
                },
            )

        # Score every M1 table against MAX cosine across ALL decomposed subqueries!
        m1_scores: dict[str, float] = {}
        if m1_table_meta and q_vecs:
            m1_ids = list(m1_table_meta.keys())
            for q_vec in q_vecs:
                sc_map = self.score_tables_by_id(m1_ids, q_vec)
                for gid, sc in sc_map.items():
                    if gid not in m1_scores or sc > m1_scores[gid]:
                        m1_scores[gid] = sc
        m1_tbl_candidates: list[tuple[str, VectorHit, bool]] = []
        floor = 0.68
        for gid, meta in m1_table_meta.items():
            sc = m1_scores.get(gid, 0.0)
            if meta["exact"] or sc >= floor:
                m1_tbl_candidates.append((
                    meta["query_origin"],
                    VectorHit(
                        id=gid,
                        score=max(sc, 0.72 if meta["exact"] else sc),
                        topic_id=meta["parent_topic_id"],
                        title=meta["title"],
                        heading=meta["title"],
                        kind=KIND_TABLE,
                    ),
                    True,
                ))
        m1_tbl_candidates.sort(key=lambda item: (-item[1].score, item[1].id))

        # Round-robin across subqueries for facet-balanced deduped section/table pools.
        chosen_sec_hits = _round_robin_sections(
            calc_candidates,
            per_q_sections,
            max_total=max_candidate_sections,
            max_per_topic=max_sections_per_topic,
            allow_deferred_backfill=allow_deferred_backfill,
        )
        chosen_tbl_hits = _round_robin_tables(
            m1_tbl_candidates,
            per_q_tables,
            max_total=max_candidate_tables,
        )

        t_f = time.perf_counter()
        want_tables_by_query: dict[str, bool] = {}
        for q_text, _, wt in normalized_queries:
            want_tables_by_query[q_text] = want_tables_by_query.get(q_text, False) or wt
        want_inline_tables = any(wt for _, _, wt in normalized_queries)
        allow_drugs = any(sc != "medical" for _, sc, _ in normalized_queries)
        sections, tables, enrich_stats = _materialize_candidates(
            chosen_sec_hits,
            chosen_tbl_hits,
            tools_mod=tools_mod,
            topic_title_by_id=self._topic_title_by_id,
            topic_subtype_by_id=self._topic_subtype_by_id,
            m1_parent_by_gid={gid: meta["parent_topic_id"] for gid, meta in m1_table_meta.items()},
            excerpt_chars=excerpt_chars,
            want_inline_tables=want_inline_tables,
            want_tables_by_query=want_tables_by_query,
            allow_drugs=allow_drugs,
            need_calculator=need_calculator,
            max_total_tables=max_candidate_tables if strict_table_cap else None,
        )
        fetch_ms = (time.perf_counter() - t_f) * 1000.0
        total_ms = (time.perf_counter() - t_total) * 1000.0

        return PlannedCandidatePool(
            sections=sections,
            tables=tables,
            topics=topic_records,
            search_records=search_records,
            telemetry={
                "mode": "hybrid",
                "embed_ms": round(embed_ms, 1),
                "lex_ms": round(lex_ms, 1),
                "rank_ms": round(rank_ms, 1),
                "fetch_ms": round(fetch_ms, 1),
                "total_ms": round(total_ms, 1),
                "filtered_handouts": filtered_handouts,
                "filtered_drugs": filtered_drugs,
                "candidate_sections": len(sections),
                "candidate_tables": len(tables),
                **enrich_stats,
                "per_query": per_query_telemetry,
            },
        )

    def close(self) -> None:
        if self._conn is not None:
            try:
                self._conn.close()
            except Exception:
                pass
            self._conn = None
        if self._owns_embedder and self._embedder is not None:
            try:
                self._embedder.close()
            except Exception:
                pass
            self._embedder = None


def _normalize_planned_queries(queries: Sequence[Any]) -> list[tuple[str, str, bool]]:
    """Accept `PlannedQuery`, dict, or raw str; return `[(q, scope, want_tables)]`."""
    out: list[tuple[str, str, bool]] = []
    seen: set[tuple[str, str]] = set()
    for item in queries:
        if isinstance(item, str):
            q, scope, want_tables = item.strip(), "both", True
        elif isinstance(item, Mapping):
            q = str(item.get("q") or item.get("query") or "").strip()
            scope = str(item.get("scope") or "both").strip().lower()
            want_tables = bool(item.get("want_tables", item.get("wantTables", True)))
        else:
            q = str(getattr(item, "q", "") or "").strip()
            scope = str(getattr(item, "scope", "both") or "both").strip().lower()
            want_tables = bool(getattr(item, "want_tables", True))
        if not q:
            continue
        if scope not in ("medical", "drug", "both"):
            scope = "both"
        key = (q.lower(), scope)
        if key in seen:
            continue
        seen.add(key)
        out.append((q, scope, want_tables))
    return out


def _round_robin_sections(
    priority_hits: Sequence[tuple[str, VectorHit]],
    per_query_hits: Sequence[Sequence[tuple[str, VectorHit]]],
    *,
    max_total: int,
    max_per_topic: int,
    allow_deferred_backfill: bool = True,
) -> list[tuple[str, VectorHit]]:
    """Merge section candidates round-robin across subqueries with per-topic cap & backfill."""
    selected: list[tuple[str, VectorHit]] = []
    seen_keys: set[tuple[str, str]] = set()
    count_by_topic: dict[str, int] = {}
    deferred: list[tuple[str, VectorHit]] = []

    def _try_add(q_origin: str, hit: VectorHit) -> bool:
        if len(selected) >= max_total:
            return False
        sid = (hit.section_id or "").strip()
        key = (hit.topic_id, sid)
        if not hit.topic_id or not sid or key in seen_keys:
            return False
        used = count_by_topic.get(hit.topic_id, 0)
        if used < max(1, max_per_topic):
            selected.append((q_origin, hit))
            seen_keys.add(key)
            count_by_topic[hit.topic_id] = used + 1
            return True
        deferred.append((q_origin, hit))
        return False

    for q_origin, hit in priority_hits:
        _try_add(q_origin, hit)

    if per_query_hits:
        max_len = max((len(lst) for lst in per_query_hits), default=0)
        for depth in range(max_len):
            if len(selected) >= max_total:
                break
            for lst in per_query_hits:
                if len(selected) >= max_total:
                    break
                if depth < len(lst):
                    _try_add(lst[depth][0], lst[depth][1])

    if allow_deferred_backfill and len(selected) < max_total and deferred:
        for q_origin, hit in deferred:
            if len(selected) >= max_total:
                break
            key = (hit.topic_id, (hit.section_id or "").strip())
            if key not in seen_keys:
                selected.append((q_origin, hit))
                seen_keys.add(key)
    return selected


def _round_robin_tables(
    priority_m1: Sequence[tuple[str, VectorHit, bool]],
    per_query_tables: Sequence[Sequence[tuple[str, VectorHit, bool]]],
    *,
    max_total: int,
) -> list[tuple[str, VectorHit, bool]]:
    """Merge M1-verified tables with round-robin semantic hits via score-sorted merge (M1 + 0.03 boost)."""
    if max_total <= 0:
        return []
    best_by_gid: dict[str, tuple[float, tuple[str, VectorHit, bool]]] = {}

    def _consider(item: tuple[str, VectorHit, bool], boost: float) -> None:
        gid = item[1].id.strip()
        if not gid:
            return
        eff = min(1.0, float(item[1].score) + boost)
        prev = best_by_gid.get(gid)
        if prev is None or eff > prev[0] or (eff == prev[0] and item[2] and not prev[1][2]):
            best_by_gid[gid] = (eff, item)

    sem_cap = max_total * 2
    sem_added = 0
    if per_query_tables:
        max_len = max((len(lst) for lst in per_query_tables), default=0)
        for depth in range(max_len):
            if sem_added >= sem_cap:
                break
            for lst in per_query_tables:
                if sem_added >= sem_cap:
                    break
                if depth < len(lst) and lst[depth][1].id.strip():
                    _consider(lst[depth], 0.0)
                    sem_added += 1

    for item in priority_m1:
        _consider(item, M1_TABLE_SCORE_BOOST)

    ranked = sorted(
        best_by_gid.values(),
        key=lambda entry: (-entry[0], 0 if entry[1][2] else 1, entry[1][1].id),
    )
    return [item for _, item in ranked[:max_total]]


def _compact_preview(text: str, limit: int) -> str:
    clean = " ".join((text or "").split()).strip()
    if len(clean) <= limit:
        return clean
    return clean[: max(0, limit - 3)].rstrip() + "..."


def _compact_section_preview(text: str, limit: int) -> str:
    """Strip leading [Parent context — ...] / [Parent section: ...] blocks before slicing preview."""
    trimmed = (text or "").strip()
    if "[Parent " not in trimmed:
        return _compact_preview(trimmed, limit)
    cursor = 0
    for match in _PARENT_LEAD_IN_PREFIX_RE.finditer(trimmed):
        if match.start() <= cursor + 1:
            cursor = match.end()
        else:
            break
    body_only = trimmed[cursor:].strip() if (0 < cursor < len(trimmed)) else trimmed
    return _compact_preview(body_only or trimmed, limit)


def _compact_table_preview(markdown: str, limit: int) -> str:
    """Strip duplicate header; on truncation emit head (~72%) + ' ... ' + tail (~28%) for footnotes."""
    trimmed = (markdown or "").strip()
    if trimmed.startswith("### Graphic Table:"):
        trimmed = trimmed.split("\n", 1)[1].lstrip() if "\n" in trimmed else ""
    clean = " ".join(trimmed.split()).strip()
    if len(clean) <= limit:
        return clean
    sep = " ... "
    if limit <= len(sep) + 20:
        return clean[:limit]
    usable = limit - len(sep)
    head_len = max(1, int(usable * 0.72))
    tail_len = max(1, usable - head_len)
    return clean[:head_len].rstrip() + sep + clean[-tail_len:].lstrip()


def _deduplicate_drug_monograph_sections(
    sections: list[PlannedCandidateSection],
) -> list[PlannedCandidateSection]:
    """Deduplicate drug_general vs drug_pediatric sections sharing an F-ID when text Jaccard >= 0.90."""
    if len(sections) <= 1:
        return sections
    kept: list[PlannedCandidateSection] = []
    kept_norms: list[str] = []
    kept_tokens: list[Optional[set[str]]] = []
    idx_by_sid: dict[str, list[int]] = {}

    def _norm(text: str) -> str:
        return " ".join((text or "").lower().split()).strip()

    def _toks(text_norm: str) -> set[str]:
        return set(_WORD_TOKEN_RE.findall(text_norm))

    def _is_pair(a: str, b: str) -> bool:
        al, bl = a.lower(), b.lower()
        return (al == "drug_general" and bl == "drug_pediatric") or (
            al == "drug_pediatric" and bl == "drug_general"
        )

    for cand in sections:
        sid = (cand.section_id or "").strip()
        sub = (cand.topic_subtype or "").lower()
        if not sid or sid.upper() == "FULL" or sub not in ("drug_general", "drug_pediatric"):
            kept.append(cand)
            kept_norms.append("")
            kept_tokens.append(None)
            continue
        slots = idx_by_sid.get(sid)
        cand_norm = _norm(cand.full_markdown)
        cand_tok: Optional[set[str]] = None
        dup_slot: Optional[int] = None
        if slots:
            for slot in slots:
                prev = kept[slot]
                if prev.topic_id == cand.topic_id or not _is_pair(prev.topic_subtype, cand.topic_subtype):
                    continue
                pn = kept_norms[slot]
                if pn == cand_norm:
                    dup_slot = slot
                    break
                max_len = max(len(pn), len(cand_norm))
                if max_len == 0:
                    dup_slot = slot
                    break
                if min(len(pn), len(cand_norm)) / max_len < 0.80:
                    continue
                pt = kept_tokens[slot]
                if pt is None:
                    pt = _toks(pn)
                    kept_tokens[slot] = pt
                if cand_tok is None:
                    cand_tok = _toks(cand_norm)
                if pt and cand_tok:
                    union = len(pt | cand_tok)
                    if union > 0 and len(pt & cand_tok) / union >= DRUG_DUP_JACCARD_THRESHOLD:
                        dup_slot = slot
                        break
        if dup_slot is None:
            slot = len(kept)
            kept.append(cand)
            kept_norms.append(cand_norm)
            kept_tokens.append(cand_tok)
            idx_by_sid.setdefault(sid, []).append(slot)
        else:
            prev = kept[dup_slot]
            replace = cand.score > prev.score or (
                cand.score == prev.score
                and sub == "drug_general"
                and prev.topic_subtype.lower() == "drug_pediatric"
            )
            if replace:
                kept[dup_slot] = cand
                kept_norms[dup_slot] = cand_norm
                kept_tokens[dup_slot] = cand_tok

    for idx, sec in enumerate(kept, start=1):
        sec.key = f"S{idx}"
    return kept


_RELATED_MEDICAL_SUBTYPES = frozenset({"medical_review", "medical_society_guidelines"})
_RELATED_DRUG_SUBTYPES = frozenset({"drug_general", "drug_pediatric"})


def _materialize_candidates(
    chosen_secs: Sequence[tuple[str, VectorHit]],
    chosen_tbls: Sequence[tuple[str, VectorHit, bool]],
    *,
    tools_mod: Any,
    topic_title_by_id: Mapping[str, str],
    topic_subtype_by_id: Mapping[str, str],
    m1_parent_by_gid: Mapping[str, str],
    excerpt_chars: int = 560,
    want_inline_tables: bool = True,
    want_tables_by_query: Optional[Mapping[str, bool]] = None,
    allow_drugs: bool = True,
    need_calculator: bool = False,
    max_inline_tables: int = DEFAULT_MAX_INLINE_TABLES,
    max_linked_calcs: int = 2,
    max_total_tables: Optional[int] = None,
) -> tuple[list[PlannedCandidateSection], list[PlannedCandidateTable], dict[str, int]]:
    """Fetch section/table markdown once per unique entity and apply zero-rebuild DB hints:
    - Inline `graphic_table` backfill/boost from kept sections (`#3`).
    - Allowlisted `relatedTopics` consensus boost on already-retrieved candidates (`#2`).
    - Linked `relatedCalculators` backfill when `need_calculator=True` (`#5`).
    """
    # Batch section IDs by topic so each topic triggers a single SQLite read.
    sids_by_topic: dict[str, list[str]] = {}
    for _, hit in chosen_secs:
        sid = (hit.section_id or "").strip()
        if not hit.topic_id or not sid:
            continue
        lst = sids_by_topic.setdefault(hit.topic_id, [])
        if sid not in lst:
            lst.append(sid)

    topic_payloads: dict[str, tuple[Any, dict[str, Any], str, str, bool]] = {}
    calc_full_payloads: dict[str, tuple[Any, dict[str, Any], str, str, bool]] = {}
    for tid, sids in sids_by_topic.items():
        has_full = any(s.upper() == "FULL" for s in sids)
        non_full = [s for s in sids if s.upper() != "FULL"]
        if has_full:
            raw, raw_dict, md, res_json, ok = _invoke_tool_safe(
                tools_mod.get_topic_overview,
                {"topic_id": tid},
            )
            calc_full_payloads[tid] = (raw, raw_dict, md, res_json, ok)
        if non_full:
            raw, raw_dict, md, res_json, ok = _invoke_tool_safe(
                tools_mod.get_topic_sections_text,
                {"topic_id": tid, "section_ids": non_full},
            )
            topic_payloads[tid] = (raw, raw_dict, md, res_json, ok)

    # Accumulate non-serialized hints from the already-decompressed topic payloads.
    allowed_rel_subtypes = (
        _RELATED_MEDICAL_SUBTYPES | _RELATED_DRUG_SUBTYPES if allow_drugs else _RELATED_MEDICAL_SUBTYPES
    )
    related_sources_by_dst: dict[str, set[str]] = {}
    linked_calc_ids: list[str] = []
    seen_calc_ids: set[str] = set()
    for src_tid, (raw, _, _, _, ok) in topic_payloads.items():
        if not ok or raw is None:
            continue
        for rel in getattr(raw, "_related_topics", ()) or ():
            dst_tid = str(rel.get("id") or "").strip()
            dst_sub = str(rel.get("subtype") or "").strip()
            if dst_tid and dst_tid != src_tid and (not dst_sub or dst_sub in allowed_rel_subtypes):
                related_sources_by_dst.setdefault(dst_tid, set()).add(src_tid)
        if need_calculator:
            for cid in getattr(raw, "_related_calc_ids", ()) or ():
                if cid and cid not in sids_by_topic and cid not in seen_calc_ids:
                    seen_calc_ids.add(cid)
                    linked_calc_ids.append(cid)

    out_secs: list[PlannedCandidateSection] = []
    inline_tbl_cite: dict[str, tuple[float, str, str]] = {}  # gid -> (best_sec_score, parent_tid, query_origin)
    inline_tbl_citers: dict[str, set[str]] = {}
    idx_s = 1
    boosted_topics: set[str] = set()
    for q_origin, hit in chosen_secs:
        sid = (hit.section_id or "").strip()
        is_full = sid.upper() == "FULL"
        payload = calc_full_payloads.get(hit.topic_id) if is_full else topic_payloads.get(hit.topic_id)
        if not payload:
            continue
        raw, raw_dict, md, res_json, ok = payload
        if not ok:
            continue
        if is_full:
            excerpt = md
        else:
            non_full = [s for s in sids_by_topic.get(hit.topic_id, [sid]) if s.upper() != "FULL"] or [sid]
            excerpt = extract_section_excerpts(md, non_full).get(sid, "")
        if not excerpt.strip() or excerpt.strip().startswith(_SUBSUMED_MARKER):
            continue
        sec_titles = dict(raw_dict.get("sectionTitles") or raw_dict.get("section_titles") or {})
        ttitle = str(
            raw_dict.get("topicTitle")
            or raw_dict.get("topic_title")
            or raw_dict.get("title")
            or hit.title
            or topic_title_by_id.get(hit.topic_id, hit.topic_id)
        )
        heading = str(sec_titles.get(sid) or hit.heading or sid).lstrip("-–— ").strip()
        sub = hit.subtype or topic_subtype_by_id.get(hit.topic_id, "")
        score = float(hit.score)
        consensus = len(related_sources_by_dst.get(hit.topic_id, ()))
        if consensus >= 2:
            score = min(1.0, score + min(0.06, 0.03 * (consensus - 1)))
            boosted_topics.add(hit.topic_id)
        out_secs.append(
            PlannedCandidateSection(
                key=f"S{idx_s}",
                topic_id=hit.topic_id,
                topic_title=ttitle,
                topic_subtype=sub,
                section_id=sid,
                heading=heading,
                excerpt=_compact_section_preview(excerpt, excerpt_chars),
                score=score,
                query_origin=q_origin,
                full_markdown=excerpt.strip(),
                raw_obj=raw,
                res_json=res_json,
                ok=True,
            )
        )
        if want_inline_tables and (want_tables_by_query is None or want_tables_by_query.get(q_origin, True)) and raw is not None:
            for gid in (getattr(raw, "_inline_table_ids", None) or {}).get(sid, ()):
                inline_tbl_citers.setdefault(gid, set()).add(hit.topic_id)
                prev = inline_tbl_cite.get(gid)
                if prev is None or score > prev[0]:
                    inline_tbl_cite[gid] = (score, hit.topic_id, q_origin)
        idx_s += 1

    # #5 Append up to `max_linked_calcs` calculators explicitly referenced by retrieved topics.
    linked_calcs_added = 0
    if need_calculator and linked_calc_ids:
        for cid in linked_calc_ids[:max_linked_calcs]:
            raw, raw_dict, md, res_json, ok = _invoke_tool_safe(
                tools_mod.get_topic_overview,
                {"topic_id": cid},
            )
            if not ok:
                continue
            ctitle = str(raw_dict.get("title") or topic_title_by_id.get(cid, cid)).strip()
            out_secs.append(
                PlannedCandidateSection(
                    key=f"S{idx_s}",
                    topic_id=cid,
                    topic_title=ctitle,
                    topic_subtype="calc_professional",
                    section_id="FULL",
                    heading=ctitle,
                    excerpt=_compact_preview(md, excerpt_chars),
                    score=0.78,
                    query_origin="relatedCalculator",
                    full_markdown=md.strip(),
                    raw_obj=raw,
                    res_json=res_json,
                    ok=True,
                )
            )
            idx_s += 1
            linked_calcs_added += 1

    out_tbls: list[PlannedCandidateTable] = []
    seen_gids: set[str] = set()
    idx_t = 1
    for q_origin, hit, from_m1 in chosen_tbls:
        gid = hit.id.strip()
        raw, raw_dict, md, res_json, ok = _invoke_tool_safe(
            tools_mod.get_graphic_content,
            {"graphic_id": gid},
        )
        if not ok:
            continue
        seen_gids.add(gid)
        title = str(raw_dict.get("title") or hit.title or f"Table {gid}").strip()
        parent_tid = str(m1_parent_by_gid.get(gid) or (inline_tbl_cite.get(gid)[1] if gid in inline_tbl_cite else "") or hit.topic_id or "")
        score = float(hit.score)
        n_citers = len(inline_tbl_citers.get(gid, ()))
        if n_citers > 0:
            score = min(1.0, score + min(0.08, 0.04 * n_citers))
        out_tbls.append(
            PlannedCandidateTable(
                key=f"T{idx_t}",
                graphic_id=gid,
                title=title,
                parent_topic_id=parent_tid,
                excerpt=_compact_table_preview(md, excerpt_chars),
                score=score,
                query_origin=q_origin,
                from_m1=from_m1,
                full_markdown=md.strip(),
                raw_obj=raw,
                res_json=res_json,
                ok=True,
            )
        )
        idx_t += 1

    # #3 Backfill up to `max_inline_tables` missing `graphic_table` items cited inside kept sections.
    inline_tables_added = 0
    if want_inline_tables and inline_tbl_cite:
        missing = sorted(
            ((gid, meta) for gid, meta in inline_tbl_cite.items() if gid not in seen_gids),
            key=lambda item: (-item[1][0], item[0]),
        )
        for gid, (citing_score, parent_tid, q_origin) in missing:
            if inline_tables_added >= max_inline_tables or (max_total_tables is not None and len(out_tbls) >= max_total_tables):
                break
            raw, raw_dict, md, res_json, ok = _invoke_tool_safe(
                tools_mod.get_graphic_content,
                {"graphic_id": gid},
            )
            if not ok:
                continue
            seen_gids.add(gid)
            title = str(raw_dict.get("title") or f"Table {gid}").strip()
            derived_score = max(0.65, min(0.82, citing_score - 0.02))
            out_tbls.append(
                PlannedCandidateTable(
                    key=f"T{idx_t}",
                    graphic_id=gid,
                    title=title,
                    parent_topic_id=parent_tid,
                    excerpt=_compact_table_preview(md, excerpt_chars),
                    score=derived_score,
                    query_origin=q_origin,
                    from_m1=True,
                    full_markdown=md.strip(),
                    raw_obj=raw,
                    res_json=res_json,
                    ok=True,
                )
            )
            idx_t += 1
            inline_tables_added += 1

    out_secs = _deduplicate_drug_monograph_sections(out_secs)
    stats = {
        "inline_tables_added": inline_tables_added,
        "related_boosted_topics": len(boosted_topics),
        "linked_calcs_added": linked_calcs_added,
    }
    return out_secs, out_tbls, stats


def fanout_lexical_only(
    queries: Sequence[Any],
    db: Any,
    *,
    intent: str = "general",
    need_calculator: bool = False,
    max_candidate_sections: int = 36,
    max_candidate_tables: int = 16,
    max_sections_per_topic: int = 2,
    excerpt_chars: int = 560,
    allow_deferred_backfill: bool = True,
    strict_table_cap: bool = False,
    tools_mod: Any = None,
) -> PlannedCandidatePool:
    """Fallback planned fan-out using FTS5/unidex alone when `clinref_embeddings.db` is absent."""
    if tools_mod is None:
        import clinref.data.tools as tools_mod  # type: ignore[no-redef]
    t_total = time.perf_counter()
    normalized = _normalize_planned_queries(queries)
    if not normalized:
        return PlannedCandidatePool(sections=[], tables=[], topics=[], search_records=[], telemetry={"mode": "lexical", "total_ms": 0.0})

    per_q_secs: list[list[tuple[str, VectorHit]]] = []
    per_q_tbls: list[list[tuple[str, VectorHit, bool]]] = []
    calc_candidates: list[tuple[str, VectorHit]] = []
    seen_calc_tids: set[str] = set()
    topic_records: list[dict[str, Any]] = []
    seen_tids: set[str] = set()
    search_records: list[tuple[str, dict[str, Any], str]] = []
    m1_parent_by_gid: dict[str, str] = {}
    subtype_by_tid: dict[str, str] = {}
    title_by_tid: dict[str, str] = {}

    for q_text, scope, want_tables in normalized:
        if hasattr(db, "search_topics_detailed"):
            detailed = db.search_topics_detailed(q_text, limit=25)
            raw_lex = list(detailed.get("results") or [])
            match_type = str(detailed.get("match_type") or ("exact" if raw_lex else "empty"))
            m1_sections = list(detailed.get("matched_sections") or [])
            m1_tables = list(detailed.get("matched_tables") or [])
        else:
            raw_lex = list(db.search_topics(q_text, limit=25) or [])
            match_type = "exact" if raw_lex else "empty"
            m1_sections = []
            m1_tables = []

        q_secs: list[tuple[str, VectorHit]] = []
        seen_s: set[tuple[str, str]] = set()
        for m_sec in m1_sections[:12]:
            tid = str(m_sec.get("topicId") or m_sec.get("topic_id") or "").strip()
            sid = str(m_sec.get("sectionId") or m_sec.get("section_id") or "").strip()
            sub = str(m_sec.get("topicSubtype") or "")
            if not tid or not sid or (tid, sid) in seen_s or not _subtype_allowed(sub, scope):
                continue
            seen_s.add((tid, sid))
            ttitle = str(m_sec.get("topicTitle") or m_sec.get("topic_title") or tid)
            heading = str(m_sec.get("heading") or "")
            subtype_by_tid[tid] = sub
            title_by_tid[tid] = ttitle
            q_secs.append((
                q_text,
                VectorHit(
                    id=f"{tid}#{sid}",
                    score=0.75,
                    topic_id=tid,
                    section_id=sid,
                    title=ttitle,
                    heading=heading,
                    kind=KIND_SECTION,
                    subtype=sub,
                ),
            ))

        # Always promote calculator hits from lexical top-3 when requested, even if matched_sections is full
        # (calc_professional topics live exclusively in kind=3 and never appear in kind=1 matched_sections).
        if need_calculator:
            for item in raw_lex[:3]:
                tid = str(item.get("id") or "").strip()
                title = str(item.get("title") or "").strip()
                if not tid or tid in seen_calc_tids:
                    continue
                is_calc = (
                    str(item.get("subtype") or "").startswith("calc_")
                    or tools_mod.infer_topic_type(title) == "calc"
                )
                if is_calc:
                    seen_calc_tids.add(tid)
                    title_by_tid.setdefault(tid, title)
                    subtype_by_tid.setdefault(tid, str(item.get("subtype") or "calc_professional"))
                    calc_candidates.append((
                        q_text,
                        VectorHit(
                            id=f"{tid}#FULL",
                            score=0.80,
                            topic_id=tid,
                            section_id="FULL",
                            title=title,
                            heading="Full Calculator",
                            kind=KIND_CALC,
                            subtype=str(item.get("subtype") or "calc_professional"),
                        ),
                    ))

        # Backfill top 3 lexical topics if FTS matched fewer than 4 sections (parity with Kotlin).
        for item in raw_lex[:5]:
            tid = str(item.get("id") or "").strip()
            title = str(item.get("title") or "").strip()
            if not tid or not title:
                continue
            if tid not in seen_tids:
                seen_tids.add(tid)
                topic_records.append({"id": tid, "title": title, "type": tools_mod.infer_topic_type(title)})
        if len(q_secs) < 4 and hasattr(db, "get_topic_outline"):
            from clinref.data.html_parser import extract_outline_sections
            for item in raw_lex[:3]:
                if len(q_secs) >= 6:
                    break
                tid = str(item.get("id") or "").strip()
                title = str(item.get("title") or "").strip()
                if not tid or not title:
                    continue
                if _is_patient_handout_title(title):
                    continue
                item_sub = str(item.get("subtype") or "").strip().lower()
                if item_sub and not _subtype_allowed(item_sub, scope):
                    continue
                if scope == "medical" and tools_mod.infer_topic_type(title) == "drug":
                    continue
                outline = db.get_topic_outline(tid)
                if outline:
                    for osec in extract_outline_sections(outline)[:2]:
                        osid = str(osec.get("id") or "").strip()
                        if osid and (tid, osid) not in seen_s:
                            seen_s.add((tid, osid))
                            q_secs.append((
                                q_text,
                                VectorHit(
                                    id=f"{tid}#{osid}",
                                    score=0.65,
                                    topic_id=tid,
                                    section_id=osid,
                                    title=title,
                                    heading=str(osec.get("title") or ""),
                                    kind=KIND_SECTION,
                                ),
                            ))

        q_tbls: list[tuple[str, VectorHit, bool]] = []
        if want_tables:
            for mt in m1_tables[:8]:
                gid = str(mt.get("graphicId") or mt.get("graphic_id") or "").strip()
                if not gid:
                    continue
                pid = str(mt.get("parentTopicId") or mt.get("parent_topic_id") or "")
                m1_parent_by_gid.setdefault(gid, pid)
                q_tbls.append((
                    q_text,
                    VectorHit(
                        id=gid,
                        score=0.72,
                        topic_id=pid,
                        title=str(mt.get("title") or f"Table {gid}"),
                        heading=str(mt.get("title") or ""),
                        kind=KIND_TABLE,
                    ),
                    True,
                ))

        top_items = [{"id": str(x.get("id")), "title": str(x.get("title"))} for x in raw_lex[:8] if x.get("id")]
        search_records.append((
            q_text,
            {"query": q_text, "results": top_items, "matchType": match_type, "matchedSections": m1_sections[:6], "matchedTables": m1_tables[:6]},
            json.dumps({"query": q_text, "results": top_items, "matchType": match_type}, ensure_ascii=False),
        ))
        per_q_secs.append(q_secs)
        per_q_tbls.append(q_tbls)

    chosen_secs = _round_robin_sections(
        calc_candidates,
        per_q_secs,
        max_total=max_candidate_sections,
        max_per_topic=max_sections_per_topic,
        allow_deferred_backfill=allow_deferred_backfill,
    )
    chosen_tbls = _round_robin_tables((), per_q_tbls, max_total=max_candidate_tables)
    want_tables_by_query: dict[str, bool] = {}
    for q_text, _, wt in normalized:
        want_tables_by_query[q_text] = want_tables_by_query.get(q_text, False) or wt
    want_inline_tables = any(wt for _, _, wt in normalized)
    allow_drugs = any(sc != "medical" for _, sc, _ in normalized)
    sections, tables, enrich_stats = _materialize_candidates(
        chosen_secs,
        chosen_tbls,
        tools_mod=tools_mod,
        topic_title_by_id=title_by_tid,
        topic_subtype_by_id=subtype_by_tid,
        m1_parent_by_gid=m1_parent_by_gid,
        excerpt_chars=excerpt_chars,
        want_inline_tables=want_inline_tables,
        want_tables_by_query=want_tables_by_query,
        allow_drugs=allow_drugs,
        need_calculator=need_calculator,
        max_total_tables=max_candidate_tables if strict_table_cap else None,
    )
    return PlannedCandidatePool(
        sections=sections,
        tables=tables,
        topics=topic_records,
        search_records=search_records,
        telemetry={
            "mode": "lexical",
            "total_ms": round((time.perf_counter() - t_total) * 1000.0, 1),
            "candidate_sections": len(sections),
            "candidate_tables": len(tables),
            **enrich_stats,
        },
    )
