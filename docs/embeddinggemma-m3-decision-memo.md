# Milestone 3 Decision Memo — Full-Corpus EmbeddingGemma 2 Evaluation & Calibration Gate

- **Date:** 2026-12-26
- **Branch:** `feature/ai-integration` (base `b064a47`)
- **Index evaluated:** `clinref_embeddings_full.db` (245 MB, SHA-256 `bbe5cc15425851cfd4a8b819c3b8324130ff86cc9865a5d88460083a8271f873`)
- **Corpus counts:** `22,454` topics (`256-d`), `10,166` tables / `11,449` chunks (`768-d`), `365` calculators / `465` chunks (`768-d`), `456,887` non-stub section chunks (`256-d`, on disk), `2,581` UI-only `graphic_algorithm` / `2,582` chunks (`256-d`), `6` `intent_prototypes` (`768-d`).
- **Golden parity (Kaggle PyTorch GPU vs local ONNX):** `min_cosine = 0.98111` (range `0.98111–0.98940`, gate `>= 0.97`).
- **Query suite:** `231` queries (`90` topic-positive across 9 categories, `14` table, `13` topic-scoped section, `17` UI-only `graphic_algorithm`, `52` far-domain negatives, `55` near-domain out-of-scope negatives).

---

## 1. Executive Summary (4-Way Comparison)

| Retrieval Stage | Topic R@1 | Topic R@5 | Topic R@10 | Topic MRR@10 | Table R@1 | Table MRR@10 |
|---|---:|---:|---:|---:|---:|---:|
| 0. Pre-M1 Lexical baseline | — | — | — | — | 0.500 | 0.500 |
| 1. M1 Lexical (OR-table + linked tables) | 0.356 | 0.733 | 0.778 | 0.483 | 0.571 | 0.607 |
| 2. Tier 1 Naive RRF (`lex50_semall`) | 0.578 | 0.878 | 0.922 | 0.691 | — | — |
| 3. **Tier 1 Calibrated Hybrid** (`search`, `w_sem=1.0`, `w_lex=0.15`) | **0.644** | 0.856 | **0.944** | **0.737** | **0.857** | **0.883** |
| 4. **Tier 1+2 Hybrid** (top-15 section rerank, `0.4s` / 90 q) | **0.656** | **0.900** | **0.944** | **0.745** | — | — |

### Topic MRR@10 by Category (`n = 90`)

| Category | n | M1 Lexical | T1 Calibrated | T1+T2 | Delta vs M1 |
|---|---:|---:|---:|---:|---:|
| `eval_retrieval` | 15 | 0.561 | **0.950** (R@1 0.93) | 0.917 | **+0.389** |
| `lay` | 21 | 0.404 | 0.652 (R@1 0.52) | **0.681** | **+0.277** |
| `abbrev` | 9 | 0.741 | **0.917** (R@1 0.89) | **0.917** | **+0.176** |
| `multilingual` (ES) | 5 | 0.000 | 0.700 (R@1 0.40) | **0.800** | **+0.800** |
| `negation` | 2 | 0.500 | **0.556** (R@1 0.50) | **0.556** | **+0.056** |
| `pregnancy` | 9 | 0.222 | 0.420 (R@1 0.22) | **0.452** | **+0.230** |
| `population` (adult/peds) | 14 | 0.649 | **0.901** (R@1 0.86) | 0.900 | **+0.252** |
| `audience` (drug/patient) | 10 | 0.778 | **0.858** (R@1 0.80) | **0.858** | **+0.080** |
| `multi_entity` (single query) | 5 | 0.000 | 0.100 | 0.080 | +0.100 |

> **Exit gate result: PASS.** Hybrid beats M1 on every single category with zero parity regressions (`eval_retrieval`: `0.561 → 0.950`).

---

## 2. Locked Decisions for Milestones 4–6

| Parameter | Locked Value | Evidence |
|---|---|---|
| **Document prefix** | `v1_plain` (`title: {title} \| text: {content}`) | Already built and verified across all 471k chunks (`min_cosine = 0.98111`) |
| **Query prefix** | **`search`** (`task: search result \| query: `) for **all** lanes | Beats `question_answering` on topics (`0.667` vs `0.650`), tables (`0.840` vs `0.838`), calibrated fusion (`0.737` vs `0.735`), and 4/6 `intent_prototypes` (`pregnancy_lactation` `1.000`, `drug_monograph` `0.943`, `management` `0.869`). Allows **1 cached `768-d` query embedding per turn** (sliced in-memory to `256-d`)! |
| **Vector dimensions** | **Mixed-dim MRL**: `256-d` topics/sections/`graphic_algorithm` + **`768-d` tables/calculators** | On `kind = 2` tables (`n = 14`, pool `10,166`), `768-d` beats `256-d` by `+0.072` R@1 (`0.786` vs `0.714`) and `+0.030` MRR (`0.840` vs `0.810`). Calcs (`n = 7`): `256-d` `0.929` vs `768-d` `0.857` (both `1.000` R@3; keep `768-d` in index since total calc size is only `0.36 MB`). |
| **Fusion formula** | **Calibrated linear+rank** (`w_sem = 1.0`, `w_lex = 0.15`, `s_lex = 11/(10+rank)`) | Beats naive RRF (`0.737` vs `0.691` MRR, `+0.066` R@1). |
| **Exact-match pinning** | **`pin_exact = true`, `pin_n = 2`** on `exact` / `title_exact` / `prefix_exact` | Zero MRR regression (`0.737` identical with `pin=true` and `pin=false`); prevents cosine neighbors from displacing exact drug/ID matches. |
| **Tier-2 parent shortlist** | **`top-30`** candidate topics | Recall: `top-15` = `92.3%` (`12/13`, misses `preg-iron-supplement` on `453` at `#26`), **`top-30` = `100.0%` (`13/13`)**, `top-50` = `100.0%`. Buried `16659` (`#6`), `112420` (`#3/#4`), `453` (`#1/#2/#3/#26`) all enter `top-30`. |
| **Auto-prefetch `K`** | **`K_sec = 4` sections**, **`K_tbl = 2` tables** (up to `4` when `table_criteria` triggers) | E2E `top-30` section hit@K plateaus at **`K = 4` (`84.6%`)**; `K = 6` and `K = 8` add `0%`. Linked `(table N)` tables (e.g., `52349` at M1 `#1`) MUST precede raw semantic table candidates in the prefetch slot. |
| **In-topic section pinpointing** | Tier-2 `kind = 1` semantic (`256-d`) | Lexical `MRR = 0.693` (R@1 `0.538`) → **Semantic `MRR = 0.942` (R@1 `0.923`, R@5 `1.000`)**. |
| **UI-only `kind = 4` (`graphic_algorithm`)** | Enabled strictly in UI search (`SearchViewModel`) | Lexical `MRR = 0.755` (R@1 `0.588`) → **Semantic `MRR = 0.894` (R@1 `0.824`, R@5 `1.000`)**, **0 AI-lane leaks**. |
| **Family dedup** | Off for top-10 candidate scoring; optional UI collapse | Deduping lowered R@10 (`0.944 → 0.911`) when distinct patient/clinician leaflets both matter. |
| **Abstention cosine flag** | **Advisory only at `max_topic_sim < 0.76`** (never a solo hard gate) | Lexical returned spurious hits on **100%** of 107 negatives. Semantic `max_topic_sim` achieves **`AUC = 1.000` (far) / `0.999` (near) / `0.999` (combined)**, `bal_acc = 0.990` at `0.764` (`pos_min = 0.753`, `pos_p10 = 0.803`, `neg_far_max = 0.739`, `neg_near_p90 = 0.738`, `neg_near_max = 0.777`). |
| **`DecisionMode` default** | Keep **`DecisionMode.OFF`** default (`DecisionClient` stays opt-in `RERANK`) | Defer deprecation until post-M6 online A/B. |

---

## 3. `intent_prototypes` Thresholds (Reusing Cached `search` 768-d Vector)

> **Post-M6 Calibration Addendum (2026-12-26):** The original advisory thresholds (`0.73–0.78`)
> were read from `classification`-prefixed query vectors (`task: classification | query: ...`).
> Because production reuses the single cached **`search`-prefixed** query vector against DB
> PyTorch `float32` `intent_prototypes`, scores sit ~`0.08–0.11` lower (giving `TPR = 0.00` on 5/6
> intents at `0.73–0.78`). Production configs (`HybridFusionConfig` in Kotlin & Python) now use
> the `search`-calibrated LiteRT thresholds below (DB kept untouched so verified SHA-256 and
> `LiteRtGoldenParityTest` remain intact).

| Intent | n+ | AUC (`clf`) | AUC (`search`, ONNX) | AUC (`search`, LiteRT × DB) | Old `clf` Thr | **Locked `search` Thr (LiteRT × DB)** |
|---|---:|---:|---:|---:|---:|---:|
| `pregnancy_lactation` | 15 | 0.995 | **1.000** | **1.000** (`bal_acc 1.000`) | `0.75` | **`0.67`** |
| `pediatric` | 15 | **0.988** | 0.971 | 0.968 (`bal_acc 0.931`) | `0.78` | **`0.68`** |
| `diagnostic_workup` | 11 | **0.955** | 0.842 | 0.803 (`bal_acc 0.781`) | `0.74` | **`0.64`** |
| `drug_monograph` | 51 | 0.905 | 0.877 | **0.891** (`bal_acc 0.838`) | `0.75` | **`0.65`** |
| `management` | 57 | 0.782 | 0.687 | 0.656 (`bal_acc 0.659`) | `0.73` | **`0.64`** |
| `table_criteria` | 18 | **0.852** | 0.707 | 0.659 (`bal_acc 0.645`) | `0.75` | **`0.66`** |

*(Non-negative clinical pool: `n = 124`. `max_topic_sim < 0.76` was already calibrated on `search`
vectors and stays unchanged: LiteRT `AUC = 1.000`, `best_thr = 0.782`, `@0.76`: `TPR = 0.992`,
`FPR = 0.028`. ONNX vs LiteRT query cosine: `mean = 0.97876`, `min = 0.96146`. Re-embedding just
the 6 prototype rows with `.litertlm` in a future schema update lifts `pediatric` AUC to `0.994`,
`management` to `0.768`, and `table_criteria` to `0.711`.)*

---

## 4. Key Qualitative Findings & Known Ceilings

1. **Complementary M1 + Semantic wins on tables:** `preg-constipation-fiber` surfaced `52349` at **M1 `#1`** (via linked `(table 1)` resolution; pre-M1 missed it entirely, semantic `768-d` ranked it `#9`). Conversely, `table-preeclampsia-delivery` (`53763`), `table-glucocorticoid-adverse` (`65998`), `preg-constipation-meds` (`59746`), and `table-peds-vitamins-dri` (`106207`) were missed or ranked `#4` by M1 and jumped to **`#1`** with `768-d` semantic!
2. **Multi-entity queries confirm parallel per-entity routing:** Single-vector queries scored `0.000` lexical / `0.100` hybrid on `multi_entity` (requiring both drugs in one query's top-10). `ClinicalOrchestrator` must continue issuing per-entity `searchTopics(entity)` calls for drug-drug interaction queries (`Paxlovid` + `simvastatin`).
3. **Negation & future ceilings:** On `neg-af-no-inr` (*"blood thinner for AF without INR monitoring"*), semantic improved target `1031` from lexical `#32` → `#2` while demoting warfarin `10050` to `#120`; hard logical negation enforcement (e.g., excluding contraindicated drug classes) remains a Stage 2 evidence-reading responsibility beyond bi-encoders. Domain-specialized biomedical models (e.g., gated Biomed EmbeddingGemma) remain a future upgrade path.
4. **Effective tier detection quirk:** Merged-shard `clinref_embeddings_full.db` retained `embedding_meta.tier = 'core'` from shard 0 despite containing all `471,383` chunks. `EmbeddingDao.kt` derives `effectiveTier` directly from actual row counts (`full` / `sections` / `core`).
