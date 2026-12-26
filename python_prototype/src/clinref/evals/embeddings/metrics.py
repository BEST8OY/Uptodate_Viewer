"""Ranking, fusion, and calibration metrics for EmbeddingGemma 2 evaluations."""
from __future__ import annotations

import math
from typing import Any, Optional, Sequence

from clinref.evals.embeddings.queries import RRF_K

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


