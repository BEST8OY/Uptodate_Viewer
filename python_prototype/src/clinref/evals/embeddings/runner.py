#!/usr/bin/env python3
"""CLI runner for offline EmbeddingGemma 2 evaluations (full-eval).

Evaluates the production fusion & Tier-2 section boost functions directly from
`clinref.embeddings.hybrid` against `FULL_QUERIES` (231 queries) and writes a
reproducible JSON report.
"""
from __future__ import annotations

import argparse
import json
import sqlite3
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Optional, Sequence

import numpy as np

from clinref.data.database import ClinRefDatabase
from clinref.embeddings.core import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    create_embedder,
    dequantize_int8,
    format_query,
    normalize_matrix,
    read_meta,
    truncate_mrl,
)
from clinref.embeddings.hybrid import (
    KIND_CALC,
    KIND_SECTION,
    HybridFusionConfig,
    VectorHit,
    apply_tier2_section_boost,
    fuse_topics,
)
from clinref.evals.embeddings.lexical import (
    _lexical_search,
    _lexical_table_search,
    _pre_m1_lexical_search,
)
from clinref.evals.embeddings.metrics import (
    _aggregate_metrics,
    _best_threshold,
    _quantiles,
    _rank_of_targets,
    _roc_auc,
    compute_metrics,
    reciprocal_rank_fusion,
)
from clinref.evals.embeddings.queries import ALL_TOPIC_QUERY_CATEGORIES, FULL_QUERIES
from clinref.paths import CACHES_DIR


def _load_full_index_mixed(index_path: Path) -> dict[str, Any]:
    """Load Tier 1 (topics 256-d, tables 768-d, calcs 768-d) and UI media (kind=4 256-d)
    in RAM; keep Tier 2 sections (kind=1) on disk via SQLite index.
    """
    if not index_path.exists():
        raise FileNotFoundError(f"Embedding index not found: {index_path}")
    conn = sqlite3.connect(str(index_path))
    conn.row_factory = sqlite3.Row
    meta = read_meta(conn)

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
    kind1_count = int(conn.execute("SELECT COUNT(*) FROM doc_embeddings WHERE kind = 1").fetchone()[0])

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
    topic_titles: Optional[Mapping[str, str]] = None,
    section_cache: Optional[dict[str, tuple[list[dict[str, Any]], np.ndarray]]] = None,
) -> list[dict[str, Any]]:
    """Query Tier 2 kind=1 sections scoped by topic_ids, max-pooled per (entity_id, section_id)."""
    titles_map = topic_titles or {}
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
                        "topic_title": str(r["topic_title"]) or titles_map.get(str(r["entity_id"]), ""),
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


def _to_topic_hits(
    ranked_ids: Sequence[str],
    score_map: Mapping[str, float],
    topic_titles: Mapping[str, str],
    topic_subtypes: Mapping[str, str],
) -> list[VectorHit]:
    return [
        VectorHit(
            id=tid,
            score=float(score_map[tid]),
            topic_id=tid,
            section_id=None,
            title=topic_titles.get(tid, ""),
            heading="",
            subtype=topic_subtypes.get(tid, ""),
            kind=0,
        )
        for tid in ranked_ids
        if tid in score_map
    ]


def _to_calc_hits(
    calc_scores: Mapping[str, float],
    topic_titles: Mapping[str, str],
    topic_subtypes: Mapping[str, str],
) -> list[VectorHit]:
    ordered = sorted(calc_scores.items(), key=lambda kv: (-kv[1], kv[0]))[:10]
    return [
        VectorHit(
            id=cid,
            score=float(sc),
            topic_id=cid,
            section_id=None,
            title=topic_titles.get(cid, ""),
            heading="",
            subtype=topic_subtypes.get(cid, ""),
            kind=KIND_CALC,
        )
        for cid, sc in ordered
    ]


def _to_section_hits(sec_rows: Sequence[Mapping[str, Any]], topic_subtypes: Mapping[str, str]) -> list[VectorHit]:
    return [
        VectorHit(
            id=f"{r['topicId']}#{r['sectionId']}",
            score=float(r["score"]),
            topic_id=str(r["topicId"]),
            section_id=str(r["sectionId"]),
            title=str(r["topicTitle"]),
            heading=str(r["heading"]),
            subtype=topic_subtypes.get(str(r["topicId"]), ""),
            kind=KIND_SECTION,
        )
        for r in sec_rows
    ]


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
    """Embed all queries for search and question_answering tasks with versioned disk cache."""
    expected_ids = [q["id"] for q in queries]
    cache_key = f"{runtime}:{model_path.name if runtime == 'litert' else onnx_dir.name}:seq{max_seq_len}"
    if cache_path.exists():
        data = np.load(str(cache_path), allow_pickle=False)
        cached_ids = list(data["query_ids"].tolist()) if "query_ids" in data else []
        cached_key = str(data["cache_key"].tolist()) if "cache_key" in data else ""
        if (
            cached_ids == expected_ids
            and cached_key == cache_key
            and all(k in data for k in ("search", "question_answering"))
        ):
            print(f"[full-eval] loaded cached query embeddings from {cache_path}", flush=True)
            return {
                "search": data["search"].astype(np.float32),
                "question_answering": data["question_answering"].astype(np.float32),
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
        for task in ("search", "question_answering"):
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
        cache_key=np.asarray(cache_key),
        search=out["search"],
        question_answering=out["question_answering"],
    )
    print(f"[full-eval] total query embed time: {time.time() - t0:.1f}s (cached -> {cache_path})", flush=True)
    return out


def _run_full_eval(args: argparse.Namespace) -> int:
    """Offline full-corpus evaluation calling production `clinref.embeddings.hybrid`."""
    t_start = time.time()
    queries = FULL_QUERIES
    q_idx_by_id = {q["id"]: idx for idx, q in enumerate(queries)}

    print(f"[full-eval] loading mixed-dim index {args.index} ...", flush=True)
    idx = _load_full_index_mixed(args.index)
    db = ClinRefDatabase()
    try:
        print(
            f"[full-eval] loaded topics={len(idx['topic_ids'])} ({idx['topic_dim']}d) "
            f"tables={len(idx['table_groups'])} ({len(idx['table_items'])} chunks, {idx['table_dim']}d) "
            f"calcs={len(idx['calc_groups'])} ({len(idx['calc_items'])} chunks, {idx['calc_dim']}d) "
            f"media_ui={len(idx['media_groups'])} ({len(idx['media_items'])} chunks, {idx['media_dim']}d) "
            f"tier2_sections_on_disk={idx['kind1_count']}",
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
        q_256 = {task: truncate_mrl(mat, 256) for task, mat in q_embs.items()}
        q_768 = q_embs

        table_vecs_256 = truncate_mrl(idx["table_vecs"], 256) if idx["table_vecs"].size else idx["table_vecs"]
        calc_vecs_256 = truncate_mrl(idx["calc_vecs"], 256) if idx["calc_vecs"].size else idx["calc_vecs"]

        # Run lexical baselines with versioned cache (query_ids + fts_doc_count).
        lex_cache_path = args.query_cache.parent / "m3_lexical_cache.json"
        expected_fts_count = str(idx["meta"].get("fts_doc_count", ""))
        expected_qids = [q["id"] for q in queries]
        m1_lex: dict[str, dict[str, Any]] = {}
        pre_m1_lex: dict[str, dict[str, Any]] = {}
        lex_tables: dict[str, list[dict[str, Any]]] = {}
        loaded_lex = False
        if lex_cache_path.exists():
            try:
                cached_lex = json.loads(lex_cache_path.read_text(encoding="utf-8"))
                if (
                    cached_lex.get("query_ids") == expected_qids
                    and str(cached_lex.get("fts_doc_count", "")) == expected_fts_count
                ):
                    m1_lex = cached_lex["m1_lex"]
                    pre_m1_lex = cached_lex["pre_m1_lex"]
                    lex_tables = cached_lex["lex_tables"]
                    loaded_lex = True
                    print(f"[full-eval] loaded cached lexical baselines from {lex_cache_path}", flush=True)
            except Exception:
                pass
        if not loaded_lex:
            t_lex = time.time()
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
                        "fts_doc_count": expected_fts_count,
                        "m1_lex": m1_lex,
                        "pre_m1_lex": pre_m1_lex,
                        "lex_tables": lex_tables,
                    },
                    ensure_ascii=False,
                ),
                encoding="utf-8",
            )
            print(f"[full-eval] ran & cached lexical baselines in {time.time() - t_lex:.1f}s", flush=True)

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

        topic_scores_by_task: dict[str, np.ndarray] = {
            task: q_256[task] @ topic_vecs.T for task in ("search", "question_answering")
        }
        topic_ranked_by_task: dict[str, dict[str, list[str]]] = {"search": {}, "question_answering": {}}
        topic_score_map_by_task: dict[str, dict[str, dict[str, float]]] = {"search": {}, "question_answering": {}}
        # Include section_queries so shortlist/Tier-2 evaluation has precomputed topic/calc rankings.
        rank_queries = list({q["id"]: q for q in [*topic_queries, *section_queries]}.values())
        for task in ("search", "question_answering"):
            mat = topic_scores_by_task[task]
            for q in rank_queries:
                row = mat[q_idx_by_id[q["id"]]]
                top_order = np.argsort(-row, kind="mergesort")[:120]
                topic_ranked_by_task[task][q["id"]] = [topic_ids[int(i)] for i in top_order]
                topic_score_map_by_task[task][q["id"]] = {
                    topic_ids[int(i)]: float(row[int(i)]) for i in top_order
                }

        calc_scores_768: dict[str, dict[str, float]] = {}
        calc_ranked_768: dict[str, list[str]] = {}
        calc_ranked_256: dict[str, list[str]] = {}
        for q in rank_queries:
            qi = q_idx_by_id[q["id"]]
            c_ord, c_sc = _maxpool_entity_ranking(idx["calc_vecs"], idx["calc_items"], q_768["search"][qi])
            calc_ranked_768[q["id"]] = c_ord
            calc_scores_768[q["id"]] = c_sc
            c_ord2, _ = _maxpool_entity_ranking(calc_vecs_256, idx["calc_items"], q_256["search"][qi])
            calc_ranked_256[q["id"]] = c_ord2

        def _eval_topic_ranking(fn) -> tuple[dict[str, Any], dict[str, dict[str, Any]]]:
            by_cat: dict[str, list[dict[str, Any]]] = {}
            all_m: list[dict[str, Any]] = []
            for q in topic_queries:
                m = compute_metrics(fn(q), q["topic_targets"])
                by_cat.setdefault(q["category"], []).append(m)
                all_m.append(m)
            return _aggregate_metrics(all_m), {c: _aggregate_metrics(ms) for c, ms in by_cat.items()}

        # ------------------------------------------------------------------
        # 1. Production hybrid fusion vs lexical vs semantic vs naive RRF
        # ------------------------------------------------------------------
        prod_cfg = HybridFusionConfig()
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

        best_task = max(
            ("search", "question_answering"),
            key=lambda t: prefix_ab_topics[t]["semantic"]["overall"]["mrr@10"],
        )

        def _prod_tier1(q: Mapping[str, Any], cfg: HybridFusionConfig = prod_cfg, task: str = best_task):
            lex = m1_lex[q["id"]].get("results", [])
            mt = str(m1_lex[q["id"]].get("match_type", ""))
            sem_hits = _to_topic_hits(
                topic_ranked_by_task[task][q["id"]],
                topic_score_map_by_task[task][q["id"]],
                topic_titles,
                topic_subtypes,
            )
            calc_hits = _to_calc_hits(calc_scores_768.get(q["id"], {}), topic_titles, topic_subtypes)
            return fuse_topics(lex, sem_hits, mt, semantic_calcs=calc_hits, config=cfg)

        prod_t1_cache = {q["id"]: _prod_tier1(q) for q in topic_queries}
        prod_t1_overall, prod_t1_by_cat = _eval_topic_ranking(lambda q: prod_t1_cache[q["id"]].ranked_ids)
        naive_rrf_overall, naive_rrf_by_cat = _eval_topic_ranking(
            lambda q: reciprocal_rank_fusion(
                [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])],
                topic_ranked_by_task[best_task][q["id"]],
            )
        )

        # In-sample diagnostic sweep over production `fuse_topics` parameters (no wordlists).
        grid_results: list[dict[str, Any]] = []
        for w_sem in (0.8, 1.0, 1.2):
            for w_lex in (0.10, 0.15, 0.25, 0.35):
                for pin_exact in (False, True):
                    cfg = HybridFusionConfig(w_sem=w_sem, w_lex=w_lex, pin_exact=pin_exact)
                    overall_m, _ = _eval_topic_ranking(lambda q, c=cfg: _prod_tier1(q, cfg=c).ranked_ids)
                    grid_results.append({
                        "task": best_task,
                        "w_sem": w_sem,
                        "w_lex": w_lex,
                        "pin_exact": pin_exact,
                        "in_sample": True,
                        "overall": overall_m,
                    })
        grid_results.sort(key=lambda r: (-r["overall"]["mrr@10"], -r["overall"]["hit@1"], -r["overall"]["hit@10"]))

        calc_qs = [
            q for q in topic_queries
            if any(topic_subtypes.get(str(t)) == "calc_professional" for g in q["topic_targets"] for t in g)
        ]
        calc_ab = {
            "n": len(calc_qs),
            "dim_256": _aggregate_metrics([compute_metrics(calc_ranked_256[q["id"]], q["topic_targets"]) for q in calc_qs]),
            "dim_768": _aggregate_metrics([compute_metrics(calc_ranked_768[q["id"]], q["topic_targets"]) for q in calc_qs]),
        }

        # ------------------------------------------------------------------
        # 2. Table retrieval (pre-M1 vs M1 vs 256-d vs 768-d vs hybrid)
        # ------------------------------------------------------------------
        table_eval: dict[str, Any] = {
            "n": len(table_queries),
            "pool_size": len(idx["table_groups"]),
            **{
                k: []
                for k in (
                    "pre_m1_search_topics", "m1_search_topics", "lexical_fts_kind2",
                    "sem_256_search", "sem_768_search", "sem_256_qa", "sem_768_qa",
                    "hybrid_768_rrf", "hybrid_768_k1", "hybrid_768_k2", "hybrid_768_k3", "hybrid_768_k4",
                    "per_query",
                )
            },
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
            pref_pool = list(dict.fromkeys(m1_tbls[:2] + s768_s[:10]))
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
            table_eval["per_query"].append({
                "id": q["id"],
                "targets": q["table_targets"],
                "pre_m1_rank": _rank_of_targets(pre_tbls, q["table_targets"]),
                "m1_rank": _rank_of_targets(m1_tbls, q["table_targets"]),
                "fts_rank": _rank_of_targets(fts_tbls, q["table_targets"]),
                "sem_256_rank": _rank_of_targets(s256_s, q["table_targets"]),
                "sem_768_rank": _rank_of_targets(s768_s, q["table_targets"]),
                "hybrid_768_rank": _rank_of_targets(hyb_768, q["table_targets"]),
            })
        table_summary = {
            "n": table_eval["n"],
            "pool_size": table_eval["pool_size"],
            **{k: _aggregate_metrics(table_eval[k]) for k in table_eval if k not in ("n", "pool_size", "per_query")},
            "per_query": table_eval["per_query"],
        }

        # ------------------------------------------------------------------
        # 3. Tier 2 section pinpointing & production `apply_tier2_section_boost`
        # ------------------------------------------------------------------
        sec_cache: dict[str, tuple[list[dict[str, Any]], np.ndarray]] = {}
        shortlist_hits = {15: 0, 30: 0, 50: 0}
        shortlist_per_q: list[dict[str, Any]] = []
        sec_lex_m: list[dict[str, Any]] = []
        sec_sem_search_m: list[dict[str, Any]] = []
        sec_sem_qa_m: list[dict[str, Any]] = []
        sec_hyb_m: list[dict[str, Any]] = []
        e2e_k_hits: dict[int, dict[int, list[bool]]] = {sl: {k: [] for k in (2, 4, 6, 8)} for sl in (15, 30, 50)}
        t12_topic_metrics: list[dict[str, Any]] = []
        t1_topic_for_sec_metrics: list[dict[str, Any]] = []

        for q in section_queries:
            qi = q_idx_by_id[q["id"]]
            sec = q["section_target"]
            tid = str(sec["topic_id"])
            target_groups = [list(sec["section_ids"])]
            lex = m1_lex[q["id"]].get("results", [])
            lex_tids = [str(r["id"]) for r in lex]
            mt = str(m1_lex[q["id"]].get("match_type", ""))
            tier1 = prod_t1_cache.get(q["id"]) or _prod_tier1(q)
            fused_tids = tier1.ranked_ids
            sem_row = topic_scores_by_task[best_task][qi]
            sem_order = np.argsort(-sem_row, kind="mergesort")[:60]
            sem_tids = [topic_ids[int(i)] for i in sem_order]

            rank_in_fused = fused_tids.index(tid) + 1 if tid in fused_tids else None
            rank_in_lex = lex_tids.index(tid) + 1 if tid in lex_tids else None
            rank_in_sem = sem_tids.index(tid) + 1 if tid in sem_tids else None
            for sl in (15, 30, 50):
                if rank_in_fused is not None and rank_in_fused <= sl:
                    shortlist_hits[sl] += 1
            shortlist_per_q.append({
                "id": q["id"],
                "topic_id": tid,
                "topic_title": topic_titles.get(tid, ""),
                "section_targets": target_groups[0],
                "rank_lex": rank_in_lex,
                "rank_sem": rank_in_sem,
                "rank_fused": rank_in_fused,
            })

            scoped_lex = db.search_topic_sections_fts(tid, q["query"], search_query=q["query"], limit=100)
            lex_sids = [str(it.get("sectionId")) for it in scoped_lex if it.get("sectionId")]
            sec_lex_m.append(compute_metrics(lex_sids, target_groups))

            s_search_rows = _query_tier2_sections(idx["conn"], [tid], q_256["search"][qi], topic_titles=topic_titles, section_cache=sec_cache)
            s_qa_rows = _query_tier2_sections(idx["conn"], [tid], q_256["question_answering"][qi], topic_titles=topic_titles, section_cache=sec_cache)
            s_search_ids = [r["sectionId"] for r in s_search_rows]
            s_qa_ids = [r["sectionId"] for r in s_qa_rows]
            sec_sem_search_m.append(compute_metrics(s_search_ids, target_groups))
            sec_sem_qa_m.append(compute_metrics(s_qa_ids, target_groups))
            best_sec_ids = s_search_ids if best_task == "search" else s_qa_ids
            sec_hyb_m.append(compute_metrics(reciprocal_rank_fusion(lex_sids[:8], best_sec_ids[:24]), target_groups))

            t2_50 = _query_tier2_sections(idx["conn"], fused_tids[:50], q_256[best_task][qi], topic_titles=topic_titles, section_cache=sec_cache)
            target_set = set(target_groups[0])
            for sl in (15, 30, 50):
                allowed = set(fused_tids[:sl])
                filtered = [r for r in t2_50 if r["topicId"] in allowed]
                for k in (2, 4, 6, 8):
                    e2e_k_hits[sl][k].append(any(r["topicId"] == tid and r["sectionId"] in target_set for r in filtered[:k]))

            if q.get("topic_targets"):
                t1_topic_for_sec_metrics.append(compute_metrics(fused_tids, q["topic_targets"]))
                boosted = apply_tier2_section_boost(
                    tier1, lex, _to_section_hits(t2_50, topic_subtypes), mt, config=prod_cfg
                )
                t12_topic_metrics.append(compute_metrics(boosted, q["topic_targets"]))

        t2_all_t12: list[dict[str, Any]] = []
        t2_all_by_cat_t12: dict[str, list[dict[str, Any]]] = {}
        t_t2 = time.time()
        for q in topic_queries:
            qi = q_idx_by_id[q["id"]]
            lex = m1_lex[q["id"]].get("results", [])
            mt = str(m1_lex[q["id"]].get("match_type", ""))
            tier1 = prod_t1_cache[q["id"]]
            t2_rows = _query_tier2_sections(
                idx["conn"],
                tier1.ranked_ids[: prod_cfg.tier2_shortlist_size],
                q_256[best_task][qi],
                topic_titles=topic_titles,
                section_cache=sec_cache,
            )
            final_ids = apply_tier2_section_boost(
                tier1, lex, _to_section_hits(t2_rows, topic_subtypes), mt, config=prod_cfg
            )
            m12 = compute_metrics(final_ids, q["topic_targets"])
            t2_all_t12.append(m12)
            t2_all_by_cat_t12.setdefault(q["category"], []).append(m12)
        print(f"[full-eval] ran production Tier 1+2 boost across {len(topic_queries)} queries in {time.time() - t_t2:.1f}s", flush=True)

        # ------------------------------------------------------------------
        # 4. UI-only kind=4 graphic_algorithm evaluation + AI leak check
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
            with db._lock:
                rules = db._get_replac_rules()
                _, _, _, sig = db._normalize_query_tokens(q["query"].lower(), rules)
                hits4, _ = (
                    db._search_fts_with_and_fallback(sig, include_media=True, include_snippets=False, limit=50, kinds_override="d.kind = 4")
                    if sig
                    else ([], False)
                )
            alg_eval_lex.append(compute_metrics([str(h["entity_id"]) for h in hits4], q["algorithm_targets"]))
            m1_out = m1_lex[q["id"]]
            ai_leaks += sum(1 for tbl in (m1_out.get("matched_tables") or []) if str(tbl.get("graphicId")) in alg_ids_set)
            ai_leaks += sum(1 for res in (m1_out.get("results") or []) if str(res.get("id")) in alg_ids_set)

        # ------------------------------------------------------------------
        # 5. Abstention calibration (far-domain 52, near-domain 55, combined 107)
        # ------------------------------------------------------------------
        def _abstain_block(neg_list: Sequence[dict[str, Any]], task: str) -> dict[str, Any]:
            mat = topic_scores_by_task[task]
            pos_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in topic_queries]
            neg_max = [float(np.max(mat[q_idx_by_id[q["id"]]])) for q in neg_list]
            lex_spurious = sum(1 for q in neg_list if len(m1_lex[q["id"]].get("results", [])) > 0) / len(neg_list) if neg_list else 0.0
            pos_margin = [float(np.diff(np.sort(mat[q_idx_by_id[q["id"]]])[-2:])[0]) for q in topic_queries]
            neg_margin = [float(np.diff(np.sort(mat[q_idx_by_id[q["id"]]])[-2:])[0]) for q in neg_list]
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

        negation_diag: list[dict[str, Any]] = []
        for q in topic_queries:
            if q["category"] != "negation":
                continue
            lex_ids = [str(r["id"]) for r in m1_lex[q["id"]].get("results", [])]
            sem_ids = topic_ranked_by_task[best_task][q["id"]]
            hyb_ids = prod_t1_cache[q["id"]].ranked_ids
            tracked = sorted({str(t) for g in q["topic_targets"] for t in g} | set(q.get("diagnostic_topics", [])))
            negation_diag.append({
                "id": q["id"],
                "query": q["query"],
                "lex_ranks": {t: (lex_ids.index(t) + 1 if t in lex_ids else None) for t in tracked},
                "sem_ranks": {t: (sem_ids.index(t) + 1 if t in sem_ids else None) for t in tracked},
                "hyb_ranks": {t: (hyb_ids.index(t) + 1 if t in hyb_ids else None) for t in tracked},
            })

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
            "production_config": {
                "task": best_task,
                "w_sem": prod_cfg.w_sem,
                "w_lex": prod_cfg.w_lex,
                "pin_exact": prod_cfg.pin_exact,
                "pin_count": prod_cfg.pin_count,
                "tier2_shortlist_size": prod_cfg.tier2_shortlist_size,
                "low_confidence_threshold": prod_cfg.low_confidence_threshold,
            },
            "four_way_topics": {
                "m1_lexical": {"overall": lex_topic_overall, "by_category": lex_topic_by_cat},
                "tier1_naive_rrf": {"overall": naive_rrf_overall, "by_category": naive_rrf_by_cat},
                "tier1_production": {"overall": prod_t1_overall, "by_category": prod_t1_by_cat},
                "tier1_plus_tier2_production": {
                    "overall": _aggregate_metrics(t2_all_t12),
                    "by_category": {c: _aggregate_metrics(ms) for c, ms in t2_all_by_cat_t12.items()},
                },
            },
            "prefix_ab_topics": prefix_ab_topics,
            "calc_dim_ab": calc_ab,
            "fusion_grid_top10_in_sample": grid_results[:10],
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
            "abstention": abstention_full,
            "negation_diagnostics": negation_diag,
            "elapsed_seconds": round(time.time() - t_start, 2),
        }

        args.out_json.parent.mkdir(parents=True, exist_ok=True)
        args.out_json.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

        def _fm(m: dict[str, Any]) -> str:
            if not m or m.get("n", 0) == 0:
                return "n=0"
            return f"R@1={m['hit@1']:.3f} R@3={m['hit@3']:.3f} R@5={m['hit@5']:.3f} R@10={m['hit@10']:.3f} MRR={m['mrr@10']:.3f}"

        print(f"\n=== Full-Corpus Production-Parity Eval ({len(queries)} queries, {time.time() - t_start:.1f}s) ===")
        print(f"Topics (n={len(topic_queries)}):")
        print(f"  M1 lexical            : {_fm(lex_topic_overall)}")
        print(f"  T1 sem[search]        : {_fm(prefix_ab_topics['search']['semantic']['overall'])}")
        print(f"  T1 sem[qa]            : {_fm(prefix_ab_topics['question_answering']['semantic']['overall'])}")
        print(f"  T1 naive RRF          : {_fm(naive_rrf_overall)}")
        print(f"  T1 production         : {_fm(prod_t1_overall)}  (task={best_task}, w_sem={prod_cfg.w_sem}, w_lex={prod_cfg.w_lex})")
        print(f"  T1+T2 production      : {_fm(report['four_way_topics']['tier1_plus_tier2_production']['overall'])}")
        print(f"\nCalculators (n={calc_ab['n']}): 256d={_fm(calc_ab['dim_256'])} | 768d={_fm(calc_ab['dim_768'])}")
        print(f"\nTables (n={table_summary['n']}, pool={table_summary['pool_size']}):")
        for k in ("pre_m1_search_topics", "m1_search_topics", "lexical_fts_kind2", "sem_256_search", "sem_768_search", "hybrid_768_rrf"):
            print(f"  {k:<22}: {_fm(table_summary[k])}")
        print(f"\nSections (n={len(section_queries)}) shortlist_recall={report['section_and_tier2']['shortlist_recall']}")
        print(f"  In-topic hybrid RRF   : {_fm(report['section_and_tier2']['in_topic_hybrid_rrf'])}")
        print(f"UI-Only Algorithms (kind=4, AI leaks={ai_leaks}): sem256={_fm(report['algorithm_ui_only']['sem_256_search'])}")
        print("\nAbstention (AUC / best_thr / bal_acc / lex_spurious):")
        for task in ("search", "question_answering"):
            for subset in ("far_domain", "near_domain", "combined"):
                b = abstention_full[task][subset]
                bt = b["best_threshold"] or {}
                print(
                    f"  {task:<18} {subset:<12} AUC={b['roc_auc_max_sim']:.3f} marginAUC={b['roc_auc_margin']:.3f} "
                    f"thr={bt.get('threshold',0):.3f} bal={bt.get('balanced_accuracy',0):.3f} "
                    f"neg_med={b['neg_max_quantiles']['median']:.3f} neg_max={b['neg_max_quantiles']['max']:.3f} "
                    f"lex_spur={b['lexical_spurious_rate']:.2f}"
                )
        print(f"\nWrote eval JSON -> {args.out_json}", flush=True)
        return 0
    finally:
        db.close()
        idx["conn"].close()


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Full-corpus production-parity EmbeddingGemma 2 evaluation for ClinRef"
    )
    sub = parser.add_subparsers(dest="command", required=True)
    full = sub.add_parser("full-eval", help="Full-corpus evaluation & calibration gate")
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
