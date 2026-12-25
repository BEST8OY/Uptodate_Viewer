#!/usr/bin/env python3
"""CLI runner for offline EmbeddingGemma 2 evaluations (prepare, run, full-eval)."""
from __future__ import annotations

import argparse
import json
import random
import sqlite3
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

from clinref.data.database import ClinRefDatabase
from clinref.embeddings.core import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    SUPPORTED_DIMS,
    create_embedder,
    dequantize_int8,
    format_query,
    normalize_matrix,
    read_meta,
    truncate_mrl,
)
from clinref.evals.embeddings.lexical import (
    _lexical_search,
    _lexical_table_search,
    _lookup_section_doc_ids,
    _lookup_topic_titles,
    _open_fts,
    _pre_m1_lexical_search,
)
from clinref.evals.embeddings.metrics import (
    _aggregate_metrics,
    _best_threshold,
    _quantiles,
    _rank_of_targets,
    _roc_auc,
    _short_list,
    compute_metrics,
    hybrid_rrf_variants,
    reciprocal_rank_fusion,
)
from clinref.evals.embeddings.queries import (
    ALL_TOPIC_QUERY_CATEGORIES,
    FULL_QUERIES,
    HYBRID_VARIANTS,
    MILESTONE3_QUERIES,
    PINPOINT_TOPICS,
    QUERIES,
    RRF_K,
    TOPIC_QUERY_CATEGORIES,
)
from clinref.paths import ARTIFACTS_DIR, CACHES_DIR, PROJECT_ROOT

DEFAULT_OUT_DIR = ARTIFACTS_DIR

def _prepare(args: argparse.Namespace) -> int:
    out_dir: Path = args.out_dir
    out_dir.mkdir(parents=True, exist_ok=True)

    fts_conn = _open_fts()
    db = ClinRefDatabase()

    query_lookup = {q["id"]: q for q in QUERIES}

    # ------------------------------------------------------------------
    # Collect lexical candidates and verify targets exist in fts_docs.
    # ------------------------------------------------------------------
    lexical_results: dict[str, dict[str, Any]] = {}
    lexical_table_hits: dict[str, list[dict[str, Any]]] = {}
    target_topic_ids: set[str] = set()
    target_table_ids: set[str] = set()
    target_section_pairs: list[tuple[str, str]] = []
    diagnostic_topic_ids: set[str] = set()

    for q in QUERIES:
        for group in q["topic_targets"]:
            target_topic_ids.update(str(t) for t in group)
        for group in q["table_targets"]:
            target_table_ids.update(str(t) for t in group)
        diagnostic_topic_ids.update(q["diagnostic_topics"])
        if q.get("section_target"):
            sec = q["section_target"]
            for sid in sec["section_ids"]:
                target_section_pairs.append((str(sec["topic_id"]), str(sid)))

    # Verify target topics exist and are kind 1 or 3.
    topic_titles: dict[str, str] = {}
    missing_topics: list[str] = []
    all_needed_topics = sorted(
        target_topic_ids
        | diagnostic_topic_ids
        | {str(sec["topic_id"]) for q in QUERIES if q.get("section_target") for sec in [q["section_target"]]}
    )
    for start in range(0, len(all_needed_topics), 300):
        chunk = all_needed_topics[start : start + 300]
        placeholders = ",".join("?" for _ in chunk)
        rows = fts_conn.execute(
            f"SELECT DISTINCT entity_id, topic_title FROM fts_docs "
            f"WHERE kind IN (1, 3) AND entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        for row in rows:
            topic_titles[str(row["entity_id"])] = str(row["topic_title"])
    missing_topics = [t for t in all_needed_topics if t not in topic_titles]
    if missing_topics:
        raise ValueError(f"Target/diagnostic topics missing from fts_docs: {missing_topics}")

    # Verify target tables exist and are kind 2.
    for start in range(0, len(target_table_ids), 200):
        chunk = sorted(target_table_ids)[start : start + 200]
        placeholders = ",".join("?" for _ in chunk)
        rows = fts_conn.execute(
            f"SELECT DISTINCT entity_id FROM fts_docs "
            f"WHERE kind = 2 AND entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        found = {str(r["entity_id"]) for r in rows}
        missing = set(chunk) - found
        if missing:
            raise ValueError(f"Target tables missing from fts_docs kind=2: {sorted(missing)}")

    # Verify target sections exist (specific section_ids) and gather their doc IDs.
    section_pair_map = _lookup_section_doc_ids(fts_conn, target_section_pairs)
    missing_sections = [
        pair for pair in target_section_pairs if pair not in section_pair_map
    ]
    if missing_sections:
        raise ValueError(f"Target sections missing from fts_docs kind=1: {missing_sections}")

    # Parent topics of target tables (for realistic topic distractors).
    table_parent_topics: set[str] = set()
    if target_table_ids:
        placeholders = ",".join("?" for _ in list(target_table_ids))
        rows = fts_conn.execute(
            f"SELECT graphic_id, topic_id FROM graphic_topics "
            f"WHERE graphic_id IN ({placeholders})",
            list(target_table_ids),
        ).fetchall()
        table_parent_topics.update(str(r["topic_id"]) for r in rows)
        if table_parent_topics:
            known = {
                str(r["entity_id"])
                for r in fts_conn.execute(
                    f"SELECT DISTINCT entity_id FROM fts_docs WHERE kind IN (1,3) "
                    f"AND entity_id IN ({','.join('?' for _ in table_parent_topics)})",
                    list(table_parent_topics),
                )
            }
            table_parent_topics = known

    # Lexical searches for every query (also used for pool construction).
    t0 = time.time()
    for idx, q in enumerate(QUERIES, start=1):
        lex = _lexical_search(db, q["query"], limit=50)
        lexical_results[q["id"]] = lex
        if q.get("table_targets"):
            lexical_table_hits[q["id"]] = _lexical_table_search(db, q["query"], limit=50)
        if args.verbose and idx % 10 == 0:
            print(f"[prepare] lexical search {idx}/{len(QUERIES)}", flush=True)
    print(
        f"[prepare] ran lexical baseline for {len(QUERIES)} queries in "
        f"{time.time() - t0:.1f}s",
        flush=True,
    )

    # ------------------------------------------------------------------
    # Build topic pool.
    # ------------------------------------------------------------------
    topic_pool: set[str] = set(target_topic_ids) | set(diagnostic_topic_ids)
    topic_pool |= table_parent_topics
    topic_pool |= {str(sec["topic_id"]) for q in QUERIES if q.get("section_target") for sec in [q["section_target"]]}
    lexical_topic_candidates: set[str] = set()
    for q in QUERIES:
        lex = lexical_results[q["id"]]
        for row in lex.get("results", [])[: args.lexical_topics_per_query]:
            lexical_topic_candidates.add(str(row["id"]))
        for sec in lex.get("matched_sections", []) or []:
            if sec.get("topicId"):
                lexical_topic_candidates.add(str(sec["topicId"]))
        for tbl in lex.get("matched_tables", []) or []:
            if tbl.get("parentTopicId"):
                lexical_topic_candidates.add(str(tbl["parentTopicId"]))
    topic_pool |= lexical_topic_candidates

    all_topic_ids = [
        str(r[0])
        for r in fts_conn.execute(
            "SELECT DISTINCT entity_id FROM fts_docs WHERE kind IN (1, 3) ORDER BY entity_id"
        )
    ]
    all_topic_set = set(all_topic_ids)
    topic_pool &= all_topic_set
    remaining_topics = [t for t in all_topic_ids if t not in topic_pool]
    rng = random.Random(args.seed)
    random_topic_sample = set(
        rng.sample(remaining_topics, min(args.topic_distractors, len(remaining_topics)))
    )
    topic_pool |= random_topic_sample

    # ------------------------------------------------------------------
    # Build document pool (kind 1 sections, kind 2 tables, kind 3 calcs).
    # ------------------------------------------------------------------
    doc_pool: set[int] = set()
    doc_pool.update(section_pair_map.values())

    # Target topics' kind 3 docs (calculator/narrative full docs).
    if target_topic_ids:
        placeholders = ",".join("?" for _ in sorted(target_topic_ids))
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 3 AND entity_id IN ({placeholders})",
            sorted(target_topic_ids),
        ):
            doc_pool.add(int(row[0]))

    # Target table doc rows.
    if target_table_ids:
        placeholders = ",".join("?" for _ in sorted(target_table_ids))
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 2 AND entity_id IN ({placeholders})",
            sorted(target_table_ids),
        ):
            doc_pool.add(int(row[0]))

    # Full non-empty section outline for pinpoint topics.
    pinpoint_doc_count = 0
    if PINPOINT_TOPICS:
        placeholders = ",".join("?" for _ in PINPOINT_TOPICS)
        rows = fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 1 AND entity_id IN ({placeholders}) "
            f"AND length(trim(coalesce(body, ''))) > 0",
            PINPOINT_TOPICS,
        ).fetchall()
        pinpoint_doc_count = len(rows)
        doc_pool.update(int(r[0]) for r in rows)

    # Lexical candidates: matched sections + matched tables + kind-2 FTS hits.
    lexical_section_candidates: set[tuple[str, str]] = set()
    for q in QUERIES:
        lex = lexical_results[q["id"]]
        secs = (lex.get("matched_sections") or [])[: args.lexical_sections_per_query]
        for sec in secs:
            if sec.get("topicId") and sec.get("sectionId"):
                lexical_section_candidates.add(
                    (str(sec["topicId"]), str(sec["sectionId"]))
                )
        for tbl in lex.get("matched_tables") or []:
            if tbl.get("graphicId"):
                found = fts_conn.execute(
                    "SELECT id FROM fts_docs WHERE kind = 2 AND entity_id = ?",
                    (str(tbl["graphicId"]),),
                ).fetchone()
                if found:
                    doc_pool.add(int(found[0]))
    if lexical_section_candidates:
        pair_map = _lookup_section_doc_ids(
            fts_conn, sorted(lexical_section_candidates)
        )
        doc_pool.update(pair_map.values())

    # Table lexical candidates from direct kind-2 FTS rankings.
    lexical_table_ids: set[str] = set()
    for q in QUERIES:
        for hit in lexical_table_hits.get(q["id"], [])[: args.lexical_tables_per_query]:
            if hit.get("entity_id") is not None:
                lexical_table_ids.add(str(hit["entity_id"]))
        for tbl in lexical_results[q["id"]].get("matched_tables") or []:
            if tbl.get("graphicId"):
                lexical_table_ids.add(str(tbl["graphicId"]))
    if lexical_table_ids:
        placeholders = ",".join("?" for _ in lexical_table_ids)
        for row in fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE kind = 2 AND entity_id IN ({placeholders})",
            sorted(lexical_table_ids),
        ):
            doc_pool.add(int(row[0]))

    # Seeded random distractors by kind.
    existing_doc_ids = set(doc_pool)

    def _sample_doc_ids(where_sql: str, count: int, seed_offset: int) -> list[int]:
        if count <= 0:
            return []
        rows = fts_conn.execute(
            f"SELECT id FROM fts_docs WHERE {where_sql} ORDER BY id"
        ).fetchall()
        pool = [int(r[0]) for r in rows if int(r[0]) not in existing_doc_ids]
        local_rng = random.Random(args.seed + seed_offset)
        return local_rng.sample(pool, min(count, len(pool)))

    random_docs = _sample_doc_ids(
        "kind = 1 AND length(trim(coalesce(body, ''))) > 80",
        args.doc_distractors,
        seed_offset=11,
    )
    doc_pool.update(random_docs)
    existing_doc_ids = set(doc_pool)
    random_tables = _sample_doc_ids("kind = 2", args.table_distractors, seed_offset=12)
    doc_pool.update(random_tables)
    existing_doc_ids = set(doc_pool)
    random_calcs = _sample_doc_ids("kind = 3", args.calc_distractors, seed_offset=13)
    doc_pool.update(random_calcs)

    # Count pool composition by kind.
    kind_counts: dict[str, int] = {"1": 0, "2": 0, "3": 0}
    sorted_doc_ids = sorted(doc_pool)
    for start in range(0, len(sorted_doc_ids), 400):
        chunk = sorted_doc_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        for row in fts_conn.execute(
            f"SELECT kind, COUNT(*) AS c FROM fts_docs "
            f"WHERE id IN ({placeholders}) GROUP BY kind",
            chunk,
        ):
            kind_counts[str(row["kind"])] = (
                kind_counts.get(str(row["kind"]), 0) + int(row["c"])
            )

    sorted_topic_ids = sorted(
        topic_pool, key=lambda x: (int(x) if x.isdigit() else 0, x)
    )

    topic_ids_file = out_dir / "topic_ids.json"
    doc_ids_file = out_dir / "doc_ids.json"
    topic_ids_file.write_text(json.dumps(sorted_topic_ids, indent=2), encoding="utf-8")
    doc_ids_file.write_text(json.dumps(sorted_doc_ids, indent=2), encoding="utf-8")

    manifest = {
        "created_at": datetime.now(timezone.utc).isoformat(),
        "seed": args.seed,
        "query_count": len(QUERIES),
        "topic_pool_size": len(sorted_topic_ids),
        "doc_pool_size": len(sorted_doc_ids),
        "topic_pool_breakdown": {
            "target_topics": len(target_topic_ids),
            "diagnostic_topics": len(diagnostic_topic_ids),
            "table_parent_topics": len(table_parent_topics),
            "lexical_topic_candidates": len(lexical_topic_candidates),
            "random_topic_distractors": len(random_topic_sample),
        },
        "doc_pool_breakdown": {
            "by_kind": kind_counts,
            "target_sections": len(section_pair_map),
            "pinpoint_topic_sections": pinpoint_doc_count,
            "lexical_section_candidates": len(lexical_section_candidates),
            "lexical_tables": len(lexical_table_ids),
            "random_docs": len(random_docs),
            "random_tables": len(random_tables),
            "random_calcs": len(random_calcs),
        },
        "pinpoint_topics": PINPOINT_TOPICS,
        "topic_ids_file": str(topic_ids_file),
        "doc_ids_file": str(doc_ids_file),
    }
    (out_dir / "pool_manifest.json").write_text(
        json.dumps(manifest, indent=2), encoding="utf-8"
    )
    print(
        f"[prepare] topic pool: {len(sorted_topic_ids)} topics "
        f"(targets={len(target_topic_ids)}, lexical={len(lexical_topic_candidates)}, "
        f"random={len(random_topic_sample)})",
        flush=True,
    )
    print(
        f"[prepare] doc pool: {len(sorted_doc_ids)} docs "
        f"(kind1={kind_counts['1']}, kind2={kind_counts['2']}, kind3={kind_counts['3']}; "
        f"pinpoint={pinpoint_doc_count}, lexical_sections={len(lexical_section_candidates)}, "
        f"lexical_tables={len(lexical_table_ids)}, random_docs={len(random_docs)}, "
        f"random_tables={len(random_tables)}, random_calcs={len(random_calcs)})",
        flush=True,
    )
    print(f"[prepare] wrote {topic_ids_file} and {doc_ids_file}", flush=True)

    # Print a compact lexical baseline preview for query design sanity.
    if args.preview_lexical:
        print("\nLexical topic baseline preview (rank of primary target):")
        for q in QUERIES:
            if not q["topic_targets"]:
                continue
            lex = lexical_results[q["id"]]
            ids = [str(r["id"]) for r in lex.get("results", [])]
            ranks = _rank_of_targets(ids, q["topic_targets"])
            print(
                f"  {q['id']:<30} match={lex.get('match_type','?'):<16} "
                f"ranks={ranks} top1={ids[0] if ids else None}",
                flush=True,
            )
    return 0


# ---------------------------------------------------------------------------
# Evaluation run
# ---------------------------------------------------------------------------

def _load_index(index_path: Path) -> dict[str, Any]:
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")
    conn = sqlite3.connect(str(index_path))
    conn.row_factory = sqlite3.Row
    meta = read_meta(conn)

    topic_rows = conn.execute(
        "SELECT topic_id, topic_subtype, title, dim, scale, vector FROM topic_embeddings ORDER BY topic_id"
    ).fetchall()
    doc_rows = conn.execute(
        "SELECT kind, entity_id, section_id, chunk_idx, topic_subtype, topic_title, "
        "heading, dim, scale, vector FROM doc_embeddings ORDER BY kind, entity_id, section_id, chunk_idx"
    ).fetchall()

    if not topic_rows:
        raise ValueError("Index contains no topic_embeddings")
    index_dim = int(topic_rows[0]["dim"])
    topic_ids = [str(r["topic_id"]) for r in topic_rows]
    topic_titles = {str(r["topic_id"]): str(r["title"]) for r in topic_rows}
    topic_subtypes = {str(r["topic_id"]): str(r["topic_subtype"]) for r in topic_rows}
    topic_vectors = np.stack(
        [
            dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"]))
            for r in topic_rows
        ],
        axis=0,
    ).astype(np.float32)
    topic_vectors = normalize_matrix(topic_vectors)

    # Support mixed-dim indexes by storing doc vectors per-dim in separate matrices.
    doc_meta: list[dict[str, Any]] = []
    doc_dim_groups: dict[int, list[int]] = {}
    doc_raw_vecs: dict[int, np.ndarray] = {}
    for idx, row in enumerate(doc_rows):
        dim = int(row["dim"])
        eid = str(row["entity_id"])
        raw_title = str(row["topic_title"])
        doc_meta.append(
            {
                "chunk_idx": int(row["chunk_idx"]),
                "kind": int(row["kind"]),
                "entity_id": eid,
                "section_id": row["section_id"] or None,
                "topic_subtype": str(row["topic_subtype"]),
                "topic_title": raw_title or topic_titles.get(eid, ""),
                "heading": str(row["heading"]),
                "dim": dim,
            }
        )
        doc_dim_groups.setdefault(dim, []).append(idx)
        doc_raw_vecs[idx] = dequantize_int8(bytes(row["vector"]), float(row["scale"]), dim)

    uniform_dim = len(doc_dim_groups) <= 1
    if uniform_dim:
        doc_vectors = (
            normalize_matrix(np.stack([doc_raw_vecs[i] for i in range(len(doc_rows))], axis=0).astype(np.float32))
            if doc_rows
            else np.zeros((0, index_dim), dtype=np.float32)
        )
    else:
        doc_vectors = np.zeros((0, index_dim), dtype=np.float32)

    section_lookup: dict[tuple[str, str], int] = {}
    table_lookup: dict[str, int] = {}
    sections_by_topic: dict[str, list[int]] = {}
    table_indices: list[int] = []
    for idx, m in enumerate(doc_meta):
        if m["kind"] == 1 and m["section_id"]:
            sid = str(m["section_id"])
            if m["chunk_idx"] == 0:
                section_lookup[(m["entity_id"], sid)] = idx
            sections_by_topic.setdefault(m["entity_id"], []).append(idx)
        elif m["kind"] == 2:
            if m["chunk_idx"] == 0:
                table_lookup[m["entity_id"]] = idx
            table_indices.append(idx)

    conn.close()
    return {
        "path": index_path,
        "meta": meta,
        "index_dim": index_dim,
        "uniform_dim": uniform_dim,
        "topic_ids": topic_ids,
        "topic_titles": topic_titles,
        "topic_subtypes": topic_subtypes,
        "topic_vectors": topic_vectors,
        "doc_meta": doc_meta,
        "doc_vectors": doc_vectors,
        "section_lookup": section_lookup,
        "table_lookup": table_lookup,
        "sections_by_topic": sections_by_topic,
        "table_indices": table_indices,
    }


def _sorted_semantic_ranking(
    vectors: np.ndarray,
    ids: Sequence[str],
    query_vec: np.ndarray,
) -> tuple[list[str], np.ndarray]:
    """Return semantic ranking (descending cosine) and the score array."""
    if vectors.shape[0] == 0:
        return [], np.zeros((0,), dtype=np.float32)
    scores = vectors @ query_vec.astype(np.float32)
    # Stable sort so equal scores keep deterministic ID order.
    order = np.argsort(-scores, kind="mergesort")
    ranked = [ids[int(i)] for i in order]
    return ranked, scores[order]


def _query_dim_vectors(index: dict[str, Any], dim: int) -> tuple[np.ndarray, np.ndarray]:
    return (
        truncate_mrl(index["topic_vectors"], dim),
        truncate_mrl(index["doc_vectors"], dim) if index["doc_vectors"].size else index["doc_vectors"],
    )


def _run_eval(args: argparse.Namespace) -> int:
    index = _load_index(args.index)
    meta = index["meta"]
    index_dim = int(meta.get("dim", index["index_dim"]))
    index_runtime = meta.get("runtime", "onnx")

    requested_dims = [int(d) for d in str(args.dims).split(",") if d.strip()]
    dims: list[int] = []
    for d in requested_dims:
        if d not in SUPPORTED_DIMS:
            raise ValueError(f"Unsupported dim {d}; expected subset of {SUPPORTED_DIMS}")
        if d <= index_dim:
            dims.append(d)
    if not dims:
        raise ValueError(f"No requested dims <= index_dim ({index_dim})")
    if index_dim < 768 and 768 in requested_dims:
        print(f"[eval] note: index dim={index_dim}; truncating evaluation dims to {dims}", flush=True)

    runtime = args.runtime or (index_runtime if index_runtime in ("onnx", "litert") else "onnx")
    print(
        f"[eval] index={args.index} topics={len(index['topic_ids'])} "
        f"docs={len(index['doc_meta'])} tables={len(index['table_indices'])} "
        f"index_dim={index_dim} runtime={runtime} dims={dims}",
        flush=True,
    )

    # Embed queries once with the same runtime family used for the index.
    t_embed = time.time()
    embedder = create_embedder(
        runtime,
        backend=args.backend,
        threads=args.threads,
        max_seq_len=args.max_seq_len,
        model_path=args.model_path,
        onnx_dir=args.onnx_dir,
        litert_cache_dir=args.litert_cache_dir,
    )
    try:
        query_texts = [format_query(q["query"]) for q in QUERIES]
        query_embed_768 = embedder.embed_texts(query_texts, batch_size=32)
    finally:
        embedder.close()
    query_vec_by_id = {
        q["id"]: query_embed_768[idx] for idx, q in enumerate(QUERIES)
    }
    print(
        f"[eval] embedded {len(QUERIES)} queries in {time.time() - t_embed:.1f}s",
        flush=True,
    )

    topic_matrix = index["topic_vectors"]
    doc_matrix = index["doc_vectors"]
    topic_ids = index["topic_ids"]
    topic_titles = index["topic_titles"]
    doc_meta = index["doc_meta"]
    doc_vectors_by_dim: dict[int, np.ndarray] = {}
    topic_vectors_by_dim: dict[int, np.ndarray] = {}
    query_vecs_by_dim: dict[int, dict[str, np.ndarray]] = {}
    for dim in dims:
        t_vecs, d_vecs = _query_dim_vectors(index, dim)
        topic_vectors_by_dim[dim] = t_vecs
        doc_vectors_by_dim[dim] = d_vecs
        query_vecs_by_dim[dim] = {
            q["id"]: truncate_mrl(query_vec_by_id[q["id"]][None, :], dim)[0]
            for q in QUERIES
        }

    db = ClinRefDatabase()
    lexical_results = {
        q["id"]: _lexical_search(db, q["query"], limit=50) for q in QUERIES
    }
    lexical_table_results = {
        q["id"]: _lexical_table_search(db, q["query"], limit=50)
        for q in QUERIES
        if q.get("table_targets")
    }
    print("[eval] computed lexical baseline rankings", flush=True)

    # ------------------------------------------------------------------
    # Topic retrieval evaluation
    # ------------------------------------------------------------------
    topic_queries = [
        q for q in QUERIES if q["topic_targets"] and q["category"] in TOPIC_QUERY_CATEGORIES
    ]
    topic_query_results: list[dict[str, Any]] = []
    topic_metric_lists: dict[str, dict[str, list[dict[str, Any]]]] = {
        "lexical_full": {},
        **{f"{dim}|semantic_pool": {} for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": {}
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }

    for q in topic_queries:
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        lex_metrics = compute_metrics(lex_ids, q["topic_targets"])
        topic_metric_lists["lexical_full"].setdefault(q["category"], []).append(
            lex_metrics
        )
        topic_metric_lists["lexical_full"].setdefault("__all__", []).append(
            lex_metrics
        )
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            sem_ranked, sem_scores = _sorted_semantic_ranking(
                topic_vectors_by_dim[dim], topic_ids, qvec
            )
            sem_metrics = compute_metrics(sem_ranked, q["topic_targets"])
            topic_metric_lists[f"{dim}|semantic_pool"].setdefault(
                q["category"], []
            ).append(sem_metrics)
            topic_metric_lists[f"{dim}|semantic_pool"].setdefault(
                "__all__", []
            ).append(sem_metrics)
            variant_rankings = hybrid_rrf_variants(lex_ids, sem_ranked)
            variant_metrics: dict[str, Any] = {}
            for variant in HYBRID_VARIANTS:
                metrics = compute_metrics(
                    variant_rankings[variant], q["topic_targets"]
                )
                variant_metrics[variant] = metrics
                topic_metric_lists[f"{dim}|hybrid|{variant}"].setdefault(
                    q["category"], []
                ).append(metrics)
                topic_metric_lists[f"{dim}|hybrid|{variant}"].setdefault(
                    "__all__", []
                ).append(metrics)
            balanced_ids = variant_rankings["balanced"]
            sem_top5 = [
                {
                    "id": tid,
                    "title": topic_titles.get(tid, ""),
                    "score": float(round(float(sem_scores[i]), 4)),
                }
                for i, tid in enumerate(sem_ranked[:5])
            ]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": sem_top5,
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        topic_query_results.append(
            {
                "id": q["id"],
                "category": q["category"],
                "query": q["query"],
                "topic_targets": q["topic_targets"],
                "diagnostic_topics": q["diagnostic_topics"],
                "lexical_full": {
                    "match_type": lex.get("match_type"),
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_ids, 5),
                    "matched_section_count": len(lex.get("matched_sections") or []),
                    "matched_table_count": len(lex.get("matched_tables") or []),
                },
                "dimensions": dim_results,
            }
        )

    def _topic_summary_for_subset(categories: Sequence[str]) -> dict[str, Any]:
        cats = list(categories)
        cat_metrics: dict[str, list[dict[str, Any]]] = {}
        for method, by_cat in topic_metric_lists.items():
            merged: list[dict[str, Any]] = []
            for cat in cats:
                merged.extend(by_cat.get(cat, []))
            cat_metrics[method] = merged
        overall = {
            "n_queries": len(cat_metrics["lexical_full"]),
            "lexical_full": _aggregate_metrics(cat_metrics["lexical_full"]),
            "dimensions": {},
        }
        for dim in dims:
            variants = {
                variant: _aggregate_metrics(
                    cat_metrics[f"{dim}|hybrid|{variant}"]
                )
                for variant in HYBRID_VARIANTS
            }
            overall["dimensions"][str(dim)] = {
                "semantic_pool": _aggregate_metrics(
                    cat_metrics[f"{dim}|semantic_pool"]
                ),
                "hybrid_rrf": variants["balanced"],
                "hybrid_variants": variants,
            }
        return overall

    topic_summary = {
        "positive_overall": _topic_summary_for_subset(TOPIC_QUERY_CATEGORIES),
        "by_category": {
            cat: _topic_summary_for_subset([cat])
            for cat in TOPIC_QUERY_CATEGORIES
        },
        "queries": topic_query_results,
    }

    # ------------------------------------------------------------------
    # Table graphics retrieval evaluation
    # ------------------------------------------------------------------
    table_queries = [q for q in QUERIES if q.get("table_targets")]
    table_ids_in_index = [m["entity_id"] for m in doc_meta if m["kind"] == 2]
    table_pool_indices = index["table_indices"]
    table_meta = [doc_meta[idx] for idx in table_pool_indices]
    table_entity_ids = [m["entity_id"] for m in table_meta]
    table_titles = {m["entity_id"]: m["topic_title"] for m in table_meta}
    table_query_results: list[dict[str, Any]] = []
    table_metric_lists: dict[str, list[dict[str, Any]]] = {
        "lexical_fts_full": [],
        **{f"{dim}|semantic_pool": [] for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": []
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }

    for q in table_queries:
        hits = lexical_table_results.get(q["id"], [])
        lex_table_ids = [str(h["entity_id"]) for h in hits]
        lex_metrics = compute_metrics(lex_table_ids, q["table_targets"])
        table_metric_lists["lexical_fts_full"].append(lex_metrics)
        # Also record whether production searchTopics surfaced the table.
        matched_tables = [
            str(t["graphicId"])
            for t in (lexical_results[q["id"]].get("matched_tables") or [])
            if t.get("graphicId")
        ]
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            if table_pool_indices:
                table_vecs = doc_vectors_by_dim[dim][table_pool_indices]
                sem_ranked, sem_scores = _sorted_semantic_ranking(
                    table_vecs, table_entity_ids, qvec
                )
            else:
                sem_ranked, sem_scores = [], np.zeros((0,), dtype=np.float32)
            sem_metrics = compute_metrics(sem_ranked, q["table_targets"])
            variant_rankings = hybrid_rrf_variants(lex_table_ids, sem_ranked)
            variant_metrics = {
                variant: compute_metrics(
                    variant_rankings[variant], q["table_targets"]
                )
                for variant in HYBRID_VARIANTS
            }
            table_metric_lists[f"{dim}|semantic_pool"].append(sem_metrics)
            for variant in HYBRID_VARIANTS:
                table_metric_lists[f"{dim}|hybrid|{variant}"].append(
                    variant_metrics[variant]
                )
            balanced_ids = variant_rankings["balanced"]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": [
                        {
                            "id": tid,
                            "title": table_titles.get(tid, ""),
                            "score": float(round(float(sem_scores[i]), 4)),
                        }
                        for i, tid in enumerate(sem_ranked[:5])
                    ],
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        table_query_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "table_targets": q["table_targets"],
                "lexical_fts_full": {
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_table_ids, 5),
                    "search_topics_matched_tables": matched_tables,
                    "search_topics_rank": _rank_of_targets(
                        matched_tables, q["table_targets"]
                    ),
                },
                "dimensions": dim_results,
            }
        )

    table_summary = {
        "pool_size": len(table_entity_ids),
        "overall": {
            "n_queries": len(table_queries),
            "lexical_fts_full": _aggregate_metrics(
                table_metric_lists["lexical_fts_full"]
            ),
            "dimensions": {
                str(dim): {
                    "semantic_pool": _aggregate_metrics(
                        table_metric_lists[f"{dim}|semantic_pool"]
                    ),
                    "hybrid_rrf": _aggregate_metrics(
                        table_metric_lists[f"{dim}|hybrid|balanced"]
                    ),
                    "hybrid_variants": {
                        variant: _aggregate_metrics(
                            table_metric_lists[f"{dim}|hybrid|{variant}"]
                        )
                        for variant in HYBRID_VARIANTS
                    },
                }
                for dim in dims
            },
        },
        "queries": table_query_results,
    }

    # ------------------------------------------------------------------
    # Topic-scoped section pinpointing evaluation
    # ------------------------------------------------------------------
    section_queries = [q for q in QUERIES if q.get("section_target")]
    section_query_results: list[dict[str, Any]] = []
    section_metric_lists: dict[str, list[dict[str, Any]]] = {
        "lexical_topic_scoped": [],
        **{f"{dim}|semantic_pool": [] for dim in dims},
        **{
            f"{dim}|hybrid|{variant}": []
            for dim in dims
            for variant in HYBRID_VARIANTS
        },
    }
    for q in section_queries:
        sec = q["section_target"]
        topic_id = str(sec["topic_id"])
        target_groups = [list(sec["section_ids"])]
        scoped = db.search_topic_sections_fts(
            topic_id,
            q["query"],
            search_query=q["query"],
            limit=100,
        )
        lex_section_ids = [str(item.get("sectionId")) for item in scoped if item.get("sectionId")]
        lex_metrics = compute_metrics(lex_section_ids, target_groups)
        section_metric_lists["lexical_topic_scoped"].append(lex_metrics)

        topic_section_indices = index["sections_by_topic"].get(topic_id, [])
        section_ids_for_topic = [
            str(doc_meta[idx]["section_id"]) for idx in topic_section_indices
        ]
        section_id_to_meta = {
            str(doc_meta[idx]["section_id"]): doc_meta[idx]
            for idx in topic_section_indices
        }
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            if topic_section_indices:
                sec_vecs = doc_vectors_by_dim[dim][topic_section_indices]
                sem_ranked, sem_scores = _sorted_semantic_ranking(
                    sec_vecs, section_ids_for_topic, qvec
                )
            else:
                sem_ranked, sem_scores = [], np.zeros((0,), dtype=np.float32)
            sem_metrics = compute_metrics(sem_ranked, target_groups)
            variant_rankings = hybrid_rrf_variants(
                lex_section_ids, sem_ranked, balanced_lex_k=8
            )
            variant_metrics = {
                variant: compute_metrics(
                    variant_rankings[variant], target_groups
                )
                for variant in HYBRID_VARIANTS
            }
            section_metric_lists[f"{dim}|semantic_pool"].append(sem_metrics)
            for variant in HYBRID_VARIANTS:
                section_metric_lists[f"{dim}|hybrid|{variant}"].append(
                    variant_metrics[variant]
                )
            balanced_ids = variant_rankings["balanced"]
            dim_results[str(dim)] = {
                "semantic_pool": {
                    "metrics": sem_metrics,
                    "top5": [
                        {
                            "section_id": sid,
                            "heading": section_id_to_meta.get(sid, {}).get("heading", ""),
                            "score": float(round(float(sem_scores[i]), 4)),
                        }
                        for i, sid in enumerate(sem_ranked[:5])
                    ],
                },
                "hybrid_rrf": {
                    "metrics": variant_metrics["balanced"],
                    "top5": _short_list(balanced_ids, 5),
                },
                "hybrid_variants": {
                    variant: {"metrics": variant_metrics[variant]}
                    for variant in HYBRID_VARIANTS
                },
            }
        section_query_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "topic_id": topic_id,
                "section_targets": target_groups,
                "topic_section_pool_size": len(section_ids_for_topic),
                "lexical_topic_scoped": {
                    "metrics": lex_metrics,
                    "top5": _short_list(lex_section_ids, 5),
                },
                "dimensions": dim_results,
            }
        )

    section_summary = {
        "overall": {
            "n_queries": len(section_queries),
            "lexical_topic_scoped": _aggregate_metrics(
                section_metric_lists["lexical_topic_scoped"]
            ),
            "dimensions": {
                str(dim): {
                    "semantic_pool": _aggregate_metrics(
                        section_metric_lists[f"{dim}|semantic_pool"]
                    ),
                    "hybrid_rrf": _aggregate_metrics(
                        section_metric_lists[f"{dim}|hybrid|balanced"]
                    ),
                    "hybrid_variants": {
                        variant: _aggregate_metrics(
                            section_metric_lists[f"{dim}|hybrid|{variant}"]
                        )
                        for variant in HYBRID_VARIANTS
                    },
                }
                for dim in dims
            },
        },
        "queries": section_query_results,
    }

    # ------------------------------------------------------------------
    # Abstention / negative-query calibration
    # ------------------------------------------------------------------
    negative_queries = [q for q in QUERIES if q.get("expect_abstain")]
    positive_topic_queries = topic_queries
    negative_results: list[dict[str, Any]] = []
    positive_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}
    negative_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}
    positive_target_scores_by_dim: dict[int, list[float]] = {dim: [] for dim in dims}

    for q in positive_topic_queries:
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            scores = topic_vectors_by_dim[dim] @ qvec
            positive_scores_by_dim[dim].append(float(np.max(scores)))
            target_ids = {str(t) for group in q["topic_targets"] for t in group}
            target_scores = [
                float(scores[i])
                for i, tid in enumerate(topic_ids)
                if tid in target_ids
            ]
            positive_target_scores_by_dim[dim].append(
                max(target_scores) if target_scores else float("nan")
            )

    for q in negative_queries:
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        dim_results: dict[str, Any] = {}
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            scores = topic_vectors_by_dim[dim] @ qvec
            top_idx = int(np.argmax(scores))
            max_sim = float(scores[top_idx])
            negative_scores_by_dim[dim].append(max_sim)
            dim_results[str(dim)] = {
                "max_topic_similarity": round(max_sim, 4),
                "top_topic": {
                    "id": topic_ids[top_idx],
                    "title": topic_titles.get(topic_ids[top_idx], ""),
                },
            }
        negative_results.append(
            {
                "id": q["id"],
                "query": q["query"],
                "lexical": {
                    "match_type": lex.get("match_type"),
                    "result_count": len(lex_ids),
                    "top1": (
                        {
                            "id": lex_ids[0],
                            "title": lex["results"][0].get("title", ""),
                        }
                        if lex_ids
                        else None
                    ),
                    "spurious_hit": bool(lex_ids)
                    or str(lex.get("match_type", "empty")) != "empty",
                },
                "dimensions": dim_results,
            }
        )

    abstention: dict[str, Any] = {
        "lexical_negative_spurious_rate": (
            sum(1 for r in negative_results if r["lexical"]["spurious_hit"])
            / len(negative_results)
            if negative_results
            else 0.0
        ),
        "dimensions": {},
        "queries": negative_results,
    }
    for dim in dims:
        pos = positive_scores_by_dim[dim]
        neg = negative_scores_by_dim[dim]
        drain = [v for v in positive_target_scores_by_dim[dim] if not math.isnan(v)]
        abstention["dimensions"][str(dim)] = {
            "positive_max_sim_quantiles": _quantiles(pos),
            "positive_target_sim_quantiles": _quantiles(drain),
            "negative_max_sim_quantiles": _quantiles(neg),
            "roc_auc_max_sim": _roc_auc(pos, neg),
            "best_threshold": _best_threshold(pos, neg),
        }

    # ------------------------------------------------------------------
    # Negation diagnostics
    # ------------------------------------------------------------------
    negation_diagnostics: list[dict[str, Any]] = []
    for q in QUERIES:
        if q["category"] != "negation":
            continue
        lex = lexical_results[q["id"]]
        lex_ids = [str(r["id"]) for r in lex.get("results", [])]
        tracked_ids = sorted(
            {str(t) for group in q["topic_targets"] for t in group}
            | set(q["diagnostic_topics"])
        )
        entry: dict[str, Any] = {
            "id": q["id"],
            "query": q["query"],
            "notes": q["notes"],
            "tracked_topics": {
                tid: {
                    "title": topic_titles.get(tid, ""),
                    "lexical_rank": (
                        lex_ids.index(tid) + 1 if tid in lex_ids else None
                    ),
                }
                for tid in tracked_ids
            },
            "dimensions": {},
        }
        for dim in dims:
            qvec = query_vecs_by_dim[dim][q["id"]]
            sem_ranked, sem_scores = _sorted_semantic_ranking(
                topic_vectors_by_dim[dim], topic_ids, qvec
            )
            sem_rank_lookup = {tid: i + 1 for i, tid in enumerate(sem_ranked)}
            hybrid_ids = reciprocal_rank_fusion(lex_ids, sem_ranked)
            hyb_rank_lookup = {tid: i + 1 for i, tid in enumerate(hybrid_ids)}
            entry["dimensions"][str(dim)] = {
                "semantic_ranks": {
                    tid: sem_rank_lookup.get(tid) for tid in tracked_ids
                },
                "hybrid_ranks": {
                    tid: hyb_rank_lookup.get(tid) for tid in tracked_ids
                },
                "semantic_top5": [
                    {
                        "id": tid,
                        "title": topic_titles.get(tid, ""),
                        "score": float(round(float(sem_scores[i]), 4)),
                    }
                    for i, tid in enumerate(sem_ranked[:5])
                ],
                "hybrid_top5": _short_list(hybrid_ids, 5),
            }
        negation_diagnostics.append(entry)

    # ------------------------------------------------------------------
    # Assemble output and print summary
    # ------------------------------------------------------------------
    topics_by_kind = {
        "kind1_sections": sum(1 for m in doc_meta if m["kind"] == 1),
        "kind2_tables": sum(1 for m in doc_meta if m["kind"] == 2),
        "kind3_calc_narrative": sum(1 for m in doc_meta if m["kind"] == 3),
    }
    result = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "config": {
            "index": str(args.index),
            "index_size_bytes": args.index.stat().st_size,
            "index_meta": meta,
            "runtime": runtime,
            "dims_evaluated": dims,
            "rrf_k": RRF_K,
            "query_count": len(QUERIES),
            "topic_count_in_index": len(topic_ids),
            "doc_count_in_index": len(doc_meta),
            "doc_counts_by_kind": topics_by_kind,
            "table_pool_size": len(table_entity_ids),
            "pinpoint_topics": PINPOINT_TOPICS,
        },
        "topic_retrieval": topic_summary,
        "table_retrieval": table_summary,
        "section_pinpointing": section_summary,
        "abstention": abstention,
        "negation_diagnostics": negation_diagnostics,
    }

    out_json = Path(args.out_json)
    out_json.parent.mkdir(parents=True, exist_ok=True)
    out_json.write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf-8")

    # ---- stdout summary ----
    def _fmt_metrics(m: dict[str, Any]) -> str:
        if not m or m.get("n", 0) == 0:
            return "n=0"
        return (
            f"R@1={m['hit@1']:.2f} R@3={m['hit@3']:.2f} "
            f"R@5={m['hit@5']:.2f} R@10={m['hit@10']:.2f} MRR={m['mrr@10']:.2f}"
        )

    print("\n=== Topic retrieval (positive queries, n=%d) ===" % topic_summary["positive_overall"]["n_queries"])
    print("  lexical_full :", _fmt_metrics(topic_summary["positive_overall"]["lexical_full"]))
    for dim in dims:
        block = topic_summary["positive_overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )
    primary_dim = str(dims[0])
    print(f"\n  By category (dim={primary_dim}):")
    for cat in TOPIC_QUERY_CATEGORIES:
        c = topic_summary["by_category"][cat]
        lex_m = c["lexical_full"]
        sem_m = c["dimensions"][primary_dim]["semantic_pool"]
        hyb_m = c["dimensions"][primary_dim]["hybrid_rrf"]
        print(
            f"    {cat:<16} n={c['n_queries']:<2} lex={_fmt_metrics(lex_m)} | "
            f"d{primary_dim} sem={_fmt_metrics(sem_m)} | hybrid={_fmt_metrics(hyb_m)}"
        )

    print("\n=== Table graphics retrieval (n=%d, table pool=%d) ===" % (len(table_queries), len(table_entity_ids)))
    print("  lexical_fts_full :", _fmt_metrics(table_summary["overall"]["lexical_fts_full"]))
    for dim in dims:
        block = table_summary["overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )

    print("\n=== Topic-scoped section pinpointing (n=%d) ===" % len(section_queries))
    print("  lexical_topic_scoped :", _fmt_metrics(section_summary["overall"]["lexical_topic_scoped"]))
    for dim in dims:
        block = section_summary["overall"]["dimensions"][str(dim)]
        print(f"  dim={dim} semantic_pool :", _fmt_metrics(block["semantic_pool"]))
        print(f"  dim={dim} hybrid_rrf    :", _fmt_metrics(block["hybrid_rrf"]))
        for variant in HYBRID_VARIANTS:
            if variant == "balanced":
                continue
            print(
                f"  dim={dim} hybrid[{variant:<14}] :",
                _fmt_metrics(block["hybrid_variants"][variant]),
            )

    print("\n=== Abstention calibration (n_pos=%d, n_neg=%d) ===" % (len(positive_topic_queries), len(negative_queries)))
    print(f"  lexical negative spurious hit rate: {abstention['lexical_negative_spurious_rate']:.2f}")
    for dim in dims:
        block = abstention["dimensions"][str(dim)]
        print(
            f"  dim={dim}: pos_max median={block['positive_max_sim_quantiles']['median']:.3f} "
            f"min={block['positive_max_sim_quantiles']['min']:.3f} | "
            f"neg_max median={block['negative_max_sim_quantiles']['median']:.3f} "
            f"max={block['negative_max_sim_quantiles']['max']:.3f} | "
            f"AUC={block['roc_auc_max_sim']:.3f} | best_thr={block['best_threshold']['threshold']:.3f} "
            f"bal_acc={block['best_threshold']['balanced_accuracy']:.3f}"
        )

    print("\n=== Negation diagnostics ===")
    for entry in negation_diagnostics:
        dim_key = str(dims[0])
        block = entry["dimensions"][dim_key]
        print(f"  {entry['id']}: {entry['query']}")
        print(f"    tracked lexical ranks: { {k: v['lexical_rank'] for k, v in entry['tracked_topics'].items()} }")
        print(f"    dim={dim_key} semantic ranks: {block['semantic_ranks']} hybrid ranks: {block['hybrid_ranks']}")
        print(f"    dim={dim_key} semantic top5: {block['semantic_top5']}")

    print(f"\nWrote full JSON results to {out_json}", flush=True)
    return 0


def _load_full_index_mixed(index_path: Path) -> dict[str, Any]:
    """Load Tier 1 (topics 256-d, tables 768-d, calcs 768-d), UI media (kind=4 256-d),
    and intent prototypes (768-d) in RAM; keep Tier 2 sections (kind=1) on disk via SQLite index.
    """
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")
    conn = sqlite3.connect(str(index_path))
    conn.row_factory = sqlite3.Row
    meta = read_meta(conn)

    # Topics (256-d)
    t_rows = conn.execute(
        "SELECT topic_id, topic_subtype, title, dim, scale, vector "
        "FROM topic_embeddings ORDER BY topic_id"
    ).fetchall()
    topic_ids = [str(r["topic_id"]) for r in t_rows]
    topic_titles = {str(r["topic_id"]): str(r["title"]) for r in t_rows}
    topic_subtypes = {str(r["topic_id"]): str(r["topic_subtype"]) for r in t_rows}
    topic_dim = int(t_rows[0]["dim"])
    topic_vecs = normalize_matrix(
        np.stack(
            [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in t_rows],
            axis=0,
        ).astype(np.float32)
    )

    def _load_kind(kind: int) -> tuple[list[dict[str, Any]], np.ndarray, int]:
        rows = conn.execute(
            "SELECT chunk_idx, entity_id, section_id, topic_subtype, topic_title, "
            "heading, dim, scale, vector FROM doc_embeddings "
            "WHERE kind = ? ORDER BY entity_id, section_id, chunk_idx",
            (kind,),
        ).fetchall()
        if not rows:
            return [], np.zeros((0, 0), dtype=np.float32), 0
        dim = int(rows[0]["dim"])
        items: list[dict[str, Any]] = []
        vecs: list[np.ndarray] = []
        for r in rows:
            eid = str(r["entity_id"])
            items.append(
                {
                    "chunk_idx": int(r["chunk_idx"]),
                    "kind": kind,
                    "entity_id": eid,
                    "section_id": r["section_id"] or None,
                    "topic_subtype": str(r["topic_subtype"]),
                    "topic_title": str(r["topic_title"]) or topic_titles.get(eid, ""),
                    "heading": str(r["heading"]),
                }
            )
            vecs.append(dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])))
        mat = normalize_matrix(np.stack(vecs, axis=0).astype(np.float32))
        return items, mat, dim

    table_items, table_vecs, table_dim = _load_kind(2)
    calc_items, calc_vecs, calc_dim = _load_kind(3)
    media_items, media_vecs, media_dim = _load_kind(4)

    # Intent prototypes (768-d)
    p_rows = conn.execute(
        "SELECT intent_id, label, dim, scale, vector FROM intent_prototypes ORDER BY intent_id"
    ).fetchall()
    intent_ids = [str(r["intent_id"]) for r in p_rows]
    intent_labels = {str(r["intent_id"]): str(r["label"]) for r in p_rows}
    intent_vecs = (
        normalize_matrix(
            np.stack(
                [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in p_rows],
                axis=0,
            ).astype(np.float32)
        )
        if p_rows
        else np.zeros((0, 0), dtype=np.float32)
    )
    intent_dim = int(p_rows[0]["dim"]) if p_rows else 0

    kind1_count = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings WHERE kind = 1").fetchone()[0])

    # Pre-group entity_id -> list of chunk row indices for max-pooling
    def _group_by_entity(items: Sequence[dict[str, Any]]) -> dict[str, list[int]]:
        groups: dict[str, list[int]] = {}
        for idx, m in enumerate(items):
            groups.setdefault(m["entity_id"], []).append(idx)
        return groups

    return {
        "conn": conn,
        "meta": meta,
        "topic_dim": topic_dim,
        "topic_ids": topic_ids,
        "topic_titles": topic_titles,
        "topic_subtypes": topic_subtypes,
        "topic_id_to_idx": {tid: i for i, tid in enumerate(topic_ids)},
        "topic_vecs": topic_vecs,
        "table_dim": table_dim,
        "table_items": table_items,
        "table_vecs": table_vecs,
        "table_groups": _group_by_entity(table_items),
        "calc_dim": calc_dim,
        "calc_items": calc_items,
        "calc_vecs": calc_vecs,
        "calc_groups": _group_by_entity(calc_items),
        "media_dim": media_dim,
        "media_items": media_items,
        "media_vecs": media_vecs,
        "media_groups": _group_by_entity(media_items),
        "intent_ids": intent_ids,
        "intent_labels": intent_labels,
        "intent_vecs": intent_vecs,
        "intent_dim": intent_dim,
        "kind1_count": kind1_count,
    }


def _maxpool_entity_ranking(
    vecs: np.ndarray,
    items: Sequence[dict[str, Any]],
    qvec: np.ndarray,
) -> tuple[list[str], dict[str, float]]:
    """Compute max-pooled cosine score per entity_id across chunk_idx rows."""
    if vecs.shape[0] == 0:
        return [], {}
    scores = vecs @ qvec.astype(np.float32)
    best: dict[str, float] = {}
    for idx, sc in enumerate(scores):
        eid = items[idx]["entity_id"]
        val = float(sc)
        prev = best.get(eid)
        if prev is None or val > prev:
            best[eid] = val
    ordered = sorted(best.items(), key=lambda kv: (-kv[1], kv[0]))
    return [eid for eid, _ in ordered], best


def _query_tier2_sections(
    conn: sqlite3.Connection,
    topic_ids: Sequence[str],
    qvec_256: np.ndarray,
    *,
    section_cache: Optional[dict[str, tuple[list[dict[str, Any]], np.ndarray]]] = None,
) -> list[dict[str, Any]]:
    """Query Tier 2 kind=1 sections scoped by topic_ids, max-pooled per (entity_id, section_id)."""
    best: dict[tuple[str, str], dict[str, Any]] = {}
    for tid in topic_ids:
        cached = section_cache.get(tid) if section_cache is not None else None
        if cached is None:
            rows = conn.execute(
                "SELECT entity_id, section_id, chunk_idx, topic_title, heading, dim, scale, vector "
                "FROM doc_embeddings WHERE kind = 1 AND entity_id = ?",
                (tid,),
            ).fetchall()
            if rows:
                items = [
                    {
                        "entity_id": str(r["entity_id"]),
                        "section_id": str(r["section_id"] or ""),
                        "topic_title": str(r["topic_title"]) or topic_titles.get(str(r["entity_id"]), ""),
                        "heading": str(r["heading"]),
                    }
                    for r in rows
                ]
                mat = normalize_matrix(
                    np.stack(
                        [dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"])) for r in rows],
                        axis=0,
                    ).astype(np.float32)
                )
            else:
                items, mat = [], np.zeros((0, 0), dtype=np.float32)
            if section_cache is not None:
                section_cache[tid] = (items, mat)
        else:
            items, mat = cached
        if mat.shape[0] == 0:
            continue
        scores = mat @ qvec_256.astype(np.float32)
        for idx, sc in enumerate(scores):
            it = items[idx]
            sid = it["section_id"]
            if not sid:
                continue
            key = (it["entity_id"], sid)
            val = float(sc)
            prev = best.get(key)
            if prev is None or val > prev["score"]:
                best[key] = {
                    "topicId": it["entity_id"],
                    "sectionId": sid,
                    "topicTitle": it["topic_title"],
                    "heading": it["heading"],
                    "score": val,
                }
    return sorted(best.values(), key=lambda r: (-r["score"], r["topicId"], r["sectionId"]))



def _calibrated_fuse(
    lex_ids: Sequence[str],
    sem_scores: Mapping[str, float],
    *,
    topic_subtypes: Mapping[str, str],
    topic_titles: Mapping[str, str],
    query_lower: str,
    match_type: str,
    calc_scores: Optional[Mapping[str, float]] = None,
    w_sem: float = 1.0,
    w_lex: float = 0.25,
    pin_exact: bool = True,
    pin_n: int = 2,
    subtype_boost: float = 0.04,
    intent_scores: Optional[Mapping[str, float]] = None,
    calc_boost: float = 0.08,
    dedup_family: bool = False,
    limit: int = 50,
) -> list[str]:
    """Calibrated linear+rank fusion with optional exact-match pinning, subtype tie-breaking,
    calculator score promotion, and Basics/Beyond-the-Basics family dedup.
    """
    lex_rank = {tid: rank for rank, tid in enumerate(lex_ids, start=1)}
    sem_top = sorted(sem_scores.items(), key=lambda kv: -kv[1])[:80]
    pool = set(lex_ids[:50]) | {tid for tid, _ in sem_top}
    if calc_scores:
        pool |= {cid for cid, _ in sorted(calc_scores.items(), key=lambda kv: -kv[1])[:10]}

    # Compute intent cues cleanly (deterministic metadata/keywords + optional prototype cues).
    wants_peds = any(tok in query_lower for tok in ("child", "children", "pediatric", "infant", "neonate", "newborn", "kids", "boy", "girl"))
    wants_adult = "adult" in query_lower
    wants_patient = "patient" in query_lower and "drug information" in query_lower
    wants_clinician_drug = ("drug information" in query_lower and "patient" not in query_lower) or "boxed warning" in query_lower
    wants_calc = any(tok in query_lower for tok in ("score", "calculator", "formula", "index", "criteria", "wells", "curb", "cha2ds2", "padua", "fib-4"))
    if intent_scores:
        if intent_scores.get("pediatric", 0.0) >= 0.42:
            wants_peds = True
        if intent_scores.get("table_criteria", 0.0) >= 0.45:
            wants_calc = True

    scored: list[tuple[float, str]] = []
    for tid in pool:
        s_cos = float(sem_scores.get(tid, 0.0))
        if calc_scores and tid in calc_scores:
            # Blend native 768-d calc cosine when stronger than 256-d topic cosine.
            s_cos = max(s_cos, float(calc_scores[tid]) + (calc_boost if wants_calc else 0.0))
        lr = lex_rank.get(tid)
        s_lex = (1.0 / (10.0 + lr)) * 11.0 if lr is not None else 0.0  # rank 1 -> 1.0, rank 10 -> 0.55
        sub = topic_subtypes.get(tid, "")
        adj = 0.0
        if wants_peds:
            if sub in ("drug_pediatric",):
                adj += subtype_boost * 1.5
            elif sub in ("drug_general", "drug_patient"):
                adj -= subtype_boost * 0.5
        elif wants_adult and sub == "drug_pediatric":
            adj -= subtype_boost
        if wants_patient:
            if sub in ("drug_patient", "medical_patient", "medical_basics"):
                adj += subtype_boost * 1.5
            elif sub == "drug_general":
                adj -= subtype_boost * 0.5
        elif wants_clinician_drug:
            if sub == "drug_general":
                adj += subtype_boost
            elif sub in ("drug_patient", "medical_patient"):
                adj -= subtype_boost * 1.0
        # Slight penalty on consumer leaflets unless query explicitly asks for patient info.
        if not wants_patient and sub in ("drug_patient", "medical_patient"):
            adj -= 0.015
        if wants_calc and sub == "calc_professional":
            adj += subtype_boost * 1.5
        total = w_sem * s_cos + w_lex * s_lex + adj
        scored.append((total, tid))

    scored.sort(key=lambda kv: (-kv[0], kv[1]))
    ranked = [tid for _, tid in scored]

    # Exact-match pinning (only for high-precision unidex hits so cosine never displaces exact drug/calc matches).
    if pin_exact and match_type in ("exact", "title_exact", "prefix_exact") and lex_ids:
        pinned = list(lex_ids[:pin_n])
        ranked = pinned + [tid for tid in ranked if tid not in set(pinned)]

    if dedup_family:
        def _family_key(tid: str) -> str:
            t = topic_titles.get(tid, "").lower()
            for p in ("patient education: ",):
                if t.startswith(p):
                    t = t[len(p):]
            for s in (" (the basics)", " (beyond the basics)", ": drug information", ": patient drug information", ": pediatric drug information"):
                if t.endswith(s):
                    t = t[: -len(s)]
            return t.strip()
        kept: list[str] = []
        deferred: list[str] = []
        seen_fam: set[str] = set()
        for tid in ranked:
            fk = _family_key(tid)
            if fk and fk in seen_fam and len(kept) < 10:
                deferred.append(tid)
            else:
                seen_fam.add(fk)
                kept.append(tid)
        ranked = kept + deferred

    return ranked[:limit]


def _embed_queries_cached(
    queries: Sequence[dict[str, Any]],
    *,
    cache_path: Path,
    runtime: str,
    backend: str,
    threads: int,
    max_seq_len: int,
    model_path: Path,
    onnx_dir: Path,
    litert_cache_dir: Optional[Path],
) -> dict[str, np.ndarray]:
    """Embed all queries for search, question_answering, and classification tasks with disk cache."""
    expected_ids = [q["id"] for q in queries]
    if cache_path.exists():
        data = np.load(str(cache_path), allow_pickle=False)
        cached_ids = list(data["query_ids"].tolist()) if "query_ids" in data else []
        if cached_ids == expected_ids and all(k in data for k in ("search", "question_answering", "classification")):
            print(f"[full-eval] loaded cached query embeddings from {cache_path}", flush=True)
            return {
                "search": data["search"].astype(np.float32),
                "question_answering": data["question_answering"].astype(np.float32),
                "classification": data["classification"].astype(np.float32),
            }

    t0 = time.time()
    embedder = create_embedder(
        runtime,
        backend=backend,
        threads=threads,
        max_seq_len=max_seq_len,
        model_path=model_path,
        onnx_dir=onnx_dir,
        litert_cache_dir=litert_cache_dir,
    )
    out: dict[str, np.ndarray] = {}
    try:
        for task in ("search", "question_answering", "classification"):
            texts = [format_query(q["query"], task=task) for q in queries]
            t_task = time.time()
            arr = embedder.embed_texts(texts, batch_size=32).astype(np.float32)
            out[task] = normalize_matrix(arr)
            print(f"[full-eval] embedded {len(texts)} queries for task={task} in {time.time() - t_task:.1f}s", flush=True)
    finally:
        embedder.close()

    cache_path.parent.mkdir(parents=True, exist_ok=True)
    np.savez_compressed(
        str(cache_path),
        query_ids=np.asarray(expected_ids),
        search=out["search"],
        question_answering=out["question_answering"],
        classification=out["classification"],
    )
    print(f"[full-eval] total query embed time: {time.time() - t0:.1f}s (cached -> {cache_path})", flush=True)
    return out


def _run_full_eval(args: argparse.Namespace) -> int:
    """Milestone 3 full-corpus evaluation & calibration gate on mixed-dim clinref_embeddings_full.db."""
    t_start = time.time()
    queries = FULL_QUERIES
    q_idx_by_id = {q["id"]: idx for idx, q in enumerate(queries)}

    print(f"[full-eval] loading mixed-dim index {args.index} ...", flush=True)
    idx = _load_full_index_mixed(args.index)
    print(
        f"[full-eval] loaded topics={len(idx['topic_ids'])} ({idx['topic_dim']}d) "
        f"tables={len(idx['table_groups'])} ({len(idx['table_items'])} chunks, {idx['table_dim']}d) "
        f"calcs={len(idx['calc_groups'])} ({len(idx['calc_items'])} chunks, {idx['calc_dim']}d) "
        f"media_ui={len(idx['media_groups'])} ({len(idx['media_items'])} chunks, {idx['media_dim']}d) "
        f"tier2_sections_on_disk={idx['kind1_count']} intent_protos={len(idx['intent_ids'])}",
        flush=True,
    )

    # Validate every ground-truth target exists in the index.
    topic_set = set(idx["topic_ids"])
    table_set = set(idx["table_groups"].keys())
    media_set = set(idx["media_groups"].keys())
    missing_targets: list[str] = []
    for q in queries:
        for grp in q.get("topic_targets", []):
            for tid in grp:
                if str(tid) not in topic_set:
                    missing_targets.append(f"{q['id']}:topic:{tid}")
        for grp in q.get("table_targets", []):
            for gid in grp:
                if str(gid) not in table_set:
                    missing_targets.append(f"{q['id']}:table:{gid}")
        for grp in q.get("algorithm_targets", []):
            for aid in grp:
                if str(aid) not in media_set:
                    missing_targets.append(f"{q['id']}:alg:{aid}")
    if missing_targets:
        raise ValueError(f"Targets missing from full index: {missing_targets}")

    # Embed queries for all 3 task prefixes (cached).
    q_embs = _embed_queries_cached(
        queries,
        cache_path=args.query_cache,
        runtime=args.runtime,
        backend=args.backend,
        threads=args.threads,
        max_seq_len=args.max_seq_len,
        model_path=args.model_path,
        onnx_dir=args.onnx_dir,
        litert_cache_dir=args.litert_cache_dir,
    )

    # Precompute MRL 256-d query vectors for each task.
    q_256 = {task: truncate_mrl(mat, 256) for task, mat in q_embs.items()}
    q_768 = q_embs

    # Precompute 256-d truncated tables/calcs for uniform 256-d vs mixed-dim 768-d A/B.
    table_vecs_256 = truncate_mrl(idx["table_vecs"], 256) if idx["table_vecs"].size else idx["table_vecs"]
    calc_vecs_256 = truncate_mrl(idx["calc_vecs"], 256) if idx["calc_vecs"].size else idx["calc_vecs"]

    # Run lexical baselines once (with JSON cache for fast re-runs).
    db = ClinRefDatabase()
    lex_cache_path = args.query_cache.parent / "m3_lexical_cache.json"
    t_lex = time.time()
    m1_lex: dict[str, dict[str, Any]] = {}
    pre_m1_lex: dict[str, dict[str, Any]] = {}
    lex_tables: dict[str, list[dict[str, Any]]] = {}
    expected_qids = [q["id"] for q in queries]
    loaded_lex = False
    if lex_cache_path.exists():
        try:
            cached_lex = json.loads(lex_cache_path.read_text(encoding="utf-8"))
            if cached_lex.get("query_ids") == expected_qids:
                m1_lex = cached_lex["m1_lex"]
                pre_m1_lex = cached_lex["pre_m1_lex"]
                lex_tables = cached_lex["lex_tables"]
                loaded_lex = True
                print(f"[full-eval] loaded cached lexical baselines from {lex_cache_path}", flush=True)
        except Exception:
            pass
    if not loaded_lex:
        for i, q in enumerate(queries, start=1):
            m1_out = _lexical_search(db, q["query"], limit=50)
            m1_lex[q["id"]] = m1_out
            if q.get("table_targets"):
                pre_m1_lex[q["id"]] = _pre_m1_lexical_search(db, q["query"], m1_out=m1_out, limit=50)
                lex_tables[q["id"]] = _lexical_table_search(db, q["query"], limit=50)
            if i % 25 == 0 or i == len(queries):
                print(f"[full-eval] lexical {i}/{len(queries)} ({time.time() - t_lex:.1f}s)", flush=True)
        lex_cache_path.parent.mkdir(parents=True, exist_ok=True)
        lex_cache_path.write_text(
            json.dumps(
                {
                    "query_ids": expected_qids,
                    "m1_lex": m1_lex,
                    "pre_m1_lex": pre_m1_lex,
                    "lex_tables": lex_tables,
                },
                ensure_ascii=False,
            ),
            encoding="utf-8",
        )
        print(f"[full-eval] ran & cached lexical baselines for {len(queries)} queries in {time.time() - t_lex:.1f}s", flush=True)

    # Precompute semantic rankings & scores for search vs question_answering prefixes.
    topic_ids = idx["topic_ids"]
    topic_vecs = idx["topic_vecs"]
    topic_titles = idx["topic_titles"]
    topic_subtypes = idx["topic_subtypes"]
    topic_queries = [q for q in queries if q.get("topic_targets") and q["category"] in ALL_TOPIC_QUERY_CATEGORIES]
    table_queries = [q for q in queries if q.get("table_targets")]
    section_queries = [q for q in queries if q.get("section_target")]
    alg_queries = [q for q in queries if q.get("algorithm_targets")]
    neg_far = [q for q in queries if q["category"] == "negative"]
    neg_near = [q for q in queries if q["category"] == "negative_near"]
    neg_all = neg_far + neg_near

    # Cache topic cosine score vectors (matrix multiply is < 10 ms total!).
    topic_scores_by_task: dict[str, np.ndarray] = {
        task: q_256[task] @ topic_vecs.T for task in ("search", "question_answering")
    }
    topic_ranked_by_task: dict[str, dict[str, list[str]]] = {"search": {}, "question_answering": {}}
    topic_score_map_by_task: dict[str, dict[str, dict[str, float]]] = {"search": {}, "question_answering": {}}
    for task in ("search", "question_answering"):
        mat = topic_scores_by_task[task]
        for q in topic_queries:
            row = mat[q_idx_by_id[q["id"]]]
            top_order = np.argsort(-row, kind="mergesort")[:120]
            topic_ranked_by_task[task][q["id"]] = [topic_ids[int(i)] for i in top_order]
            topic_score_map_by_task[task][q["id"]] = {
                topic_ids[int(i)]: float(row[int(i)]) for i in top_order
            }

    # Precompute calculator rankings (768-d & 256-d)
    calc_scores_768: dict[str, dict[str, float]] = {}
    calc_ranked_768: dict[str, list[str]] = {}
    calc_ranked_256: dict[str, list[str]] = {}
    for q in topic_queries:
        qi = q_idx_by_id[q["id"]]
        c_ord, c_sc = _maxpool_entity_ranking(idx["calc_vecs"], idx["calc_items"], q_768["search"][qi])
        calc_ranked_768[q["id"]] = c_ord
        calc_scores_768[q["id"]] = c_sc
        c_ord2, _ = _maxpool_entity_ranking(calc_vecs_256, idx["calc_items"], q_256["search"][qi])
        calc_ranked_256[q["id"]] = c_ord2

    # Precompute intent prototype scores for every query using classification & search prefixes.
    intent_ids = idx["intent_ids"]
    intent_scores_by_task: dict[str, np.ndarray] = {
        task: q_768[task] @ idx["intent_vecs"].T for task in ("classification", "search")
    }
    intent_map_by_qid: dict[str, dict[str, float]] = {
        q["id"]: {
            intent_ids[j]: float(intent_scores_by_task["classification"][q_idx_by_id[q["id"]], j])
            for j in range(len(intent_ids))
        }
        for q in queries
    }

    # ------------------------------------------------------------------
    # 1. Topic retrieval: A/B query prefix (search vs question_answering)
    # ------------------------------------------------------------------
    def _eval_topic_ranking(fn) -> tuple[dict[str, Any], dict[str, dict[str, Any]]]:
        by_cat: dict[str, list[dict[str, Any]]] = {}
        all_m: list[dict[str, Any]] = []
        for q in topic_queries:
            m = compute_metrics(fn(q), q["topic_targets"])
            by_cat.setdefault(q["category"], []).append(m)
            all_m.append(m)
        return _aggregate_metrics(all_m), {c: _aggregate_metrics(ms) for c, ms in by_cat.items()}

    lex_topic_overall, lex_topic_by_cat = _eval_topic_ranking(
        lambda q: [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
    )
    prefix_ab_topics: dict[str, Any] = {}
    for task in ("search", "question_answering"):
        sem_o, sem_c = _eval_topic_ranking(lambda q, t=task: topic_ranked_by_task[t][q["id"]])
        rrf_o, rrf_c = _eval_topic_ranking(
            lambda q, t=task: reciprocal_rank_fusion(
                [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])][:12],
                topic_ranked_by_task[t][q["id"]][:24],
            )
        )
        prefix_ab_topics[task] = {
            "semantic": {"overall": sem_o, "by_category": sem_c},
            "rrf_balanced": {"overall": rrf_o, "by_category": rrf_c},
        }

    # Check parity on the 10 eval_retrieval queries specifically.
    eval_ret_qs = [q for q in topic_queries if q["category"] == "eval_retrieval"]
    best_prefix_task = max(
        ("search", "question_answering"),
        key=lambda t: prefix_ab_topics[t]["semantic"]["overall"]["mrr@10"],
    )

    # ------------------------------------------------------------------
    # 2. Fusion calibration grid vs naive RRF
    # ------------------------------------------------------------------
    grid_results: list[dict[str, Any]] = []
    for w_sem in (0.7, 1.0, 1.3):
        for w_lex in (0.15, 0.25, 0.35, 0.50):
            for pin_exact in (False, True):
                for subtype_boost in (0.0, 0.04, 0.08):
                    for task in ("search", "question_answering"):
                        overall_m, by_cat_m = _eval_topic_ranking(
                            lambda q, t=task, ws=w_sem, wl=w_lex, pe=pin_exact, sb=subtype_boost: _calibrated_fuse(
                                [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
                                topic_score_map_by_task[t][q["id"]],
                                topic_subtypes=topic_subtypes,
                                topic_titles=topic_titles,
                                query_lower=q["query"].lower(),
                                match_type=str(m1_lex[q["id"]].get("match_type", "")),
                                calc_scores=calc_scores_768.get(q["id"]),
                                w_sem=ws,
                                w_lex=wl,
                                pin_exact=pe,
                                subtype_boost=sb,
                                intent_scores=intent_map_by_qid[q["id"]],
                                dedup_family=False,
                            )
                        )
                        grid_results.append(
                            {
                                "task": task,
                                "w_sem": w_sem,
                                "w_lex": w_lex,
                                "pin_exact": pin_exact,
                                "subtype_boost": subtype_boost,
                                "overall": overall_m,
                                "eval_retrieval_mrr": by_cat_m.get("eval_retrieval", {}).get("mrr@10", 0.0),
                                "lay_mrr": by_cat_m.get("lay", {}).get("mrr@10", 0.0),
                                "multilingual_mrr": by_cat_m.get("multilingual", {}).get("mrr@10", 0.0),
                                "population_mrr": by_cat_m.get("population", {}).get("mrr@10", 0.0),
                                "audience_mrr": by_cat_m.get("audience", {}).get("mrr@10", 0.0),
                                "multi_entity_r10": by_cat_m.get("multi_entity", {}).get("hit@10", 0.0),
                            }
                        )
    # Require no parity regression on eval_retrieval vs lexical if possible; sort by overall MRR@10 then R@1 then R@10.
    grid_results.sort(
        key=lambda r: (-r["overall"]["mrr@10"], -r["overall"]["hit@1"], -r["overall"]["hit@10"])
    )
    best_cfg = grid_results[0]
    best_task = best_cfg["task"]
    best_fused_overall, best_fused_by_cat = _eval_topic_ranking(
        lambda q: _calibrated_fuse(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
            dedup_family=False,
        )
    )
    best_fused_dedup_overall, best_fused_dedup_by_cat = _eval_topic_ranking(
        lambda q: _calibrated_fuse(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
            dedup_family=True,
        )
    )
    # Also compute naive RRF (lex50_semall) for direct comparison.
    naive_rrf_overall, naive_rrf_by_cat = _eval_topic_ranking(
        lambda q: reciprocal_rank_fusion(
            [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
            topic_ranked_by_task[best_task][q["id"]],
        )
    )
    # Compute calculator-only A/B: 256-d vs 768-d
    calc_qs = [q for q in topic_queries if any(idx["topic_subtypes"].get(str(t)) == "calc_professional" for g in q["topic_targets"] for t in g)]
    calc_ab = {
        "n": len(calc_qs),
        "dim_256": _aggregate_metrics([compute_metrics(calc_ranked_256[q["id"]], q["topic_targets"]) for q in calc_qs]),
        "dim_768": _aggregate_metrics([compute_metrics(calc_ranked_768[q["id"]], q["topic_targets"]) for q in calc_qs]),
    }

    # ------------------------------------------------------------------
    # 3. Table retrieval: 4-way (pre-M1 vs M1 vs Tier 1 256-d vs Tier 1 768-d)
    # ------------------------------------------------------------------
    table_eval: dict[str, Any] = {
        "n": len(table_queries),
        "pool_size": len(idx["table_groups"]),
        "pre_m1_search_topics": [],
        "m1_search_topics": [],
        "lexical_fts_kind2": [],
        "sem_256_search": [],
        "sem_768_search": [],
        "sem_256_qa": [],
        "sem_768_qa": [],
        "hybrid_768_rrf": [],
        "hybrid_768_k1": [],
        "hybrid_768_k2": [],
        "hybrid_768_k3": [],
        "hybrid_768_k4": [],
        "per_query": [],
    }
    for q in table_queries:
        qi = q_idx_by_id[q["id"]]
        pre_tbls = [str(t["graphicId"]) for t in (pre_m1_lex[q["id"]].get("matched_tables") or []) if t.get("graphicId")]
        m1_tbls = [str(t["graphicId"]) for t in (m1_lex[q["id"]].get("matched_tables") or []) if t.get("graphicId")]
        fts_tbls = [str(h["entity_id"]) for h in lex_tables[q["id"]]]
        s256_s, _ = _maxpool_entity_ranking(table_vecs_256, idx["table_items"], q_256["search"][qi])
        s768_s, _ = _maxpool_entity_ranking(idx["table_vecs"], idx["table_items"], q_768["search"][qi])
        s256_q, _ = _maxpool_entity_ranking(table_vecs_256, idx["table_items"], q_256["question_answering"][qi])
        s768_q, _ = _maxpool_entity_ranking(idx["table_vecs"], idx["table_items"], q_768["question_answering"][qi])
        hyb_768 = reciprocal_rank_fusion(fts_tbls[:12], s768_s[:24])
        # Auto-prefetch K_tbl sweep: merge M1 matched_tables (incl. linked) with top semantic tables.
        pref_pool: list[str] = []
        seen_p: set[str] = set()
        for gid in m1_tbls[:2] + s768_s[:10]:
            if gid not in seen_p:
                seen_p.add(gid)
                pref_pool.append(gid)
        table_eval["pre_m1_search_topics"].append(compute_metrics(pre_tbls, q["table_targets"]))
        table_eval["m1_search_topics"].append(compute_metrics(m1_tbls, q["table_targets"]))
        table_eval["lexical_fts_kind2"].append(compute_metrics(fts_tbls, q["table_targets"]))
        table_eval["sem_256_search"].append(compute_metrics(s256_s, q["table_targets"]))
        table_eval["sem_768_search"].append(compute_metrics(s768_s, q["table_targets"]))
        table_eval["sem_256_qa"].append(compute_metrics(s256_q, q["table_targets"]))
        table_eval["sem_768_qa"].append(compute_metrics(s768_q, q["table_targets"]))
        table_eval["hybrid_768_rrf"].append(compute_metrics(hyb_768, q["table_targets"]))
        for k in (1, 2, 3, 4):
            table_eval[f"hybrid_768_k{k}"].append(compute_metrics(pref_pool[:k], q["table_targets"]))
        table_eval["per_query"].append(
            {
                "id": q["id"],
                "targets": q["table_targets"],
                "pre_m1_rank": _rank_of_targets(pre_tbls, q["table_targets"]),
                "m1_rank": _rank_of_targets(m1_tbls, q["table_targets"]),
                "fts_rank": _rank_of_targets(fts_tbls, q["table_targets"]),
                "sem_256_rank": _rank_of_targets(s256_s, q["table_targets"]),
                "sem_768_rank": _rank_of_targets(s768_s, q["table_targets"]),
                "hybrid_768_rank": _rank_of_targets(hyb_768, q["table_targets"]),
            }
        )
    table_summary = {
        "n": table_eval["n"],
        "pool_size": table_eval["pool_size"],
        **{
            k: _aggregate_metrics(table_eval[k])
            for k in (
                "pre_m1_search_topics",
                "m1_search_topics",
                "lexical_fts_kind2",
                "sem_256_search",
                "sem_768_search",
                "sem_256_qa",
                "sem_768_qa",
                "hybrid_768_rrf",
                "hybrid_768_k1",
                "hybrid_768_k2",
                "hybrid_768_k3",
                "hybrid_768_k4",
            )
        },
        "per_query": table_eval["per_query"],
    }

    # ------------------------------------------------------------------
    # 4. Tier 2 section pinpointing, shortlist recall (top-15/30/50), K sweep
    # ------------------------------------------------------------------
    sec_cache: dict[str, tuple[list[dict[str, Any]], np.ndarray]] = {}
    shortlist_hits = {15: 0, 30: 0, 50: 0}
    shortlist_per_q: list[dict[str, Any]] = []
    sec_lex_m: list[dict[str, Any]] = []
    sec_sem_search_m: list[dict[str, Any]] = []
    sec_sem_qa_m: list[dict[str, Any]] = []
    sec_hyb_m: list[dict[str, Any]] = []
    # End-to-end Tier 1+2 section hit@K (within top-15/30 shortlist reranked by Tier 2 sections)
    e2e_k_hits: dict[int, dict[int, list[bool]]] = {sl: {k: [] for k in (2, 4, 6, 8)} for sl in (15, 30, 50)}
    # Tier 1+2 topic boost: promote parent topics whose best Tier 2 section scores high.
    t12_topic_metrics: list[dict[str, Any]] = []
    t1_topic_for_sec_metrics: list[dict[str, Any]] = []

    for q in section_queries:
        qi = q_idx_by_id[q["id"]]
        sec = q["section_target"]
        tid = str(sec["topic_id"])
        target_groups = [list(sec["section_ids"])]

        # Build unified candidate shortlist (lexical + Tier 1 semantic)
        lex_tids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_row = topic_scores_by_task[best_task][qi]
        sem_order = np.argsort(-sem_row, kind="mergesort")[:60]
        sem_tids = [topic_ids[int(i)] for i in sem_order]
        sem_map = {topic_ids[int(i)]: float(sem_row[int(i)]) for i in sem_order}
        fused_tids = _calibrated_fuse(
            lex_tids,
            sem_map,
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        # Union shortlist for parent-topic recall check
        rank_in_fused = fused_tids.index(tid) + 1 if tid in fused_tids else None
        rank_in_lex = lex_tids.index(tid) + 1 if tid in lex_tids else None
        rank_in_sem = sem_tids.index(tid) + 1 if tid in sem_tids else None
        for sl in (15, 30, 50):
            if rank_in_fused is not None and rank_in_fused <= sl:
                shortlist_hits[sl] += 1
        shortlist_per_q.append(
            {
                "id": q["id"],
                "topic_id": tid,
                "topic_title": topic_titles.get(tid, ""),
                "section_targets": target_groups[0],
                "rank_lex": rank_in_lex,
                "rank_sem": rank_in_sem,
                "rank_fused": rank_in_fused,
            }
        )

        # In-topic section pinpointing
        scoped_lex = db.search_topic_sections_fts(tid, q["query"], search_query=q["query"], limit=100)
        lex_sids = [str(it.get("sectionId")) for it in scoped_lex if it.get("sectionId")]
        sec_lex_m.append(compute_metrics(lex_sids, target_groups))

        s_search_rows = _query_tier2_sections(idx["conn"], [tid], q_256["search"][qi], section_cache=sec_cache)
        s_qa_rows = _query_tier2_sections(idx["conn"], [tid], q_256["question_answering"][qi], section_cache=sec_cache)
        s_search_ids = [r["sectionId"] for r in s_search_rows]
        s_qa_ids = [r["sectionId"] for r in s_qa_rows]
        sec_sem_search_m.append(compute_metrics(s_search_ids, target_groups))
        sec_sem_qa_m.append(compute_metrics(s_qa_ids, target_groups))
        best_sec_ids = s_search_ids if best_task == "search" else s_qa_ids
        hyb_sids = reciprocal_rank_fusion(lex_sids[:8], best_sec_ids[:24])
        sec_hyb_m.append(compute_metrics(hyb_sids, target_groups))

        # End-to-end Tier 2 section scan across shortlist top-15/30/50
        t2_50 = _query_tier2_sections(idx["conn"], fused_tids[:50], q_256[best_task][qi], section_cache=sec_cache)
        target_set = set(target_groups[0])
        for sl in (15, 30, 50):
            allowed = set(fused_tids[:sl])
            filtered = [r for r in t2_50 if r["topicId"] in allowed]
            for k in (2, 4, 6, 8):
                hit = any(r["topicId"] == tid and r["sectionId"] in target_set for r in filtered[:k])
                e2e_k_hits[sl][k].append(hit)

        # Tier 1+2 topic ranking boost (add max Tier 2 section cosine inside top-15/30 pool)
        if q.get("topic_targets"):
            t1_topic_for_sec_metrics.append(compute_metrics(fused_tids, q["topic_targets"]))
            sec_max_by_tid: dict[str, float] = {}
            for r in t2_50:
                if r["topicId"] in set(fused_tids[:30]):
                    sec_max_by_tid[r["topicId"]] = max(sec_max_by_tid.get(r["topicId"], 0.0), r["score"])
            reranked = sorted(
                fused_tids[:30],
                key=lambda x: -(
                    0.55 * sem_map.get(x, 0.0)
                    + 0.45 * sec_max_by_tid.get(x, 0.0)
                    + (0.15 / (10.0 + (lex_tids.index(x) + 1)) * 11.0 if x in lex_tids else 0.0)
                ),
            ) + fused_tids[30:]
            t12_topic_metrics.append(compute_metrics(reranked, q["topic_targets"]))

    # Also run full Tier 1+2 topic boost on ALL topic_queries (top-15 shortlist, fast via cached sections).
    t2_all_cache_hits_t1: list[dict[str, Any]] = []
    t2_all_cache_hits_t12: list[dict[str, Any]] = []
    t2_all_by_cat_t12: dict[str, list[dict[str, Any]]] = {}
    t_t2 = time.time()
    for q in topic_queries:
        qi = q_idx_by_id[q["id"]]
        lex_tids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_map = topic_score_map_by_task[best_task][q["id"]]
        fused_tids = _calibrated_fuse(
            lex_tids,
            sem_map,
            topic_subtypes=topic_subtypes,
            topic_titles=topic_titles,
            query_lower=q["query"].lower(),
            match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"],
            w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"],
            subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        t2_all_cache_hits_t1.append(compute_metrics(fused_tids, q["topic_targets"]))
        shortlist_15 = fused_tids[:15]
        t2_rows = _query_tier2_sections(idx["conn"], shortlist_15, q_256[best_task][qi], section_cache=sec_cache)
        best_sec_sc: dict[str, float] = {}
        for r in t2_rows:
            prev = best_sec_sc.get(r["topicId"])
            if prev is None or r["score"] > prev:
                best_sec_sc[r["topicId"]] = r["score"]
        lex_rank = {tid: rank for rank, tid in enumerate(lex_tids, start=1)}
        # Mild Tier 2 blend inside top-15 (preserves exact pinning when match_type is exact)
        mt = str(m1_lex[q["id"]].get("match_type", ""))
        reranked_15 = sorted(
            shortlist_15,
            key=lambda tid: -(
                best_cfg["w_sem"] * (0.75 * sem_map.get(tid, 0.0) + 0.25 * best_sec_sc.get(tid, sem_map.get(tid, 0.0)))
                + best_cfg["w_lex"] * ((1.0 / (10.0 + lex_rank[tid])) * 11.0 if tid in lex_rank else 0.0)
            ),
        )
        if best_cfg["pin_exact"] and mt in ("exact", "title_exact", "prefix_exact") and lex_tids:
            pinned = list(lex_tids[:2])
            reranked_15 = pinned + [x for x in reranked_15 if x not in set(pinned)]
        final_t12 = reranked_15 + [x for x in fused_tids[15:] if x not in set(reranked_15)]
        m12 = compute_metrics(final_t12, q["topic_targets"])
        t2_all_cache_hits_t12.append(m12)
        t2_all_by_cat_t12.setdefault(q["category"], []).append(m12)
    print(f"[full-eval] ran Tier 1+2 top-15 section rerank across {len(topic_queries)} queries in {time.time() - t_t2:.1f}s", flush=True)

    # ------------------------------------------------------------------
    # 5. UI-only kind=4 graphic_algorithm evaluation + AI leak check
    # ------------------------------------------------------------------
    alg_eval_search: list[dict[str, Any]] = []
    alg_eval_qa: list[dict[str, Any]] = []
    alg_eval_lex: list[dict[str, Any]] = []
    alg_ids_set = set(idx["media_groups"].keys())
    ai_leaks = 0
    for q in alg_queries:
        qi = q_idx_by_id[q["id"]]
        s_ord, _ = _maxpool_entity_ranking(idx["media_vecs"], idx["media_items"], q_256["search"][qi])
        q_ord, _ = _maxpool_entity_ranking(idx["media_vecs"], idx["media_items"], q_256["question_answering"][qi])
        alg_eval_search.append(compute_metrics(s_ord, q["algorithm_targets"]))
        alg_eval_qa.append(compute_metrics(q_ord, q["algorithm_targets"]))
        # Lexical UI search for kind=4
        with db._lock:
            rules = db._get_replac_rules()
            _, _, _, sig = db._normalize_query_tokens(q["query"].lower(), rules)
            hits4, _ = db._search_fts_with_and_fallback(sig, include_media=True, include_snippets=False, limit=50, kinds_override="d.kind = 4") if sig else ([], False)
        alg_eval_lex.append(compute_metrics([str(h["entity_id"]) for h in hits4], q["algorithm_targets"]))
        # Confirm zero kind=4 leakage into AI search_topics_detailed output
        m1_out = m1_lex[q["id"]]
        for tbl in m1_out.get("matched_tables") or []:
            if str(tbl.get("graphicId")) in alg_ids_set:
                ai_leaks += 1
        for res in m1_out.get("results") or []:
            if str(res.get("id")) in alg_ids_set:
                ai_leaks += 1

    # ------------------------------------------------------------------
    # 6. Intent prototypes evaluation (6 prototypes, classification vs search)
    # ------------------------------------------------------------------
    labeled_qs = [q for q in queries if q.get("intent_labels") or q.get("expect_abstain")]
    intent_eval: dict[str, Any] = {}
    for task in ("classification", "search"):
        task_out: dict[str, Any] = {}
        mat = intent_scores_by_task[task]
        for j, iid in enumerate(intent_ids):
            pos_sc = [float(mat[q_idx_by_id[q["id"]], j]) for q in labeled_qs if iid in q.get("intent_labels", [])]
            neg_sc = [float(mat[q_idx_by_id[q["id"]], j]) for q in labeled_qs if iid not in q.get("intent_labels", [])]
            auc = _roc_auc(pos_sc, neg_sc)
            best_t = _best_threshold(pos_sc, neg_sc)
            task_out[iid] = {
                "n_pos": len(pos_sc),
                "n_neg": len(neg_sc),
                "pos_median": float(np.median(pos_sc)) if pos_sc else 0.0,
                "neg_median": float(np.median(neg_sc)) if neg_sc else 0.0,
                "roc_auc": auc,
                "best_threshold": best_t,
            }
        intent_eval[task] = task_out

    # ------------------------------------------------------------------
    # 7. Abstention calibration (far-domain 52, near-domain 55, combined 107)
    # ------------------------------------------------------------------
    def _abstain_block(neg_list: Sequence[dict[str, Any]], task: str) -> dict[str, Any]:
        mat = topic_scores_by_task[task]
        pos_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in topic_queries]
        neg_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in neg_list]
        lex_spurious = sum(1 for q in neg_list if len(m1_lex[q["id"]].get("results", [])) > 0) / len(neg_list) if neg_list else 0.0
        # Track margin (top1 - top2) too!
        pos_margin = []
        for q in topic_queries:
            r = np.sort(mat[q_idx_by_id[q["id"]]])[-2:]
            pos_margin.append(float(r[1] - r[0]))
        neg_margin = []
        for q in neg_list:
            r = np.sort(mat[q_idx_by_id[q["id"]]])[-2:]
            neg_margin.append(float(r[1] - r[0]))
        return {
            "n_pos": len(topic_queries),
            "n_neg": len(neg_list),
            "lexical_spurious_rate": lex_spurious,
            "pos_max_quantiles": _quantiles(pos_max),
            "neg_max_quantiles": _quantiles(neg_max),
            "roc_auc_max_sim": _roc_auc(pos_max, neg_max),
            "best_threshold": _best_threshold(pos_max, neg_max),
            "roc_auc_margin": _roc_auc(pos_margin, neg_margin),
        }

    abstention_full = {
        task: {
            "far_domain": _abstain_block(neg_far, task),
            "near_domain": _abstain_block(neg_near, task),
            "combined": _abstain_block(neg_all, task),
        }
        for task in ("search", "question_answering")
    }

    # Check hard negation diagnostics
    negation_diag: list[dict[str, Any]] = []
    for q in topic_queries:
        if q["category"] != "negation":
            continue
        lex_ids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
        sem_ids = topic_ranked_by_task[best_task][q["id"]]
        hyb_ids = _calibrated_fuse(
            lex_ids, topic_score_map_by_task[best_task][q["id"]],
            topic_subtypes=topic_subtypes, topic_titles=topic_titles,
            query_lower=q["query"].lower(), match_type=str(m1_lex[q["id"]].get("match_type", "")),
            calc_scores=calc_scores_768.get(q["id"]),
            w_sem=best_cfg["w_sem"], w_lex=best_cfg["w_lex"],
            pin_exact=best_cfg["pin_exact"], subtype_boost=best_cfg["subtype_boost"],
            intent_scores=intent_map_by_qid[q["id"]],
        )
        tracked = sorted({str(t) for g in q["topic_targets"] for t in g} | set(q.get("diagnostic_topics", [])))
        negation_diag.append(
            {
                "id": q["id"],
                "query": q["query"],
                "lex_ranks": {t: (lex_ids.index(t) + 1 if t in lex_ids else None) for t in tracked},
                "sem_ranks": {t: (sem_ids.index(t) + 1 if t in sem_ids else None) for t in tracked},
                "hyb_ranks": {t: (hyb_ids.index(t) + 1 if t in hyb_ids else None) for t in tracked},
            }
        )

    # Assemble JSON report
    report = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "index": str(args.index),
        "index_meta": idx["meta"],
        "query_counts": {
            "total": len(queries),
            "topic_positive": len(topic_queries),
            "table": len(table_queries),
            "section": len(section_queries),
            "algorithm_ui_only": len(alg_queries),
            "negative_far": len(neg_far),
            "negative_near": len(neg_near),
        },
        "four_way_topics": {
            "m1_lexical": {"overall": lex_topic_overall, "by_category": lex_topic_by_cat},
            "tier1_naive_rrf": {"overall": naive_rrf_overall, "by_category": naive_rrf_by_cat},
            "tier1_calibrated": {"config": best_cfg, "overall": best_fused_overall, "by_category": best_fused_by_cat},
            "tier1_calibrated_dedup": {"overall": best_fused_dedup_overall, "by_category": best_fused_dedup_by_cat},
            "tier1_plus_tier2_top15": {
                "overall": _aggregate_metrics(t2_all_cache_hits_t12),
                "by_category": {c: _aggregate_metrics(ms) for c, ms in t2_all_by_cat_t12.items()},
            },
        },
        "prefix_ab_topics": prefix_ab_topics,
        "calc_dim_ab": calc_ab,
        "fusion_grid_top10": grid_results[:10],
        "table_retrieval": table_summary,
        "section_and_tier2": {
            "n_queries": len(section_queries),
            "shortlist_recall": {str(sl): shortlist_hits[sl] / len(section_queries) for sl in (15, 30, 50)},
            "shortlist_per_query": shortlist_per_q,
            "in_topic_lexical": _aggregate_metrics(sec_lex_m),
            "in_topic_sem_search": _aggregate_metrics(sec_sem_search_m),
            "in_topic_sem_qa": _aggregate_metrics(sec_sem_qa_m),
            "in_topic_hybrid_rrf": _aggregate_metrics(sec_hyb_m),
            "e2e_section_hit_at_k": {
                str(sl): {str(k): sum(e2e_k_hits[sl][k]) / len(section_queries) for k in (2, 4, 6, 8)}
                for sl in (15, 30, 50)
            },
            "parent_topic_t1_vs_t12": {
                "t1": _aggregate_metrics(t1_topic_for_sec_metrics),
                "t12": _aggregate_metrics(t12_topic_metrics),
            },
        },
        "algorithm_ui_only": {
            "n": len(alg_queries),
            "pool_size": len(idx["media_groups"]),
            "ai_lane_leak_count": ai_leaks,
            "lexical_kind4": _aggregate_metrics(alg_eval_lex),
            "sem_256_search": _aggregate_metrics(alg_eval_search),
            "sem_256_qa": _aggregate_metrics(alg_eval_qa),
        },
        "intent_prototypes": intent_eval,
        "abstention": abstention_full,
        "negation_diagnostics": negation_diag,
        "elapsed_seconds": round(time.time() - t_start, 2),
    }

    args.out_json.parent.mkdir(parents=True, exist_ok=True)
    args.out_json.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    # Compact stdout summary
    def _fm(m: dict[str, Any]) -> str:
        if not m or m.get("n", 0) == 0:
            return "n=0"
        return f"R@1={m['hit@1']:.3f} R@3={m['hit@3']:.3f} R@5={m['hit@5']:.3f} R@10={m['hit@10']:.3f} MRR={m['mrr@10']:.3f}"

    print(f"\n=== Milestone 3 Full-Corpus Eval ({len(queries)} queries, {time.time() - t_start:.1f}s) ===")
    print(f"Topics (n={len(topic_queries)}):")
    print(f"  M1 lexical            : {_fm(lex_topic_overall)}")
    print(f"  T1 sem[search]        : {_fm(prefix_ab_topics['search']['semantic']['overall'])}")
    print(f"  T1 sem[qa]            : {_fm(prefix_ab_topics['question_answering']['semantic']['overall'])}")
    print(f"  T1 naive RRF          : {_fm(naive_rrf_overall)}")
    print(f"  T1 calibrated (best)  : {_fm(best_fused_overall)}  cfg={best_cfg['task']} w_sem={best_cfg['w_sem']} w_lex={best_cfg['w_lex']} pin={best_cfg['pin_exact']} sub={best_cfg['subtype_boost']}")
    print(f"  T1 calibrated+dedup   : {_fm(best_fused_dedup_overall)}")
    print(f"  T1+T2 top-15 rerank   : {_fm(report['four_way_topics']['tier1_plus_tier2_top15']['overall'])}")
    print("\n  By category (M1 lex | T1 cal | T1+T2):")
    for cat in ALL_TOPIC_QUERY_CATEGORIES:
        ml = lex_topic_by_cat.get(cat, {})
        mc = best_fused_by_cat.get(cat, {})
        m12 = report["four_way_topics"]["tier1_plus_tier2_top15"]["by_category"].get(cat, {})
        print(f"    {cat:<14} n={ml.get('n',0):<2} | lex={ml.get('mrr@10',0):.3f} | cal={mc.get('mrr@10',0):.3f} (R@1={mc.get('hit@1',0):.2f}) | t12={m12.get('mrr@10',0):.3f}")

    print(f"\nCalculators (n={calc_ab['n']}): 256d={_fm(calc_ab['dim_256'])} | 768d={_fm(calc_ab['dim_768'])}")
    print(f"\nTables (n={table_summary['n']}, pool={table_summary['pool_size']}):")
    for k in ("pre_m1_search_topics", "m1_search_topics", "lexical_fts_kind2", "sem_256_search", "sem_768_search", "sem_768_qa", "hybrid_768_rrf"):
        print(f"  {k:<22}: {_fm(table_summary[k])}")
    print("  K_tbl prefetch sweep  :", " | ".join(f"K={k}:R@1={table_summary[f'hybrid_768_k{k}']['hit@1']:.3f},R@3={table_summary[f'hybrid_768_k{k}']['hit@3']:.3f},R@5={table_summary[f'hybrid_768_k{k}']['hit@5']:.3f}" for k in (1,2,3,4)))

    print(f"\nSections & Tier-2 Shortlist Recall (n={len(section_queries)}):")
    print("  Shortlist recall      :", report["section_and_tier2"]["shortlist_recall"])
    print(f"  In-topic lexical      : {_fm(report['section_and_tier2']['in_topic_lexical'])}")
    print(f"  In-topic sem[search]  : {_fm(report['section_and_tier2']['in_topic_sem_search'])}")
    print(f"  In-topic sem[qa]      : {_fm(report['section_and_tier2']['in_topic_sem_qa'])}")
    print(f"  In-topic hybrid RRF   : {_fm(report['section_and_tier2']['in_topic_hybrid_rrf'])}")
    print("  E2E K_sec hit@K       :", report["section_and_tier2"]["e2e_section_hit_at_k"])

    print(f"\nUI-Only Algorithms (kind=4, n={len(alg_queries)}, pool={len(idx['media_groups'])}, AI leaks={ai_leaks}):")
    print(f"  lexical kind=4        : {_fm(report['algorithm_ui_only']['lexical_kind4'])}")
    print(f"  sem 256d [search]     : {_fm(report['algorithm_ui_only']['sem_256_search'])}")
    print(f"  sem 256d [qa]         : {_fm(report['algorithm_ui_only']['sem_256_qa'])}")

    print("\nIntent Prototypes (task=classification vs search):")
    for iid in intent_ids:
        c = intent_eval["classification"][iid]
        s = intent_eval["search"][iid]
        bt = c["best_threshold"] or {}
        print(f"  {iid:<20} n+={c['n_pos']:<2} | clf AUC={c['roc_auc']:.3f} thr={bt.get('threshold',0):.3f} bal={bt.get('balanced_accuracy',0):.3f} | srch AUC={s['roc_auc']:.3f}")

    print("\nAbstention (AUC / best_thr / bal_acc / lex_spurious):")
    for task in ("search", "question_answering"):
        for subset in ("far_domain", "near_domain", "combined"):
            b = abstention_full[task][subset]
            bt = b["best_threshold"] or {}
            print(f"  {task:<18} {subset:<12} AUC={b['roc_auc_max_sim']:.3f} marginAUC={b['roc_auc_margin']:.3f} thr={bt.get('threshold',0):.3f} bal={bt.get('balanced_accuracy',0):.3f} neg_med={b['neg_max_quantiles']['median']:.3f} neg_max={b['neg_max_quantiles']['max']:.3f} lex_spur={b['lexical_spurious_rate']:.2f}")

    print(f"\nWrote full Milestone 3 JSON -> {args.out_json}", flush=True)
    idx["conn"].close()
    return 0


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Phase 0 offline EmbeddingGemma evaluation for ClinRef"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    prep = sub.add_parser("prepare", help="Build benchmark candidate pool files")
    prep.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    prep.add_argument("--seed", type=int, default=42)
    prep.add_argument("--topic-distractors", type=int, default=120)
    prep.add_argument("--doc-distractors", type=int, default=100)
    prep.add_argument("--table-distractors", type=int, default=40)
    prep.add_argument("--calc-distractors", type=int, default=15)
    prep.add_argument("--lexical-topics-per-query", type=int, default=10)
    prep.add_argument("--lexical-sections-per-query", type=int, default=6)
    prep.add_argument("--lexical-tables-per-query", type=int, default=10)
    prep.add_argument("--preview-lexical", action="store_true")
    prep.add_argument("--verbose", action="store_true")

    run = sub.add_parser("run", help="Evaluate lexical vs semantic vs hybrid retrieval")
    run.add_argument("--index", type=Path, required=True)
    run.add_argument("--out-json", type=Path, required=True)
    run.add_argument("--dims", default="768,512,256,128")
    run.add_argument("--runtime", choices=["onnx", "litert"], default=None)
    run.add_argument("--backend", choices=["cpu", "gpu"], default="cpu")
    run.add_argument("--threads", type=int, default=8)
    run.add_argument("--max-seq-len", type=int, default=512)
    run.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    run.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    run.add_argument("--litert-cache-dir", type=Path, default=None)

    full = sub.add_parser("full-eval", help="Milestone 3 full-corpus evaluation & calibration gate")
    full.add_argument("--index", type=Path, required=True)
    full.add_argument("--out-json", type=Path, required=True)
    full.add_argument("--query-cache", type=Path, default=CACHES_DIR / "m3_query_embeddings.npz")
    full.add_argument("--runtime", choices=["onnx", "litert"], default="onnx")
    full.add_argument("--backend", choices=["cpu", "gpu"], default="cpu")
    full.add_argument("--threads", type=int, default=8)
    full.add_argument("--max-seq-len", type=int, default=512)
    full.add_argument("--model-path", type=Path, default=DEFAULT_LITERT_MODEL)
    full.add_argument("--onnx-dir", type=Path, default=DEFAULT_ONNX_DIR)
    full.add_argument("--litert-cache-dir", type=Path, default=None)

    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.command == "prepare":
        return _prepare(args)
    if args.command == "run":
        return _run_eval(args)
    if args.command == "full-eval":
        return _run_full_eval(args)
    raise ValueError(f"Unknown command: {args.command}")


if __name__ == "__main__":
    raise SystemExit(main())
