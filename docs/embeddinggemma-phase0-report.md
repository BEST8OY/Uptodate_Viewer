# EmbeddingGemma 2 — Phase 0 Offline Retrieval Evaluation

**Date:** 2026-12-22
**Scope:** Local open-weight benchmark only; no online LLM, embedding API, or gated model access.
**Verdict:** **Go to Phase 1 (KMP integration spike)** — EmbeddingGemma 2 text 270M closes the main lexical retrieval gaps (lay phrasing, abbreviations/brand names, Spanish, tables, section pinpointing), and query embedding latency is practical (40–200 ms). Do **not** replace FTS/unidex or wire naive equal-weight RRF; use semantic ranking as the primary candidate/rerank signal over a candidate set, with deterministic lexical/structural guarantees and calibrated abstention.

---

## 1. Model & local runtimes

| Item | Value |
|---|---|
| Model | EmbeddingGemma 2 text 270M, Apache 2.0 |
| Native dim / MRL | 768 / 512 / 256 / 128 (truncate + L2 renormalize) |
| Query prefix | `task: search result \| query: {q}` |
| Document template | `title: {title} \| text: {content}` |
| LiteRT-LM bundle | `models/embeddinggemma-2-text-270m.litertlm` (157 MB) |
| ONNX export | `models/onnx/model_q4.onnx` + `_data` (~166 MB); `model_quantized.onnx` (~300 MB); `tokenizer.json` (31 MB) |
| Biomedical variant | Gated on Hugging Face (auth/terms required); **not evaluated** |

Two local runtimes were implemented in `python_prototype/embeddings.py`:

- **LiteRT-LM 0.21.0** (`LiteRtEmbedder`): CPU and GPU backends, same runtime family as the planned Kotlin Multiplatform (KMP) app path. Passes `InputOverflowStrategy.TRUNCATE` so long inputs longer than the 512-token signature do not raise length errors.
- **ONNX Runtime 1.32 + Hugging Face tokenizers** (`OnnxEmbedder`): CPU q4/int8, manual BOS handling and padding.

Earlier parity checks on the same texts: ONNX q4 768-d vs LiteRT CPU cosine ≈ **0.976**; ONNX q4 vs ONNX int8 ≈ **0.969**. Either runtime is viable; query embeddings should be produced with the same runtime/precision family as the index build.

---

## 2. Benchmark design

### 2.1 Why a candidate pool

The local `clinref_fts5.db` contains **500,933** FTS rows: **460,598** kind-1 sections across 22,089 entity IDs, **10,166** kind-2 tables, **365** kind-3 calculator/narrative docs, and **29,804** other rows, plus **21,714** unidex topics. Embedding all ~493k doc + topic vectors on this laptop at measured build throughput would take **~38 hours**, so full-corpus index build is deferred to a workstation.

Phase 0 uses a **shared candidate-pool benchmark** (seed 42):

| Pool | Size | Composition |
|---|---:|---|
| Topics | 789 | 35 target topics, 2 diagnostic topics, 641 lexical candidates from production searches (top-N), 120 seeded random distractors (plus table-parent topics) |
| Docs | 740 | 495 kind-1 sections, 228 kind-2 tables, 17 kind-3 calc/narrative docs |
| — kind-1 detail | 495 | 173 non-empty sections across the 5 topic-scoping test topics, 238 lexical section candidates, 8 target sections, 100 random long sections |
| — kind-2 detail | 228 | Target tables + 188 lexical table candidates + 40 random tables |
| — kind-3 detail | 17 | Target-topic docs + 15 random calculators |

The same candidate IDs were used to evaluate every method. Lexical runs were the **full production rankings** (top 50 from `search_topics_detailed`, kind-2 FTS5, `search_topic_sections_fts`), while semantic runs rank the pool above. **Because the semantic pool is smaller than the full 21.7k-topic corpus and includes all ground-truth targets, semantic scores are an optimistic upper bound**, not a full-corpus guarantee.

### 2.2 Query suite (69 queries)

| Category | n | Examples |
|---|---:|---|
| `eval_retrieval` parity | 10 | AF rate control, CURB-65, Paxlovid, apixaban, COPD, gout, enoxaparin |
| `lay` consumer phrasing | 21 | "blood thinner for irregular heartbeat", "water pill furosemide", "low platelet count treatment" |
| `abbrev` acronyms | 9 | AF anticoagulant, DOAC reversal, CAP inpatient, DVT, NIPPV |
| `multilingual` Spanish | 5 | "fibrilación auricular anticoagulación", "vacuna contra el herpes zóster" |
| `negation` diagnostics | 2 | "blood thinner for AF without INR monitoring", "treat gout flare without NSAIDs" |
| `table` graphics | 8 | AF rate-control table, inpatient CAP antibiotics, hyperkalemia, DKA, preeclampsia |
| `section` pinpointing | 6 | DOAC dosing/choice in AF, eclampsia magnesium, NIPPV in COPD, enoxaparin renal dosing, first-line cystitis |
| `negative` abstention | 8 | flat car tire, sourdough recipe, stock market, python tutorial, weather, puppy training, flights, leaking faucet |

Metrics: Recall@1/3/5/10 and MRR@10 with any-of target groups; topic-scoped section pinpointing evaluates only sections of the target topic. Hybrid fusion: RRF(k=60); reported `balanced` = lexical top-12 + semantic top-24 (`lex8 + sem24` for sections), plus `lex12_semall`, `lex12_sem12`, `lex50_semall`, and `weighted_lex05` variants. Abstention: ROC AUC of max topic cosine similarity, balanced-accuracy optimal threshold, lexical spurious-hit rate.

### 2.3 Index used

Built with `build_embeddings.py` using **LiteRT-LM GPU**: 740 docs in 218.4 s (3.39 docs/s) + 789 topics in 170.1 s (4.64 topics/s), **~6.5 min total**, 768-d int8-per-vector-symmetric storage. Benchmark index size: **1.54 MB** (`1,617,920` bytes) for 1,529 vectors.

---

## 3. Results

### 3.1 Topic retrieval (47 positive queries)

| Method | R@1 | R@3 | R@5 | R@10 | MRR@10 |
|---|---:|---:|---:|---:|---:|
| **Lexical baseline (full DB)** | 0.36 | 0.60 | 0.68 | 0.77 | 0.47 |
| Semantic 768-d | 0.57 | 0.83 | 0.98 | 1.00 | 0.73 |
| Semantic 512-d | 0.60 | 0.83 | 0.98 | 1.00 | 0.74 |
| **Semantic 256-d** | **0.60** | **0.89** | **0.98** | **1.00** | **0.76** |
| Semantic 128-d | 0.49 | 0.87 | 0.91 | 0.98 | 0.68 |
| Hybrid balanced RRF, 768-d | 0.55 | 0.81 | 0.89 | 1.00 | 0.70 |
| Hybrid balanced RRF, 256-d | 0.57 | 0.81 | 0.91 | 1.00 | 0.70 |

**By category (dim = 768; 256-d in parentheses where different):**

| Category | n | Lexical MRR | Semantic MRR | Hybrid balanced MRR |
|---|---:|---:|---:|---:|
| `eval_retrieval` | 10 | 0.60 | 0.93 (256-d: **1.00**) | 0.83 |
| `lay` | 21 | 0.40 | 0.63 (256-d: 0.60) | 0.67 (256-d: 0.65) |
| `abbrev` | 9 | 0.74 | 0.74 (256-d: **0.85**) | 0.70 (256-d: 0.79) |
| `multilingual` | 5 | 0.00 | 0.64 (256-d: 0.65) | 0.56 |
| `negation` | 2 | 0.50 | 1.00 | 0.75 |

**Lexical failures fixed by semantic retrieval (rank at 768-d / 256-d):**

| Query | Lexical rank | Semantic rank |
|---|---:|---:|
| `eval-curb65` ("CURB-65 severity score…") | 30 | 1 / 1 |
| `eval-paxlovid` ("nirmatrelvir ritonavir **Paxlovid**…") | miss (top-50) | 1 / 1 |
| `lay-doac-bleeding` ("reversal of bleeding from blood thinners") | 41 | 1 / 1 |
| `ml-es-af-anticoag` | miss | 2 / 2 |
| `ml-es-migraine` | 23 | 2 / 2 |
| `ml-es-shingles-vaccine` | miss | 5 / 4 |
| `ml-es-hyperkalemia` | miss | 1 / 1 |
| `ml-es-heart-failure-diuretic` | miss | 1 / 1 |
| `lay-bladder-infection` | miss | 2 / 2 |
| `lay-steroid-side-effects` | miss | 4 / 3 |

Remaining semantic top-1 misses are closely related topic confusions: adult vs pediatric (migraine, cystitis, enoxaparin), drug-info vs patient-info monographs (furosemide, varenicline, shingles vaccine), and adjacent management topics (AF rate control ranking "Rate control in patients without heart failure" #1; thyroid storm ranking "Beta blockers in hyperthyroidism" #2). Semantic gets the right topic into the top 5 almost always (R@5 0.98).

### 3.2 Table graphics retrieval (8 queries, pool of 228 tables)

| Method | R@1 | R@3 | R@5 | R@10 | MRR@10 |
|---|---:|---:|---:|---:|---:|
| Lexical kind-2 FTS5 | 0.75 | 0.88 | 1.00 | 1.00 | 0.82 |
| Semantic 768-d | **1.00** | **1.00** | **1.00** | **1.00** | **1.00** |
| Semantic 512-d | **1.00** | **1.00** | **1.00** | **1.00** | **1.00** |
| Semantic 256-d | 0.88 | 1.00 | 1.00 | 1.00 | 0.94 |
| Semantic 128-d | 0.75 | 1.00 | 1.00 | 1.00 | 0.88 |

Production `searchTopics` failed to surface the target table for `table-glucocorticoid-adverse` and `table-preeclampsia-delivery` (lexical FTS ranked them 4th and 3rd respectively); semantic ranked both **#1**. Table retrieval is a strong Phase 1 win.

### 3.3 Topic-scoped section pinpointing (6 queries, 5 long topics)

| Method | R@1 | R@3 | R@5 | R@10 | MRR@10 |
|---|---:|---:|---:|---:|---:|
| Lexical `search_topic_sections_fts` | 0.33 | 0.50 | 0.83 | 1.00 | 0.50 |
| Semantic 768-d / 512-d / 256-d | **0.83** | **1.00** | **1.00** | **1.00** | **0.92** |
| Semantic 128-d | **0.83** | **1.00** | **1.00** | **1.00** | **0.92** |
| Hybrid balanced RRF, 768-d | 0.67 | 0.83 | 0.83 | 1.00 | 0.77 |

One semantic miss: `sec-1031-doac-dosing` ranked "APPROACH TO ANTICOAGULATION > Initiation > DOAC" (0.884) slightly above the target "APPROACH TO ANTICOAGULATION > Dosing > DOACs" (0.851), placing the target #2. Hybrid RRF hurt pinpointing (0.77 vs 0.92 at 768-d) because the weak lexical ranking injects unrelated sections into the fused top list.

### 3.4 Abstention / non-medical negatives (47 positive vs 8 negative queries)

| Metric | Lexical | Semantic 768-d | Semantic 256-d |
|---|---:|---:|---:|
| Negative spurious-hit rate | **1.00** (8/8 return matches) | — | — |
| Positive max-similarity median / min | — | 0.810 / 0.727 | 0.833 / 0.765 |
| Negative max-similarity median / max | — | 0.605 / 0.645 | 0.636 / 0.677 |
| ROC AUC (max sim) | — | **1.000** | **1.000** |
| Balanced-accuracy threshold | — | 0.727 | 0.765 |

Lexical search returns spurious anchor-fallback or FTS-hybrid matches for every non-medical negative (e.g., "flat car tire repair" → "Overview of intestinal gas and bloating"). Cosine similarity cleanly separates all 8 far-domain negatives from the 47 positive topic queries, including the hardest negative ("how to train a puppy to sit" → 0.645, nearest topic "Toilet training"). **This is not a validated production threshold**: n=8, hand-authored, far-domain negatives, and the semantic pool is only 789 topics. Near-domain out-of-scope queries, larger negative sets, and full-corpus top-1 similarity are needed before using a cutoff as a gate.

### 3.5 Negation / constraint diagnostics

| Query | Tracked topics | Lexical rank | Semantic 768-d rank | Hybrid rank |
|---|---|---:|---:|---:|
| "blood thinner for AF without INR monitoring" | 1031 AF oral anticoagulants | 33 | **1** | 4 |
| | 10050 Warfarin drug info | miss | 33 | 59 |
| | 1022 AF rate control | 25 | 13 | 8 |
| "treat gout flare without NSAIDs" | 1666 Gout: Treatment of flares | 1 | **1** | 1 |

Semantic retrieval strongly improves **topic discovery** for constraint-laden queries, but it does **not** enforce the negation itself: warfarin remains in the candidate pool and the answer must come from Stage 1/2 reasoning over retrieved evidence. Embeddings are not a substitute for negation/constraint logic.

### 3.6 Latency, build throughput, and storage

| Measurement | Result |
|---|---|
| Query embedding (isolated) — ONNX CPU q4 768-d | **~40 ms/query** |
| Query embedding (isolated) — LiteRT GPU 768-d | ~119 ms/query (2.6 s init) |
| Query embedding (isolated) — LiteRT CPU 768-d | ~200 ms/query (0.2 s init) |
| Full eval query embedding (69 queries, LiteRT GPU) | 9.8 s total (~142 ms/query incl. query formatting/startup overhead) |
| Build throughput (laptop GPU, LiteRT) | 740 docs: 218 s (~295 ms/doc); 789 topics: 170 s (~215 ms/topic) |
| Full-corpus build estimate on this laptop | ~493k vectors ≈ **38+ hours** → run on workstation/batched GPU |
| Benchmark index | 1.54 MB for 1,529 × 768-d int8 vectors |
| Projected full index (~493k vectors, int8 + metadata) | 768-d ≈ **368 MB**; 512-d ≈ **248 MB**; **256-d ≈ 128 MB**; 128-d ≈ **68 MB** |
| Topic+table subset projection (21.7k topics + 10.2k tables, 256-d) | ≈ **8–9 MB** |

---

## 4. Analysis & design implications

1. **Semantic retrieval meaningfully beats production lexical retrieval** on all four retrieval tasks, with the largest gains on Spanish (0.00 → 0.64–0.65 MRR), lay phrasing (0.40 → 0.60–0.63 MRR), table discovery (0.82 → 0.94–1.00 MRR), and section pinpointing (0.50 → 0.92 MRR).
2. **Do not use naive equal-weight RRF.** Balanced RRF (k=60) underperformed pure semantic on topic retrieval (MRR 0.70 vs 0.73–0.76) and section pinpointing (0.77 vs 0.92). Any lexical rank-1 miss receives the same RRF mass as a semantic rank-1 hit, and lexical top-50 + full semantic pool dilutes further (MRR 0.65). Better Phase 1 fusion:
   - Use semantic ranking as the primary ordering over candidate candidates while keeping lexical exact-name hits and structural short-circuits (calculators, known titles, `topicId`/`sectionId` identity) as explicit boosts/guarantees.
   - Or fuse lexical/semantic **candidate sets** (union), then apply a calibrated rerank (weighted score fusion or cross-encoder) instead of rank-only RRF.
   - Preserve deterministic fallback to lexical ordering whenever embeddings are unavailable.
3. **256-d MRL is the recommended default.** At n=47, 256-d matches or slightly edges 768-d (MRR 0.76 vs 0.73; R@3 0.89 vs 0.83) at ~35% of 768-d vector storage. 512-d is nearly identical (MRR 0.74). Tables are perfect at 768/512 and slightly weaker at 256 (MRR 0.94, one top-1 miss on 8 queries); if table top-1 precision is critical, 512-d is a safe middle ground (~248 MB full corpus). 128-d degrades noticeably on topics (MRR 0.68, R@10 0.98).
4. **Semantic failure modes are mostly granularity, not topic failure:** adult vs pediatric duplicates, "Drug information" vs "Patient drug information", and patient-education pages. Expected topic granularity boosting, `topic_subtype`/audience metadata, and ranking `drug` vs `patient` subtypes per query intent are good Phase 1 rerank features.
5. **Abstention needs more calibration** before becoming a product gate. The 8/8 vs 1.00 AUC on far-domain negatives demonstrates signal value, but threshold 0.727–0.765 is not transferable without a larger, near-domain negative set and full-corpus similarity tests. Keep the existing Stage 0 small-talk gate and Stage 1 canonical-abstention gating as the safety floor; an embedding-similarity gate can be an additional advisory signal.
6. **Negation and patient-specific constraints remain downstream responsibilities** of Stage 1/2 evidence reading and closed-book synthesis. Retrieval improvements only supply better candidate coverage.
7. **Clinical safety invariants are unchanged** by adding optional embeddings: FTS/unidex remain deterministic primary; Stage 2 remains closed-book over `<retrieved_evidence>`; anti-arithmetic verbatim dosing and canonical abstention prompts stay intact; embeddings never generate clinical text.

---

## 5. Phase 1 recommendation (KMP integration spike)

**Goal:** add an optional, on-device semantic retrieval layer alongside FTS5/unidex, with no behavior change when the embedding model/index is absent.

1. **Runtime decision spike (Android + Desktop JVM 17):**
   - Evaluate **LiteRT-LM/MediaPipe EmbeddingGemma** vs **ONNX Runtime Mobile** for on-device query embedding at 256-d. Target: query embedding under ~150 ms on mid-range Android, model init/memory acceptable (model ~157–166 MB).
   - Decide packaging: bundle `.litertlm`/ONNX in APK/Desktop distribution vs first-run/downloadable model (user opt-in, disk-aware). Keep `models/` and generated indexes out of git.
   - Maintain the same prompt templates (`task: search result | query: ...`, `title: ... | text: ...`) and 512-token truncation behavior.
2. **Index & data flow:**
   - Build `clinref_embeddings.db` offline on a workstation at **256-d** (or 512-d if table top-1 is prioritized) using `build_embeddings.py`; store int8 per-vector symmetric vectors, `embedding_meta` with model/runtime/dim/source FTS size+mtime for staleness checks.
   - Ship or download **topic + graphic-table vectors** (~8–9 MB at 256-d) for semantic topic/table retrieval; offer an optional full section index (~128 MB at 256-d, ~68 MB at 128-d) or lazily cache section vectors per topic. Topic-scoped section rerank only needs vectors for the current topic's sections.
   - Mirror `DatabaseManager` optional-DB discovery; read-only, graceful fallback to lexical when missing/stale.
3. **Integration points:**
   - `MedicalDatabaseTools.searchTopics`: candidate generation plus semantic rerank over topics/tables; keep response shape, canonical `topicId`, and `"FULL"` normalization.
   - `SearchDao` / `DatabaseManager`: optional vector table or binary index loader; brute-force cosine over 21.7k topics × 256-d is small, and full corpus search should stay candidate-gated (lexical union + semantic top-K) until a full-corpus SIMD/NDK benchmark proves otherwise.
   - `DecisionGates` / `ClinicalOrchestrator` Stage 1: rerank outline sections/tables when opening a topic; optionally add embedding-similarity as an auxiliary abstention signal after calibration. Never bypass Stage 1 evidence retrieval or Stage 2 closed-book synthesis.
   - Prefer calibrated score fusion / rerank over naive RRF; add exact-match and calculator short-circuits as deterministic boosts.
4. **Validation gates before rollout:**
   - Full-corpus 256-d build on workstation and re-run this 69-query suite + expanding eval set (ensure no regression on `eval_retrieval.py` parity and clinical safety tests).
   - Add ~200–500 near-domain and far-domain out-of-scope queries to calibrate abstention thresholds per dim/runtime.
   - On-device latency/memory/thermal benchmark on low-, mid-, and high-end Android; confirm offline fallback and battery impact.
   - Re-run negation/constraint eval with realistic clinical queries; keep safety validation downstream.

---

## 6. Limitations & open items

- **Candidate-pool bias:** semantic metrics are over a 789-topic / 740-doc pool containing targets, lexical candidates, and random distractors, not the full 493k-vector corpus. Expect lower absolute scores on full-corpus retrieval.
- **Small hand-authored suite:** 47 positive topic queries, 8 tables, 6 section queries across 5 topics, 8 negatives, 2 negation diagnostics. Directionally strong but not statistically powered; no inter-annotator label audit.
- **Biomed EmbeddingGemma variant** is gated on Hugging Face; untested. Text variant is Apache 2.0 and locally runnable.
- **Full-corpus build not run locally** (~38+ hours at measured laptop throughput). ONNX q4 CPU long-doc throughput was ~0.9–1.4 s/doc; LiteRT GPU was faster here (~295 ms/doc), but a workstation/CUDA batch pipeline is recommended.
- **Android/JVM runtime performance is unmeasured**; only Linux Python runtimes were benchmarked. KMP packaging/model-size tradeoffs remain open.
- **Pre-existing test issue:** full `pytest` run gives 393 passed, 1 failed — `test_adversarial_stress.py::TestDatabaseImmutability.test_databases_unmodified_checksum_verification` reports `unidex.en.sqlite` MD5 mismatch. That DB file's mtime is 2026-12-17 (untouched by this work) and this failure is unrelated to embeddings. New `test_embeddings.py` passes 18/18.

---

## 7. Artifacts & reproduction

**Added/changed files:**

- `python_prototype/embeddings.py` — prompt formatting, FTS doc/topic summary text builders, MRL truncation/renormalization, int8 quantization, LiteRT-LM/ONNX embedders, query vector cache, SQLite index schema/meta helpers.
- `python_prototype/build_embeddings.py` — offline `clinref_embeddings.db` builder (doc kinds 1/2/3 + topic summaries, `--sample-*` / `--*-ids-file` / `--resume` / `--overwrite`, provenance metadata).
- `python_prototype/eval_embeddings.py` — 69-query suite, candidate-pool preparation, lexical vs semantic vs hybrid RRF evaluation, abstention/negation diagnostics, JSON output.
- `python_prototype/test_embeddings.py` — 18 unit tests (prompt formatting, MRL/int8, schema, builder resume, metrics/RRF/AUC).
- `python_prototype/pyproject.toml` + `uv.lock` — optional `embeddings` extra (`litert-lm`, `numpy`, `onnxruntime`, `tokenizers`).
- `.gitignore` — ignores `models/`, `python_prototype/.embedding_cache/`, `python_prototype/embedding_phase0/`.

**Reproduction:**

```bash
# 1. Install optional embedding dependencies (models must exist locally under models/)
cd python_prototype
uv sync --extra embeddings

# 2. Prepare candidate pool + lexical baseline (writes topic_ids.json / doc_ids.json / pool_manifest.json)
uv run python eval_embeddings.py prepare --out-dir /tmp/opencode/embedding_phase0

# 3. Build benchmark index (LiteRT GPU path; ~6.5 min)
uv run python build_embeddings.py \
  --output /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \
  --overwrite --scope all --dim 768 --runtime litert --backend gpu --batch-size 16 \
  --topic-ids-file /tmp/opencode/embedding_phase0/topic_ids.json \
  --doc-ids-file /tmp/opencode/embedding_phase0/doc_ids.json

# 4. Evaluate all MRL dims (768/512/256/128)
uv run python eval_embeddings.py run \
  --index /tmp/opencode/embedding_phase0/clinref_embeddings_bench.db \
  --out-json /tmp/opencode/embedding_phase0/results.json \
  --runtime litert --backend gpu

# 5. Unit tests
uv run pytest test_embeddings.py -q
```

Benchmark artifacts from this run are preserved (gitignored) in `python_prototype/embedding_phase0/`: `pool_manifest.json`, `topic_ids.json`, `doc_ids.json`, `clinref_embeddings_bench.db`, `results.json`, `eval_stdout.txt`.
