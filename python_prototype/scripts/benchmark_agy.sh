#!/usr/bin/env bash
# Quick-runner for ClinRef CDS evaluation benchmark on real Gemini via agy CLI.
# Usage:
#   ./scripts/benchmark_agy.sh                      # Full 20-case CDS evaluation suite
#   ./scripts/benchmark_agy.sh --verbose            # Full answers and diagnostic telemetry
#   ./scripts/benchmark_agy.sh --case <case-id>     # Run single case (e.g. pediatric-ceftriaxone)
#   ./scripts/benchmark_agy.sh --category <name>    # Run by category (e.g. patient_profile)

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR/.."

uv run python -m clinref.evals.prompt --provider gemini "$@"
