#!/usr/bin/env bash
# Build a clean clinref_m2.zip for Kaggle GPU T4 x2 / TPU v5e-8 index rebuilds.
# Excludes .venv, .env, artifacts/, tests/, and caches.

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROTO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_ZIP="${1:-$PROTO_ROOT/clinref_m2.zip}"

rm -f "$OUT_ZIP"
cd "$PROTO_ROOT/.."
zip -r -q "$OUT_ZIP" \
  python_prototype/pyproject.toml \
  python_prototype/src \
  python_prototype/notebooks \
  python_prototype/scripts \
  -x '*/__pycache__/*' '*.pyc' '*/.pytest_cache/*' '*/.ruff_cache/*'

echo "Wrote $OUT_ZIP ($(du -h "$OUT_ZIP" | cut -f1))"
