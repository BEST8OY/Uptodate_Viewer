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
import sqlite3
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

import embeddings

DEFAULT_EMBEDDINGS_DB = embeddings.PROJECT_ROOT / "clinref_embeddings.db"

KIND_SECTION = 1
KIND_TABLE = 2
KIND_CALC = 3
# KIND_UI_MEDIA = 4 is intentionally absent — strictly UI-only.


@dataclass(frozen=True)
class HybridFusionConfig:
    """Locked M3 weights, thresholds, and M6 prefetch budgets."""

    w_sem: float = 1.0
    w_lex: float = 0.15
    pin_exact: bool = True
    pin_count: int = 2
    topic_candidate_pool: int = 80
    lexical_pool: int = 50
    tier2_shortlist_size: int = 30
    tier2_blend_weight: float = 0.25
    prefetch_section_k: int = 6
    max_prefetch_sections_per_topic: int = 3
    prefetch_table_k: int = 4
    prefetch_table_max_k: int = 4
    low_confidence_threshold: float = 0.76
    skip_prefetch_on_low_confidence: bool = True
    m1_table_min_semantic_score: float = 0.70
    preview_excerpt_chars_per_item: int = 250
    # Locked advisory intent thresholds (calibrated for cached `search` 768-d vector
    # against LiteRT-LM-embedded intent_prototypes under LiteRT-LM 0.21.0; see M3 decision memo §3).
    pregnancy_threshold: float = 0.69
    pediatric_threshold: float = 0.70
    drug_monograph_threshold: float = 0.67
    diagnostic_workup_threshold: float = 0.68
    management_threshold: float = 0.66
    table_criteria_threshold: float = 0.68


@dataclass(frozen=True)
class VectorHit:
    id: str
    score: float
    topic_id: str = ""
    section_id: Optional[str] = None
    title: str = ""
    heading: str = ""
    kind: int = 0


@dataclass(frozen=True)
class HybridTopicRanking:
    ranked_ids: list[str]
    scores_by_id: dict[str, float]
    max_semantic_sim: float
    top_margin: float
    is_low_confidence: bool


@dataclass(frozen=True)
class LocalRetrievalTriage:
    is_low_confidence: bool
    needs_drug_monograph: bool
    needs_table_data: bool
    is_pediatric: bool
    is_pregnancy_or_lactation: bool
    max_topic_sim: float
    top_margin: float
    prefetched_section_count: int
    intent_scores: dict[str, float] = field(default_factory=dict)


@dataclass
class PrefetchedSectionEntry:
    topic_id: str
    topic_title: str
    section_id: str
    heading: str
    excerpt: str
    score: float = 0.0


@dataclass
class PrefetchedTableEntry:
    graphic_id: str
    title: str
    excerpt: str
    score: float = 0.0


@dataclass
class LocalHybridOutcome:
    ranked_topic_ids: list[str]
    topic_hits_by_id: dict[str, VectorHit]
    top_sections: list[VectorHit]
    top_tables: list[VectorHit]
    intents: dict[str, float]
    triage: LocalRetrievalTriage
    max_topic_sim: float


@dataclass
class PreRunLocalPrefetchResult:
    manifest: str
    deferred_calls: list[tuple[str, dict[str, Any], Any, str, bool]]
    inspected_topic_ids: list[str]
    prefetched_sections: list[PrefetchedSectionEntry]
    prefetched_tables: list[PrefetchedTableEntry]
    triage: LocalRetrievalTriage
    search_result_json: str
    telemetry: dict[str, Any]


@dataclass(frozen=True)
class EmbeddingIndexStatus:
    db_path: str
    schema_version: int
    topic_count: int
    section_count: int
    table_count: int
    calc_count: int
    ui_media_count: int
    intent_count: int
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

    sorted_sem = sorted(sem_slice, key=lambda h: h.score, reverse=True)
    max_sem = sorted_sem[0].score if sorted_sem else 0.0
    second_sem = sorted_sem[1].score if len(sorted_sem) > 1 else 0.0
    margin = max(0.0, max_sem - second_sem)

    pool: list[str] = list(dict.fromkeys([*lex_rank.keys(), *sem_score_by_id.keys()]))
    scores_by_id: dict[str, float] = {}
    for tid in pool:
        s_sem = sem_score_by_id.get(tid, 0.0)
        r_lex = lex_rank.get(tid)
        s_lex = (11.0 / (10.0 + r_lex)) if r_lex is not None else 0.0
        scores_by_id[tid] = config.w_sem * s_sem + config.w_lex * s_lex

    ranked = sorted(pool, key=lambda tid: (-scores_by_id.get(tid, 0.0), tid))
    if config.pin_exact and match_type.lower() in _EXACT_MATCH_TYPES and lex_slice:
        pinned = list(
            dict.fromkeys(
                str(item.get("id") or "").strip()
                for item in lex_slice
                if str(item.get("id") or "").strip()
            )
        )[: config.pin_count]
        pinned_set = set(pinned)
        ranked = pinned + [tid for tid in ranked if tid not in pinned_set]

    return HybridTopicRanking(
        ranked_ids=ranked,
        scores_by_id=scores_by_id,
        max_semantic_sim=max_sem,
        top_margin=margin,
        is_low_confidence=max_sem < config.low_confidence_threshold,
    )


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
    if config.pin_exact and match_type.lower() in _EXACT_MATCH_TYPES and lexical:
        pinned = list(
            dict.fromkeys(
                str(item.get("id") or "").strip()
                for item in list(lexical)[: config.lexical_pool]
                if str(item.get("id") or "").strip()
            )
        )[: config.pin_count]
        pinned_set = set(pinned)
        final_shortlist = pinned + [tid for tid in reranked if tid not in pinned_set]
    else:
        final_shortlist = reranked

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


def select_diverse_sections(
    section_hits: Sequence[VectorHit],
    config: HybridFusionConfig = HybridFusionConfig(),
) -> list[VectorHit]:
    """Select up to `prefetch_section_k` non-subsumed sections with per-topic cap and backfill."""
    cap = config.prefetch_section_k
    if cap <= 0 or not section_hits:
        return []
    deduped_hits = _collapse_subsumed_candidates(section_hits)
    per_topic_cap = max(1, config.max_prefetch_sections_per_topic)
    count_by_topic: dict[str, int] = {}
    selected: list[VectorHit] = []
    deferred: list[VectorHit] = []

    for hit in deduped_hits:
        if len(selected) >= cap:
            break
        used = count_by_topic.get(hit.topic_id, 0)
        if used < per_topic_cap:
            selected.append(hit)
            count_by_topic[hit.topic_id] = used + 1
        else:
            deferred.append(hit)

    if len(selected) < cap and deferred:
        for hit in deferred:
            if len(selected) >= cap:
                break
            selected.append(hit)

    return selected


def select_prefetch_tables(
    m1_matched_table_ids: Sequence[str],
    semantic_tables: Sequence[VectorHit],
    needs_table_data: bool,
    config: HybridFusionConfig = HybridFusionConfig(),
    m1_table_scores: Optional[Mapping[str, float]] = None,
) -> list[str]:
    """Merge M1 linked `(table N)` graphic IDs ahead of semantic `768-d` table hits.

    When `m1_table_scores` is supplied, M1 tables whose known `768-d` cosine falls below
    `config.m1_table_min_semantic_score` are filtered out so generic multi-token matches
    (e.g., anorexia criteria on a constipation query) cannot crowd out relevant tables.
    """
    cap = config.prefetch_table_max_k if needs_table_data else config.prefetch_table_k
    if cap <= 0:
        return []
    out: list[str] = []
    seen: set[str] = set()
    min_score = config.m1_table_min_semantic_score
    for gid in m1_matched_table_ids:
        clean = str(gid or "").strip()
        if not clean or clean in seen or len(out) >= cap:
            continue
        if m1_table_scores is not None and clean in m1_table_scores:
            if m1_table_scores[clean] < min_score:
                continue
        seen.add(clean)
        out.append(clean)
    for hit in semantic_tables:
        clean = str(hit.id or "").strip()
        if clean and clean not in seen and len(out) < cap:
            seen.add(clean)
            out.append(clean)
    return out


def compute_triage(
    topic_ranking: HybridTopicRanking,
    intents: Mapping[str, float],
    prefetched_section_count: int,
    config: HybridFusionConfig = HybridFusionConfig(),
) -> LocalRetrievalTriage:
    """Language-agnostic advisory triage using pure vector scores and intent prototypes."""
    return LocalRetrievalTriage(
        is_low_confidence=topic_ranking.is_low_confidence,
        needs_drug_monograph=intents.get("drug_monograph", 0.0) >= config.drug_monograph_threshold,
        needs_table_data=intents.get("table_criteria", 0.0) >= config.table_criteria_threshold,
        is_pediatric=intents.get("pediatric", 0.0) >= config.pediatric_threshold,
        is_pregnancy_or_lactation=intents.get("pregnancy_lactation", 0.0) >= config.pregnancy_threshold,
        max_topic_sim=topic_ranking.max_semantic_sim,
        top_margin=topic_ranking.top_margin,
        prefetched_section_count=prefetched_section_count,
        intent_scores={k: round(float(v), 4) for k, v in intents.items()},
    )


def extract_section_excerpts(
    markdown: str,
    section_ids: Sequence[str],
    section_titles: Mapping[str, str] = (),
) -> dict[str, str]:
    """Extract per-section excerpts cleanly from `get_topic_sections_text` markdown."""
    if not section_ids or not (markdown or "").strip():
        return {}
    if len(section_ids) == 1:
        return {section_ids[0]: markdown.strip()}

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

    if len(out) < len(section_ids):
        # Fallback: split by markdown `### ` headings matching section titles.
        blocks = [b.strip() for b in markdown.split("\n### ") if b.strip()]
        titles_map = dict(section_titles) if not isinstance(section_titles, Mapping) else section_titles
        for sid in section_ids:
            if sid in out:
                continue
            title = str(titles_map.get(sid) or "").strip().lower()
            matched = next((b for b in blocks if title and title in b.lower()), None)
            out[sid] = matched if matched is not None else markdown.strip()
    return out


def build_local_prefetch_manifest(
    candidate_topics: Sequence[Mapping[str, Any]],
    prefetched_sections: Sequence[PrefetchedSectionEntry],
    prefetched_tables: Sequence[PrefetchedTableEntry],
    triage: LocalRetrievalTriage,
    excerpt_chars: int = 250,
) -> str:
    """Format `<local_prefetch_manifest>` matching Kotlin `ClinicalOrchestrator`."""
    lines = [
        "<local_prefetch_manifest>",
        (
            f"maxTopicSim={triage.max_topic_sim:.3f} "
            f"lowConfidence={str(triage.is_low_confidence).lower()} "
            f"needsDrugMonograph={str(triage.needs_drug_monograph).lower()} "
            f"needsTableData={str(bool(triage.needs_table_data and not prefetched_tables)).lower()}"
        ),
    ]
    if candidate_topics:
        lines.append("candidates:")
        for item in list(candidate_topics)[:8]:
            lines.append(f"- {item.get('id', '')}: {item.get('title', '')}")
    if prefetched_sections:
        lines.append("prefetched_sections (already loaded for Stage 2 — do NOT re-fetch):")
        for sec in prefetched_sections:
            lines.append(
                f"- topicId={sec.topic_id} ({sec.topic_title}) "
                f"sectionId={sec.section_id} heading={sec.heading}"
            )
            if sec.excerpt.strip():
                clipped = sec.excerpt.replace("\n", " ").strip()[:excerpt_chars]
                lines.append(f"  excerpt: {clipped}")
    if prefetched_tables:
        lines.append("prefetched_tables (already loaded for Stage 2 — do NOT re-fetch):")
        for tbl in prefetched_tables:
            lines.append(f"- graphicId={tbl.graphic_id} title={tbl.title}")
            if tbl.excerpt.strip():
                clipped = tbl.excerpt.replace("\n", " ").strip()[:excerpt_chars]
                lines.append(f"  excerpt: {clipped}")
    lines.append("</local_prefetch_manifest>")
    return "\n".join(lines)


class _LoadedMatrix:
    """In-memory L2-normalized float32 matrix paired with entity metadata."""

    def __init__(
        self,
        matrix: np.ndarray,
        ids: list[str],
        titles: list[str],
        headings: list[str],
        dim: int,
    ) -> None:
        self.matrix = matrix
        self.ids = ids
        self.titles = titles
        self.headings = headings
        self.dim = dim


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
        self._intents: Optional[_LoadedMatrix] = None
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
                "SELECT topic_id, title, dim, scale, vector FROM topic_embeddings"
            ).fetchall()
            table_rows = conn.execute(
                "SELECT entity_id, topic_title, heading, dim, scale, vector "
                "FROM doc_embeddings WHERE kind = ?",
                (KIND_TABLE,),
            ).fetchall()
            calc_rows = conn.execute(
                "SELECT entity_id, topic_title, heading, dim, scale, vector "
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
            intent_rows = conn.execute(
                "SELECT intent_id, label, dim, scale, vector FROM intent_prototypes"
            ).fetchall()

            t_mat, t_dim = _dequantize_rows(topic_rows, 4, 3, 2)
            tbl_mat, tbl_dim = _dequantize_rows(table_rows, 5, 4, 3)
            c_mat, _ = _dequantize_rows(calc_rows, 5, 4, 3)
            i_mat, _ = _dequantize_rows(intent_rows, 4, 3, 2)

            self._topics = _LoadedMatrix(
                matrix=t_mat,
                ids=[str(r[0]) for r in topic_rows],
                titles=[str(r[1]) for r in topic_rows],
                headings=["" for _ in topic_rows],
                dim=t_dim,
            )
            self._tables = _LoadedMatrix(
                matrix=tbl_mat,
                ids=[str(r[0]) for r in table_rows],
                titles=[str(r[1]) for r in table_rows],
                headings=[str(r[2]) for r in table_rows],
                dim=tbl_dim,
            )
            self._calcs = _LoadedMatrix(
                matrix=c_mat,
                ids=[str(r[0]) for r in calc_rows],
                titles=[str(r[1]) for r in calc_rows],
                headings=[str(r[2]) for r in calc_rows],
                dim=int(calc_rows[0][3]) if calc_rows else 0,
            )
            self._intents = _LoadedMatrix(
                matrix=i_mat,
                ids=[str(r[0]) for r in intent_rows],
                titles=[str(r[1]) for r in intent_rows],
                headings=["" for _ in intent_rows],
                dim=int(intent_rows[0][2]) if intent_rows else 0,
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
                intent_count=len(intent_rows),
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
    ) -> list[VectorHit]:
        if loaded is None or loaded.matrix.shape[0] == 0:
            return []
        q = query_vec
        if q.shape[0] > loaded.dim:
            q = embeddings.truncate_mrl(q, loaded.dim)[0]
        sims = loaded.matrix @ q
        best: dict[str, tuple[float, int]] = {}
        for idx in range(sims.shape[0]):
            eid = loaded.ids[idx]
            score = float(sims[idx])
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
            )
            for eid, (score, idx) in top
        ]

    def _search_sections_for_topics(
        self,
        topic_ids: Sequence[str],
        query_vec: np.ndarray,
        limit: int = 24,
    ) -> list[VectorHit]:
        if not self._conn or not topic_ids:
            return []
        clean_ids = [str(tid).strip() for tid in topic_ids if str(tid).strip()]
        if not clean_ids:
            return []
        placeholders = ",".join("?" for _ in clean_ids)
        rows = self._conn.execute(
            f"SELECT entity_id, section_id, topic_title, heading, dim, scale, vector "
            f"FROM doc_embeddings WHERE kind = ? AND entity_id IN ({placeholders})",
            [KIND_SECTION, *clean_ids],
        ).fetchall()
        if not rows:
            return []
        dim = int(rows[0][4])
        q = embeddings.truncate_mrl(query_vec, dim)[0] if query_vec.shape[0] > dim else query_vec
        mat = np.empty((len(rows), dim), dtype=np.float32)
        for i, row in enumerate(rows):
            mat[i] = embeddings.dequantize_int8(row[6], float(row[5]), dim)
        mat = embeddings.normalize_matrix(mat)
        sims = mat @ q

        best: dict[tuple[str, str], tuple[float, int]] = {}
        for idx in range(len(rows)):
            eid = str(rows[idx][0])
            sid = str(rows[idx][1] or "")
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
                title=str(rows[idx][2]),
                heading=str(rows[idx][3]),
                kind=KIND_SECTION,
            )
            for (eid, sid), (score, idx) in top
        ]

    def _score_intents(self, query_vec_768: np.ndarray) -> dict[str, float]:
        if self._intents is None or self._intents.matrix.shape[0] == 0:
            return {}
        q = (
            embeddings.truncate_mrl(query_vec_768, self._intents.dim)[0]
            if query_vec_768.shape[0] > self._intents.dim
            else query_vec_768
        )
        sims = self._intents.matrix @ q
        return {
            self._intents.ids[i]: float(sims[i])
            for i in range(len(self._intents.ids))
        }

    def score_tables_by_id(
        self,
        table_ids: Sequence[str],
        query_vec_768: np.ndarray,
    ) -> dict[str, float]:
        """Compute max-pooled `768-d` cosine similarity for specific graphic table IDs."""
        if self._tables is None or self._tables.matrix.shape[0] == 0 or not table_ids:
            return {}
        target_set = {str(gid).strip() for gid in table_ids if str(gid).strip()}
        if not target_set:
            return {}
        q = (
            embeddings.truncate_mrl(query_vec_768, self._tables.dim)[0]
            if query_vec_768.shape[0] > self._tables.dim
            else query_vec_768
        )
        out: dict[str, float] = {}
        for idx, gid in enumerate(self._tables.ids):
            if gid in target_set:
                score = float(self._tables.matrix[idx] @ q)
                prev = out.get(gid)
                if prev is None or score > prev:
                    out[gid] = score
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
        intents = self._score_intents(query_vec_768)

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

        top_sections = select_diverse_sections(sec_hits, self.config)
        triage = compute_triage(
            topic_ranking=tier1,
            intents=intents,
            prefetched_section_count=len(top_sections),
            config=self.config,
        )
        return LocalHybridOutcome(
            ranked_topic_ids=final_topic_ids,
            topic_hits_by_id=topic_hits_by_id,
            top_sections=top_sections,
            top_tables=sem_tables,
            intents=intents,
            triage=triage,
            max_topic_sim=tier1.max_semantic_sim,
        )

    def prefetch(
        self,
        question: str,
        db: Any = None,
    ) -> Optional[PreRunLocalPrefetchResult]:
        """Run pre-Stage-1 lexical+semantic hybrid search and prefetch top sections & tables."""
        clean_q = (question or "").strip()
        if not self.is_ready or not clean_q:
            return None

        import tools as tools_mod

        active_db = db or tools_mod._db
        if active_db is None:
            return None

        t_total = time.perf_counter()

        # 1. Embed query once (768-d, task: search result).
        try:
            q_vec, embed_ms = self.embed_search_vector_768(clean_q)
        except Exception as exc:
            return None

        # 2. Lexical pool (limit=50) via existing M1 engine.
        t_lex = time.perf_counter()
        if hasattr(active_db, "search_topics_detailed"):
            detailed = active_db.search_topics_detailed(clean_q, limit=self.config.lexical_pool)
            lex_results = list(detailed.get("results") or [])
            match_type = str(detailed.get("match_type") or ("exact" if lex_results else "empty"))
            m1_sections = list(detailed.get("matched_sections") or [])
            m1_tables = list(detailed.get("matched_tables") or [])
        else:
            lex_results = list(active_db.search_topics(clean_q, limit=self.config.lexical_pool) or [])
            match_type = "exact" if lex_results else "empty"
            m1_sections = []
            m1_tables = []
        lex_ms = (time.perf_counter() - t_lex) * 1000.0

        # 3. Hybrid Tier 1 + Tier 2 ranking & triage.
        t_rank = time.perf_counter()
        outcome = self.rerank_topics_and_sections(lex_results, match_type, q_vec)
        rank_ms = (time.perf_counter() - t_rank) * 1000.0

        title_by_id = {str(r.get("id")): str(r.get("title") or "") for r in lex_results if r.get("id")}
        if lex_results or not outcome.triage.is_low_confidence:
            fused_items = []
            for tid in outcome.ranked_topic_ids[: tools_mod.DEFAULT_SEARCH_RESULTS]:
                title = title_by_id.get(tid) or (
                    outcome.topic_hits_by_id[tid].title if tid in outcome.topic_hits_by_id else ""
                )
                if not title and hasattr(active_db, "get_topic_title"):
                    title = str(active_db.get_topic_title(tid) or "")
                if title:
                    fused_items.append({"id": tid, "title": title, "type": tools_mod.infer_topic_type(title)})
        else:
            fused_items = []

        # 4. Gate prefetch on lowConfidence; otherwise prefetch diverse non-subsumed sections
        #    (K_sec=6, max 3/topic) + tables (K_tbl=4, M1 linked tables gated by semantic floor).
        t_fetch = time.perf_counter()
        deferred_calls: list[tuple[str, dict[str, Any], Any, str, bool]] = []
        inspected_ids: list[str] = []
        prefetched_sections: list[PrefetchedSectionEntry] = []
        prefetched_tables: list[PrefetchedTableEntry] = []

        search_payload = {
            "query": clean_q,
            "results": fused_items,
            "matchType": match_type,
            "matchedSections": m1_sections,
            "matchedTables": m1_tables,
        }
        search_json = json.dumps(search_payload, ensure_ascii=False)

        m1_table_ids = [
            str(t.get("graphicId") or t.get("graphic_id") or "").strip()
            for t in m1_tables
            if str(t.get("graphicId") or t.get("graphic_id") or "").strip()
        ]
        m1_table_scores = self.score_tables_by_id(m1_table_ids, q_vec) if m1_table_ids else {}
        skipped_low_conf = bool(
            self.config.skip_prefetch_on_low_confidence and outcome.triage.is_low_confidence
        )
        filtered_m1_table_ids: list[str] = []

        if not skipped_low_conf:
            # Group top_sections by topic_id preserving score order.
            sec_ids_by_topic: dict[str, list[str]] = {}
            sec_hits_by_key: dict[tuple[str, str], VectorHit] = {}
            for hit in outcome.top_sections:
                sid = (hit.section_id or "").strip()
                if not hit.topic_id or not sid:
                    continue
                lst = sec_ids_by_topic.setdefault(hit.topic_id, [])
                if sid not in lst:
                    lst.append(sid)
                sec_hits_by_key[(hit.topic_id, sid)] = hit

            for tid, sids in sec_ids_by_topic.items():
                args = {"topic_id": tid, "section_ids": sids}
                try:
                    raw = tools_mod.get_topic_sections_text.invoke(args)
                    res_json = raw.model_dump_json() if hasattr(raw, "model_dump_json") else json.dumps(raw, ensure_ascii=False)
                    raw_dict = raw.model_dump() if hasattr(raw, "model_dump") else (raw if isinstance(raw, dict) else {})
                    md = str(raw_dict.get("markdown") or "")
                    ok = not raw_dict.get("error") and bool(md.strip())
                except Exception as exc:
                    raw = None
                    raw_dict = {}
                    md = ""
                    res_json = json.dumps({"error": str(exc)})
                    ok = False
                deferred_calls.append(("get_topic_sections_text", args, raw, res_json, ok))
                if ok:
                    if tid not in inspected_ids:
                        inspected_ids.append(tid)
                    sec_titles = dict(raw_dict.get("sectionTitles") or raw_dict.get("section_titles") or {})
                    topic_title = str(raw_dict.get("topicTitle") or raw_dict.get("topic_title") or title_by_id.get(tid) or tid)
                    excerpts = extract_section_excerpts(md, sids, sec_titles)
                    for sid in sids:
                        excerpt_text = excerpts.get(sid, "")
                        # Belt-and-suspenders: omit subsumption stubs from manifest listing.
                        if excerpt_text.strip().startswith(_SUBSUMED_MARKER):
                            continue
                        hit = sec_hits_by_key.get((tid, sid))
                        prefetched_sections.append(
                            PrefetchedSectionEntry(
                                topic_id=tid,
                                topic_title=topic_title,
                                section_id=sid,
                                heading=str(sec_titles.get(sid) or (hit.heading if hit else sid)),
                                excerpt=excerpt_text,
                                score=hit.score if hit else 0.0,
                            )
                        )

            table_score_by_id = {h.id: h.score for h in outcome.top_tables}
            table_score_by_id.update(m1_table_scores)
            selected_table_ids = select_prefetch_tables(
                m1_matched_table_ids=m1_table_ids,
                semantic_tables=outcome.top_tables,
                needs_table_data=outcome.triage.needs_table_data,
                config=self.config,
                m1_table_scores=m1_table_scores,
            )
            filtered_m1_table_ids = [
                gid for gid in m1_table_ids
                if gid in m1_table_scores and m1_table_scores[gid] < self.config.m1_table_min_semantic_score
            ]

            for gid in selected_table_ids:
                args = {"graphic_id": gid}
                try:
                    raw = tools_mod.get_graphic_content.invoke(args)
                    res_json = raw.model_dump_json() if hasattr(raw, "model_dump_json") else json.dumps(raw, ensure_ascii=False)
                    raw_dict = raw.model_dump() if hasattr(raw, "model_dump") else (raw if isinstance(raw, dict) else {})
                    md = str(raw_dict.get("markdown") or "")
                    ok = not raw_dict.get("error") and bool(md.strip())
                except Exception as exc:
                    raw = None
                    raw_dict = {}
                    md = ""
                    res_json = json.dumps({"error": str(exc)})
                    ok = False
                deferred_calls.append(("get_graphic_content", args, raw, res_json, ok))
                if ok:
                    prefetched_tables.append(
                        PrefetchedTableEntry(
                            graphic_id=gid,
                            title=str(raw_dict.get("title") or f"Table {gid}"),
                            excerpt=md.strip(),
                            score=table_score_by_id.get(gid, 0.0),
                        )
                    )

        prefetch_ms = (time.perf_counter() - t_fetch) * 1000.0
        total_ms = (time.perf_counter() - t_total) * 1000.0

        manifest = build_local_prefetch_manifest(
            candidate_topics=fused_items,
            prefetched_sections=prefetched_sections,
            prefetched_tables=prefetched_tables,
            triage=outcome.triage,
            excerpt_chars=self.config.preview_excerpt_chars_per_item,
        )
        telemetry = {
            "embed_ms": round(embed_ms, 1),
            "lex_ms": round(lex_ms, 1),
            "rank_ms": round(rank_ms, 1),
            "prefetch_ms": round(prefetch_ms, 1),
            "total_ms": round(total_ms, 1),
            "max_topic_sim": round(outcome.triage.max_topic_sim, 4),
            "top_margin": round(outcome.triage.top_margin, 4),
            "low_confidence": outcome.triage.is_low_confidence,
            "skipped_prefetch_low_conf": skipped_low_conf,
            "needs_drug_monograph": outcome.triage.needs_drug_monograph,
            "needs_table_data": outcome.triage.needs_table_data,
            "is_pediatric": outcome.triage.is_pediatric,
            "is_pregnancy_or_lactation": outcome.triage.is_pregnancy_or_lactation,
            "match_type": match_type,
            "intent_scores": outcome.triage.intent_scores,
            "m1_table_ids": m1_table_ids,
            "filtered_m1_table_ids": filtered_m1_table_ids,
            "m1_table_scores": {k: round(v, 4) for k, v in m1_table_scores.items()},
            "prefetched_sections": [
                {
                    "topicId": s.topic_id,
                    "sectionId": s.section_id,
                    "heading": s.heading,
                    "score": round(s.score, 4),
                    "chars": len(s.excerpt),
                }
                for s in prefetched_sections
            ],
            "prefetched_tables": [
                {
                    "graphicId": t.graphic_id,
                    "title": t.title,
                    "score": round(t.score, 4),
                    "chars": len(t.excerpt),
                    "fromM1": t.graphic_id in m1_table_ids,
                }
                for t in prefetched_tables
            ],
            "candidate_topics": [{"id": x["id"], "title": x["title"]} for x in fused_items[:8]],
        }
        return PreRunLocalPrefetchResult(
            manifest=manifest,
            deferred_calls=deferred_calls,
            inspected_topic_ids=inspected_ids,
            prefetched_sections=prefetched_sections,
            prefetched_tables=prefetched_tables,
            triage=outcome.triage,
            search_result_json=search_json,
            telemetry=telemetry,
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
