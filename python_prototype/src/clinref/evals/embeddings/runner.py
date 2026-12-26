#!/usr/bin/env python3
"""CLI runner for offline EmbeddingGemma 2 evaluations (full-eval)."""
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
        description="Milestone 3 full-corpus EmbeddingGemma 2 evaluation for ClinRef"
    )
    sub = parser.add_subparsers(dest="command", required=True)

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
    if args.command == "full-eval":
        return _run_full_eval(args)
    raise ValueError(f"Unknown command: {args.command}")


if __name__ == "__main__":
    raise SystemExit(main())
