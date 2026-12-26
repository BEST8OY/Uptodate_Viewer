"""EmbeddingGemma 2 offline evaluation package (split from eval_embeddings.py)."""

from clinref.evals.embeddings.metrics import (
    _best_threshold,
    _roc_auc,
    compute_metrics,
    hybrid_rrf_variants,
    reciprocal_rank_fusion,
)
from clinref.evals.embeddings.queries import FULL_QUERIES, QUERIES
from clinref.evals.embeddings.runner import main

__all__ = [
    "FULL_QUERIES",
    "QUERIES",
    "_best_threshold",
    "_roc_auc",
    "compute_metrics",
    "hybrid_rrf_variants",
    "main",
    "reciprocal_rank_fusion",
]
