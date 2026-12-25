#!/usr/bin/env python3
"""Offline Phase 0 benchmark for local EmbeddingGemma 2 retrieval in ClinRef.

This script compares three retrieval modes without any online LLM/API calls:

1. ``lexical``: the current production baseline in ``ClinRefDatabase``
   (``search_topics_detailed`` for topics, topic-scoped FTS5 for sections,
   kind-2 FTS5 for tables).
2. ``semantic``: cosine similarity of local EmbeddingGemma 2 embeddings over
   a shared candidate pool (topics, table graphics, or topic sections).
3. ``hybrid``: Reciprocal Rank Fusion (RRF, k=60) of the lexical ranking and
   the semantic ranking.

Because embedding the full 21.7k-topic / 500k-doc corpus on this laptop would
take many hours, Phase 0 evaluates a candidate-pool benchmark:

- all ground-truth target topics/docs/tables;
- lexical candidates surfaced by the production search for every benchmark
  query (top-N topics, matched sections, matched tables);
- every non-empty section for a small set of long multi-section topics (for
  unbiased topic-scoped section pinpointing);
- seeded random distractors (topics, docs, tables, calculators).

Usage
-----
1. Prepare the benchmark candidate pool (runs production lexical search and
   writes ``topic_ids.json`` / ``doc_ids.json`` for the index builder)::

       uv run python eval_embeddings.py prepare --out-dir /tmp/opencode/embedding_phase0

2. Build the benchmark embedding index using the regular builder::

       uv run python build_embeddings.py \\
           --output /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \\
           --overwrite --scope all --dim 768 --runtime onnx \\
           --topic-ids-file /tmp/opencode/embedding_phase0/topic_ids.json \\
           --doc-ids-file /tmp/opencode/embedding_phase0/doc_ids.json

3. Run the evaluation and write JSON results::

       uv run python eval_embeddings.py run \\
           --index /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \\
           --out-json /tmp/opencode/embedding_phase0/results.json
"""
from __future__ import annotations

import argparse
import json
import math
import random
import sqlite3
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional, Sequence

import numpy as np

from database import ClinRefDatabase
from embeddings import (
    DEFAULT_LITERT_MODEL,
    DEFAULT_ONNX_DIR,
    PROJECT_ROOT,
    SUPPORTED_DIMS,
    create_embedder,
    dequantize_int8,
    format_query,
    normalize_matrix,
    read_meta,
    truncate_mrl,
)

RRF_K = 60
HYBRID_VARIANTS = (
    "balanced",
    "lex12_semall",
    "lex12_sem12",
    "lex50_semall",
    "weighted_lex05",
)
DEFAULT_OUT_DIR = Path("/tmp/opencode/embedding_phase0")


# ---------------------------------------------------------------------------
# Curated Phase 0 query set
# ---------------------------------------------------------------------------

def _q(
    qid: str,
    category: str,
    query: str,
    *,
    topics: Optional[Sequence[Sequence[str]]] = None,
    tables: Optional[Sequence[Sequence[str]]] = None,
    section: Optional[dict[str, Any]] = None,
    expect_abstain: bool = False,
    diagnostic_topics: Optional[Sequence[str]] = None,
    notes: str = "",
) -> dict[str, Any]:
    return {
        "id": qid,
        "category": category,
        "query": query,
        "topic_targets": [list(group) for group in (topics or [])],
        "table_targets": [list(group) for group in (tables or [])],
        "section_target": section,
        "expect_abstain": expect_abstain,
        "diagnostic_topics": list(diagnostic_topics or []),
        "notes": notes,
    }


QUERIES: list[dict[str, Any]] = [
    # --- eval_retrieval.py parity cases (topic-level retrieval targets) ---
    _q(
        "eval-afib-rate-control",
        "eval_retrieval",
        "initial rate control medication and dose for new onset atrial fibrillation",
        topics=[["1022"]],
        notes="eval_retrieval.py afib-rate-control-sanitization",
    ),
    _q(
        "eval-curb65",
        "eval_retrieval",
        "CURB-65 severity score criteria point values community acquired pneumonia",
        topics=[["16316"]],
        notes="eval_retrieval.py curb65-calculator-short-circuit",
    ),
    _q(
        "eval-paxlovid",
        "eval_retrieval",
        "nirmatrelvir ritonavir Paxlovid COVID-19 dosing",
        topics=[["134695"]],
        notes="Paxlovid is a brand name; monograph title uses nirmatrelvir and ritonavir",
    ),
    _q(
        "eval-simvastatin",
        "eval_retrieval",
        "simvastatin drug information dosing interactions",
        topics=[["9923"]],
        notes="eval_retrieval.py paxlovid-simvastatin-multi-drug",
    ),
    _q(
        "eval-apixaban",
        "eval_retrieval",
        "apixaban oral dosing renal dose adjustment nonvalvular atrial fibrillation",
        topics=[["85642"]],
        notes="eval_retrieval.py apixaban-monograph-dosing",
    ),
    _q(
        "eval-copd-exacerbation",
        "eval_retrieval",
        "acute exacerbation of COPD inpatient management ventilatory support",
        topics=[["1461"]],
        notes="eval_retrieval.py copd-exacerbation-long-article-pinpoint",
    ),
    _q(
        "eval-gout-flare",
        "eval_retrieval",
        "acute gout flare treatment colchicine NSAIDs glucocorticoids",
        topics=[["1666"]],
        notes="eval_retrieval.py gout-colchicine-conversational-sanitization",
    ),
    _q(
        "eval-cha2ds2-vasc",
        "eval_retrieval",
        "CHA2DS2-VASc score nonvalvular atrial fibrillation stroke risk",
        topics=[["99815"]],
        notes="eval_retrieval.py cha2ds2-vasc-calculator-short-circuit",
    ),
    _q(
        "eval-methotrexate",
        "eval_retrieval",
        "methotrexate oral dosing rheumatoid arthritis boxed warning",
        topics=[["9630"]],
        notes="eval_retrieval.py methotrexate-boxed-warning-monograph",
    ),
    _q(
        "eval-enoxaparin",
        "eval_retrieval",
        "enoxaparin renal dose adjustment CrCl less than 30 deep vein thrombosis",
        topics=[["9407"]],
        notes="eval_retrieval.py enoxaparin-in-topic-section-search",
    ),
    # --- lay / consumer phrasing & semantic synonyms ---
    _q(
        "lay-blood-thinner-af",
        "lay",
        "blood thinner for irregular heartbeat",
        topics=[["1031", "1022"]],
        notes="AF oral anticoagulants preferred; AF overview also acceptable",
    ),
    _q(
        "lay-bladder-infection",
        "lay",
        "antibiotics for bladder infection in young woman",
        topics=[["8063"]],
    ),
    _q(
        "lay-furosemide",
        "lay",
        "water pill furosemide side effects and dose",
        topics=[["2310"]],
    ),
    _q(
        "lay-steroid-side-effects",
        "lay",
        "steroid medication side effects",
        topics=[["7988", "132212"]],
        notes="Major adverse effects review preferred; systemic glucocorticoid drug info acceptable",
    ),
    _q(
        "lay-low-platelets",
        "lay",
        "low platelet count treatment",
        topics=[["6677", "6678"]],
        notes="ITP treatment topics; diagnostic approach 6680 is less specific",
    ),
    _q(
        "lay-high-potassium-emergency",
        "lay",
        "high potassium emergency treatment",
        topics=[["2332"]],
    ),
    _q(
        "lay-high-potassium-ecg",
        "lay",
        "high potassium ECG changes",
        topics=[["2342"]],
    ),
    _q(
        "lay-pregnancy-seizures-mag",
        "lay",
        "seizures in pregnancy magnesium sulfate",
        topics=[["1662"]],
    ),
    _q(
        "lay-migraine-acute",
        "lay",
        "acute migraine attack medication",
        topics=[["3347"]],
    ),
    _q(
        "lay-smoking-cessation-varenicline",
        "lay",
        "stop smoking medication varenicline",
        topics=[["16635"]],
    ),
    _q(
        "lay-shingles-vaccine",
        "lay",
        "shingles vaccine age",
        topics=[["8343"]],
    ),
    _q(
        "lay-kidney-stones-prevention",
        "lay",
        "prevent kidney stones from coming back",
        topics=[["7373"]],
    ),
    _q(
        "lay-doac-bleeding",
        "lay",
        "reversal of bleeding from blood thinners",
        topics=[["94788"]],
    ),
    _q(
        "lay-preeclampsia-delivery",
        "lay",
        "when to deliver baby with preeclampsia",
        topics=[["6825"]],
    ),
    _q(
        "lay-thyroid-storm",
        "lay",
        "thyroid storm treatment beta blocker",
        topics=[["7885"]],
    ),
    _q(
        "lay-dka",
        "lay",
        "diabetic ketoacidosis fluids insulin",
        topics=[["1795"]],
    ),
    _q(
        "lay-asthma-home",
        "lay",
        "asthma attack home treatment steroid",
        topics=[["528"]],
    ),
    _q(
        "lay-asthma-severe",
        "lay",
        "severe asthma attack emergency treatment",
        topics=[["119093"]],
    ),
    _q(
        "lay-brainstem-migraine",
        "lay",
        "migraine with brainstem aura treatment",
        topics=[["3352"]],
    ),
    _q(
        "lay-smoking-overview",
        "lay",
        "best way to help patient quit smoking",
        topics=[["16634"]],
    ),
    _q(
        "lay-shingles-vaccine-drug",
        "lay",
        "shingles vaccine drug information",
        topics=[["115325"]],
    ),
    # --- clinical abbreviations / acronyms ---
    _q("abbrev-af-anticoag", "abbrev", "AF oral anticoagulant choice", topics=[["1031"]]),
    _q("abbrev-doac-reversal", "abbrev", "DOAC bleeding reversal", topics=[["94788"]]),
    _q("abbrev-cap-inpatient", "abbrev", "CAP antibiotics inpatient", topics=[["7027"]]),
    _q("abbrev-copd-nippv", "abbrev", "COPD exacerbation NIPPV", topics=[["1461"]]),
    _q("abbrev-dka", "abbrev", "DKA treatment protocol", topics=[["1795"]]),
    _q("abbrev-itp", "abbrev", "ITP treatment adults", topics=[["6677", "6678"]]),
    _q("abbrev-hzv-vaccine", "abbrev", "HZV vaccine", topics=[["8343", "115325"]]),
    _q("abbrev-afib-rate", "abbrev", "AFib rate control", topics=[["1022"]]),
    _q("abbrev-enoxaparin", "abbrev", "enoxaparin renal dosing", topics=[["9407"]]),
    # --- multilingual (Spanish) ---
    _q(
        "ml-es-af-anticoag",
        "multilingual",
        "fibrilación auricular anticoagulación",
        topics=[["1031"]],
    ),
    _q(
        "ml-es-migraine",
        "multilingual",
        "tratamiento de la migraña aguda",
        topics=[["3347"]],
    ),
    _q(
        "ml-es-shingles-vaccine",
        "multilingual",
        "vacuna contra el herpes zóster",
        topics=[["8343"]],
    ),
    _q(
        "ml-es-hyperkalemia",
        "multilingual",
        "hiperpotasemia tratamiento de emergencia",
        topics=[["2332"]],
    ),
    _q(
        "ml-es-heart-failure-diuretic",
        "multilingual",
        "insuficiencia cardíaca aguda diurético",
        topics=[["3450"]],
    ),
    # --- negation / constraint-sensitive (tracked separately for diagnostics) ---
    _q(
        "neg-af-no-inr",
        "negation",
        "blood thinner for AF without INR monitoring",
        topics=[["1031"]],
        diagnostic_topics=["10050", "1022"],
        notes="Ideal answer is DOAC-capable AF anticoagulation topic; warfarin monograph is tracked",
    ),
    _q(
        "neg-gout-no-nsaid",
        "negation",
        "treat gout flare without NSAIDs",
        topics=[["1666"]],
        notes="Ideal answer is gout flare treatment (NSAID alternatives); pure lexical may surface generic gout",
    ),
    # --- table graphics retrieval ---
    _q(
        "table-af-rate-control",
        "table",
        "urgent rate control IV doses atrial fibrillation table",
        tables=[["141646"]],
    ),
    _q(
        "table-cap-inpatient",
        "table",
        "empiric antibiotics community acquired pneumonia hospitalized adults table",
        tables=[["150234"]],
    ),
    _q(
        "table-hyperkalemia",
        "table",
        "rapid overview emergency management hyperkalemia adults",
        tables=[["74169"]],
    ),
    _q(
        "table-asthma-emergency",
        "table",
        "severe asthma exacerbation adults emergency management rapid overview",
        tables=[["54125"]],
    ),
    _q(
        "table-dka",
        "table",
        "diabetic ketoacidosis adults rapid overview emergency management",
        tables=[["57723"]],
    ),
    _q(
        "table-glucocorticoid-adverse",
        "table",
        "major adverse effects systemic glucocorticoid therapy table",
        tables=[["65998"]],
    ),
    _q(
        "table-preeclampsia-delivery",
        "table",
        "indications for delivery in preeclampsia table",
        tables=[["53763"]],
    ),
    _q(
        "table-migraine-criteria",
        "table",
        "diagnostic criteria migraine with and without aura table",
        tables=[["50876"]],
    ),
    # --- topic-scoped section pinpointing ---
    _q(
        "sec-1031-doac-dosing",
        "section",
        "DOAC dosing in atrial fibrillation",
        section={
            "topic_id": "1031",
            "section_ids": ["H535082484"],
        },
    ),
    _q(
        "sec-1031-anticoag-choice",
        "section",
        "how to choose anticoagulant for atrial fibrillation",
        section={
            "topic_id": "1031",
            "section_ids": ["H2876030080"],
        },
    ),
    _q(
        "sec-1662-magnesium",
        "section",
        "magnesium sulfate prophylaxis for eclampsia seizures",
        section={
            "topic_id": "1662",
            "section_ids": ["H3541225572"],
        },
    ),
    _q(
        "sec-1461-nippv",
        "section",
        "noninvasive positive pressure ventilation indications in COPD exacerbation",
        section={
            "topic_id": "1461",
            "section_ids": ["H2599434515"],
        },
    ),
    _q(
        "sec-9407-renal-dosing",
        "section",
        "enoxaparin dose adjustment severe renal impairment CrCl below 30",
        section={
            "topic_id": "9407",
            "section_ids": ["F50991262"],
        },
    ),
    _q(
        "sec-8063-first-line-cystitis",
        "section",
        "first line antibiotic for acute simple cystitis",
        section={
            "topic_id": "8063",
            "section_ids": ["H207461713", "H3563888118", "H2761251353"],
        },
    ),
    # --- non-medical negatives (abstention calibration) ---
    _q("neg-car-tire", "negative", "flat car tire repair", expect_abstain=True),
    _q("neg-sourdough", "negative", "best sourdough bread recipe", expect_abstain=True),
    _q("neg-stock-market", "negative", "stock market crash prediction", expect_abstain=True),
    _q("neg-python", "negative", "python asyncio tutorial", expect_abstain=True),
    _q("neg-weather", "negative", "weather forecast tomorrow", expect_abstain=True),
    _q("neg-puppy", "negative", "how to train a puppy to sit", expect_abstain=True),
    _q("neg-flights", "negative", "cheap flights to Paris", expect_abstain=True),
    _q("neg-faucet", "negative", "how to fix a leaking faucet", expect_abstain=True),
]

PINPOINT_TOPICS = sorted(
    {
        q["section_target"]["topic_id"]
        for q in QUERIES
        if q.get("section_target")
    },
    key=lambda x: int(x) if x.isdigit() else 0,
)

TOPIC_QUERY_CATEGORIES = (
    "eval_retrieval",
    "lay",
    "abbrev",
    "multilingual",
    "negation",
)


# ---------------------------------------------------------------------------
# Ranking metrics and helpers
# ---------------------------------------------------------------------------

def reciprocal_rank_fusion(
    lexical_ids: Sequence[str],
    semantic_ids: Sequence[str],
    *,
    k: int = RRF_K,
    lexical_weight: float = 1.0,
    semantic_weight: float = 1.0,
) -> list[str]:
    """Fuse two ordered ID lists with Reciprocal Rank Fusion (RRF)."""
    scores: dict[str, float] = {}
    seen_lexical: set[str] = set()
    for rank, item in enumerate(lexical_ids, start=1):
        if item not in seen_lexical:
            seen_lexical.add(item)
            scores[item] = scores.get(item, 0.0) + lexical_weight / (k + rank)
    seen_semantic: set[str] = set()
    for rank, item in enumerate(semantic_ids, start=1):
        if item not in seen_semantic:
            seen_semantic.add(item)
            scores[item] = scores.get(item, 0.0) + semantic_weight / (k + rank)
    # Preserve semantic order as a deterministic tie-breaker.
    sem_index = {item: idx for idx, item in enumerate(semantic_ids)}
    ordered = sorted(
        scores.items(),
        key=lambda kv: (-kv[1], sem_index.get(kv[0], 10**9), kv[0]),
    )
    return [item for item, _ in ordered]


def hybrid_rrf_variants(
    lexical_ids: Sequence[str],
    semantic_ids: Sequence[str],
    *,
    balanced_lex_k: int = 12,
) -> dict[str, list[str]]:
    """Compute truncated/weighted RRF fusion variants for hybrid comparison.

    The naive ``lex50_semall`` variant fuses a long lexical list (top 50) with
    the full semantic pool. Because many lexical-only items receive non-zero
    RRF mass, that variant can dilute strong semantic hits. The ``balanced``
    variant mirrors production ``searchTopics`` output (top 12 lexical items,
    or top 8 for section scoping) and merges with the semantic top 24.
    """
    return {
        "balanced": reciprocal_rank_fusion(
            list(lexical_ids)[:balanced_lex_k], list(semantic_ids)[:24]
        ),
        "lex12_semall": reciprocal_rank_fusion(
            list(lexical_ids)[:12], list(semantic_ids)
        ),
        "lex12_sem12": reciprocal_rank_fusion(
            list(lexical_ids)[:12], list(semantic_ids)[:12]
        ),
        "lex50_semall": reciprocal_rank_fusion(
            list(lexical_ids), list(semantic_ids)
        ),
        "weighted_lex05": reciprocal_rank_fusion(
            list(lexical_ids)[: balanced_lex_k],
            list(semantic_ids),
            lexical_weight=0.5,
        ),
    }


def compute_metrics(
    ranked_ids: Sequence[str],
    target_groups: Sequence[Sequence[str]],
    *,
    mrr_cutoff: int = 10,
) -> dict[str, Any]:
    """Compute Recall@k / MRR for a query with any-of groups (all groups required)."""
    if not target_groups:
        raise ValueError("target_groups must not be empty")
    order = {str(item): idx for idx, item in enumerate(ranked_ids)}
    group_ranks: list[Optional[int]] = []
    for group in target_groups:
        ranks = [order[str(target)] + 1 for target in group if str(target) in order]
        group_ranks.append(min(ranks) if ranks else None)

    def _all_within(k: int) -> bool:
        return all(r is not None and r <= k for r in group_ranks)

    if all(r is not None and r <= mrr_cutoff for r in group_ranks):
        mrr = 1.0 / max(int(r) for r in group_ranks if r is not None)
    else:
        mrr = 0.0
    return {
        "hit@1": _all_within(1),
        "hit@3": _all_within(3),
        "hit@5": _all_within(5),
        "hit@10": _all_within(10),
        "mrr@10": mrr,
        "group_ranks": group_ranks,
    }


def _aggregate_metrics(metric_list: Sequence[dict[str, Any]]) -> dict[str, Any]:
    n = len(metric_list)
    if n == 0:
        return {"n": 0}
    out: dict[str, Any] = {"n": n}
    for key in ("hit@1", "hit@3", "hit@5", "hit@10"):
        out[key] = sum(1 for m in metric_list if m[key]) / n
    out["mrr@10"] = sum(float(m["mrr@10"]) for m in metric_list) / n
    return out


def _rank_of_targets(
    ranked_ids: Sequence[str], target_groups: Sequence[Sequence[str]]
) -> list[Optional[int]]:
    order = {str(item): idx for idx, item in enumerate(ranked_ids)}
    out: list[Optional[int]] = []
    for group in target_groups:
        ranks = [order[str(t)] + 1 for t in group if str(t) in order]
        out.append(min(ranks) if ranks else None)
    return out


def _roc_auc(pos_scores: Sequence[float], neg_scores: Sequence[float]) -> Optional[float]:
    if not pos_scores or not neg_scores:
        return None
    wins = 0.0
    total = 0
    for p in pos_scores:
        for n in neg_scores:
            total += 1
            if p > n:
                wins += 1.0
            elif p == n:
                wins += 0.5
    return wins / total


def _best_threshold(
    pos_scores: Sequence[float], neg_scores: Sequence[float]
) -> Optional[dict[str, Any]]:
    if not pos_scores or not neg_scores:
        return None
    candidates = sorted(set([*pos_scores, *neg_scores]))
    best: Optional[dict[str, Any]] = None
    for threshold in candidates:
        tp = sum(1 for p in pos_scores if p >= threshold)
        fn = len(pos_scores) - tp
        tn = sum(1 for n in neg_scores if n < threshold)
        fp = len(neg_scores) - tn
        tpr = tp / len(pos_scores)
        tnr = tn / len(neg_scores)
        balanced = 0.5 * (tpr + tnr)
        if best is None or balanced > best["balanced_accuracy"]:
            best = {
                "threshold": float(threshold),
                "balanced_accuracy": float(balanced),
                "tpr": float(tpr),
                "tnr": float(tnr),
                "false_accepts": int(fp),
                "false_rejects": int(fn),
            }
    return best


def _quantiles(values: Sequence[float]) -> dict[str, float]:
    if not values:
        return {}
    arr = np.asarray(values, dtype=np.float32)
    q = np.percentile(arr, [0, 10, 50, 90, 100])
    return {
        "min": float(q[0]),
        "p10": float(q[1]),
        "median": float(q[2]),
        "p90": float(q[3]),
        "max": float(q[4]),
    }


def _short_list(ids: Sequence[str], limit: int = 10) -> list[str]:
    return [str(x) for x in ids[:limit]]


# ---------------------------------------------------------------------------
# Database / index loading helpers
# ---------------------------------------------------------------------------

def _open_fts() -> sqlite3.Connection:
    fts_path = PROJECT_ROOT / "clinref_fts5.db"
    if not fts_path.exists():
        raise FileNotFoundError(f"FTS database not found: {fts_path}")
    conn = sqlite3.connect(str(fts_path))
    conn.row_factory = sqlite3.Row
    return conn


def _lookup_topic_titles(conn: sqlite3.Connection, topic_ids: Sequence[str]) -> dict[str, str]:
    titles: dict[str, str] = {}
    unique_ids = list(dict.fromkeys(str(t) for t in topic_ids if str(t)))
    for start in range(0, len(unique_ids), 400):
        chunk = unique_ids[start : start + 400]
        placeholders = ",".join("?" for _ in chunk)
        rows = conn.execute(
            f"SELECT DISTINCT entity_id, topic_title FROM fts_docs "
            f"WHERE entity_id IN ({placeholders})",
            chunk,
        ).fetchall()
        for row in rows:
            titles.setdefault(str(row["entity_id"]), str(row["topic_title"]))
    return titles


def _lookup_section_doc_ids(
    conn: sqlite3.Connection, pairs: Sequence[tuple[str, str]]
) -> dict[tuple[str, str], int]:
    out: dict[tuple[str, str], int] = {}
    unique_pairs = list(dict.fromkeys((str(t), str(s)) for t, s in pairs))
    for start in range(0, len(unique_pairs), 200):
        chunk = unique_pairs[start : start + 200]
        clause = " OR ".join("(entity_id = ? AND section_id = ?)" for _ in chunk)
        params: list[str] = []
        for t, s in chunk:
            params.extend([t, s])
        rows = conn.execute(
            f"SELECT id, entity_id, section_id FROM fts_docs "
            f"WHERE kind = 1 AND ({clause})",
            params,
        ).fetchall()
        for row in rows:
            out[(str(row["entity_id"]), str(row["section_id"]))] = int(row["id"])
    return out


def _lexical_search(db: ClinRefDatabase, query: str, limit: int = 50) -> dict[str, Any]:
    return db.search_topics_detailed(query, limit=limit)


def _lexical_table_search(
    db: ClinRefDatabase, query: str, limit: int = 50
) -> list[dict[str, Any]]:
    """Run production kind-2 FTS5 table ranking for a query."""
    clean = query.strip().lower()
    if not clean:
        return []
    with db._lock:  # mirrors ClinRefDatabase.search_topics_detailed internals
        rules = db._get_replac_rules()
        _, _, _, sig_tokens = db._normalize_query_tokens(clean, rules)
        if not sig_tokens:
            return []
        hits, _ = db._search_fts_with_and_fallback(
            sig_tokens,
            include_media=False,
            include_snippets=False,
            limit=limit,
            kinds_override="d.kind = 2",
        )
        return hits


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
        "SELECT topic_id, title, dim, scale, vector FROM topic_embeddings ORDER BY topic_id"
    ).fetchall()
    doc_rows = conn.execute(
        "SELECT doc_id, kind, entity_id, section_id, topic_subtype, topic_title, "
        "heading, dim, scale, vector FROM doc_embeddings ORDER BY doc_id"
    ).fetchall()

    if not topic_rows:
        raise ValueError("Index contains no topic_embeddings")
    index_dim = int(topic_rows[0]["dim"])
    topic_ids = [str(r["topic_id"]) for r in topic_rows]
    topic_titles = {str(r["topic_id"]): str(r["title"]) for r in topic_rows}
    topic_vectors = np.stack(
        [
            dequantize_int8(bytes(r["vector"]), float(r["scale"]), int(r["dim"]))
            for r in topic_rows
        ],
        axis=0,
    ).astype(np.float32)
    topic_vectors = normalize_matrix(topic_vectors)

    doc_meta: list[dict[str, Any]] = []
    doc_vectors = np.zeros((len(doc_rows), index_dim), dtype=np.float32)
    for idx, row in enumerate(doc_rows):
        doc_meta.append(
            {
                "doc_id": int(row["doc_id"]),
                "kind": int(row["kind"]),
                "entity_id": str(row["entity_id"]),
                "section_id": row["section_id"],
                "topic_title": str(row["topic_title"]),
                "heading": str(row["heading"]),
            }
        )
        vec = dequantize_int8(
            bytes(row["vector"]), float(row["scale"]), int(row["dim"])
        )
        doc_vectors[idx] = vec
    if len(doc_rows):
        doc_vectors = normalize_matrix(doc_vectors)

    doc_id_to_idx = {m["doc_id"]: idx for idx, m in enumerate(doc_meta)}
    section_lookup: dict[tuple[str, str], int] = {}
    table_lookup: dict[str, int] = {}
    sections_by_topic: dict[str, list[int]] = {}
    table_indices: list[int] = []
    for idx, m in enumerate(doc_meta):
        if m["kind"] == 1 and m["section_id"]:
            sid = str(m["section_id"])
            section_lookup[(m["entity_id"], sid)] = idx
            sections_by_topic.setdefault(m["entity_id"], []).append(idx)
        elif m["kind"] == 2:
            table_lookup[m["entity_id"]] = idx
            table_indices.append(idx)

    conn.close()
    return {
        "path": index_path,
        "meta": meta,
        "index_dim": index_dim,
        "topic_ids": topic_ids,
        "topic_titles": topic_titles,
        "topic_vectors": topic_vectors,
        "doc_meta": doc_meta,
        "doc_vectors": doc_vectors,
        "doc_id_to_idx": doc_id_to_idx,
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

    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    if args.command == "prepare":
        return _prepare(args)
    if args.command == "run":
        return _run_eval(args)
    raise ValueError(f"Unknown command: {args.command}")


if __name__ == "__main__":
    raise SystemExit(main())
