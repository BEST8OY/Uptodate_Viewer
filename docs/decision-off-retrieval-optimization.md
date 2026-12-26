# Decision-OFF Retrieval Optimization Suggestions

This note captures observed bottlenecks and future optimization opportunities for Stage 1 clinical retrieval when `DecisionMode` is OFF (`decision=off`, `prefetch=False`), based on side-by-side live runs against `decision=rerank, prefetch=True`.

---

## Observed Baseline (`decision=off` vs. `decision=rerank`)

- **Recall is already strong without the Decision model** because FTS5 hybrid search (`SearchDao.kt` / `python_prototype/database.py`) always runs inside `searchTopics`, returning interleaved topic `results` (8), `matchedSections` (up to 8 with 18-word snippets), `matchedTables` (up to 4 with query-matched parent topics), and context-aware parent attribution.
- **Latency and token cost suffer from Stage 1 over-exploration**, not missing recall:
  - **With Decision ON** (`Prompt 1`): Stage 1 completed in **2 retrieval rounds** (3 main LLM calls total, `86.22s` turn elapsed).
  - **With Decision OFF** (`Prompt 1`): Stage 1 was still running in **Round 5 (`>120s`)** and had executed:
    1. **Redundant `getTopicOverview` + `getTopicSectionsText` pairs** for the same topic in the same round (`112420`, `453`, and `16659` in Round 2), even though `matchedSections` already gave the exact needed section IDs.
    2. **Duplicate stopword search**: `searchTopics("constipation pregnancy")` in Round 1 followed by `searchTopics("constipation in pregnancy")` in Round 2 (equivalent after unidex stopword stripping).
    3. **Excessive full-outline loading**: 9 `getTopicOverview` calls (`112420` = 66 sections / 21 tables, `130920` = 45 sections / 7 tables, `453` = 43 sections, `2636` = 40 sections, `5364` = 38 sections, plus `1996`, `16251`, `16659`, `16631`) accumulating tens of KB of outline JSON across Stage 1 rounds.
    4. **Lack of early stopping**: Even after Round 3 already held core pregnancy constipation guidance, dietary fiber targets, high-fiber food sections, and 4 relevant fiber/nutrient tables (`82094`, `122822`, `52349`, `60019`), Rounds 4–5 continued opening overlapping supplementary topics (`130920`, `16631`, `5364`).

---

## Prioritized Future Optimizations

### 1. Tighten `RETRIEVAL_SYSTEM_PROMPT` Stopping & Direct-Fetch Discipline *(Highest ROI, Prompt-Only)*
- **Files**:
  - `shared/src/commonMain/kotlin/com/clinref/app/domain/ai/SystemPrompt.kt` (`RETRIEVAL_SYSTEM_PROMPT`)
  - `python_prototype/system_prompt.py` (`RETRIEVAL_SYSTEM_PROMPT`)
- **Changes**:
  - **Avoid redundant overview calls**: State explicitly that when `matchedSections` already identifies the needed section ID(s) for a topic, call `getTopicSectionsText(topicId, sectionIds)` directly and do **not** also call `getTopicOverview(topicId)` unless `graphic_table` IDs from that topic are needed.
  - **Topic inspection budget & deduplication**: Instruct the model to inspect at most `2–3` authoritative topics (preferring clinical reviews + reference tables, and avoiding duplicate `(The Basics)` / `(Beyond the Basics)` leaflets once the question is already covered), stopping promptly once core guidance, target doses/values, and tables are loaded.
  - **No stopword re-queries**: Explicitly forbid re-running `searchTopics` with only stopword/filler variations (`"in"`, `"of"`, `"for"`).
- **Expected impact**: Eliminates Rounds 4–5 and duplicate `getTopicOverview` calls with zero schema changes or false-positive risk.

### 2. Normalized Stage 1 Search Cache Key
- **Files**:
  - `shared/src/commonMain/kotlin/com/clinref/app/domain/ai/ClinicalOrchestrator.kt` (`TurnToolCache.searchCache`)
  - `python_prototype/agent.py` (Stage 1 search tool deduplication / cache)
- **Changes**:
  - Normalize search cache keys by lowercasing, stripping common stopwords (`in`, `of`, `for`, `the`, `and`, `with`), and normalizing whitespace (or token set sorting).
  - Return the cached `SearchTopicsResponse` (or a concise `"Equivalent query already executed"` note) so `"constipation in pregnancy"` reuses `"constipation pregnancy"` instead of re-querying DBs and re-injecting candidate JSON into Stage 1 context.
- **Note**: Keep test compatibility in `ClinicalOrchestratorTest` / `test_clinref.py` where distinct drug/entity queries are tested.

### 3. Zero-LLM Local Outline Scorer When Decision Mode Is OFF
- **Files**:
  - `shared/src/commonMain/kotlin/com/clinref/app/domain/ai/ClinicalOrchestrator.kt`
  - `python_prototype/agent.py`
  - Reuse `DecisionGates.isSummaryAndRecommendationsTitle` and cached `matchedSectionsByTopic` / `matchedTablesByTopic`
- **Changes**:
  - When `decisionClient == null` or `enableRetrievalRerank == false`, deterministically highlight top candidate `recommendedSectionIds` and `recommendedGraphicIds` inside Stage 1's `getTopicOverview` JSON using:
    1. Cached FTS `matchedSections` / `matchedTables` hits for that `topicId`
    2. `Summary and Recommendations` section match
    3. Simple query-token overlap against hierarchical section/table titles
  - Optionally (gated behind an explicit config toggle), pre-load `Summary and Recommendations` + direct FTS `matchedSections` on `getTopicOverview` when Decision is OFF to eliminate Round 3 round-trips—avoiding blind prefetch on ambiguous 1-word queries where keyword overlap alone could bloat Stage 2 context.
- **Constraint**: Apply annotations in the orchestrator layer (or as optional additive metadata), preserving tool contracts in `MedicalDatabaseTools.kt` and `python_prototype/tools.py` (`test_tool_contracts.py`).

### 4. Keep `DEFAULT_SEARCH_RESULTS = 8` Unless Non-FTS Recall Regresses
- **Files**:
  - `shared/src/commonMain/kotlin/com/clinref/app/data/MedicalDatabaseTools.kt` (`DEFAULT_SEARCH_RESULTS`)
  - `shared/src/commonMain/kotlin/com/clinref/app/data/SearchDao.kt` (`interleaveFts`)
  - `python_prototype/tools.py` & `python_prototype/database.py`
- **Rationale**: Observed `decision=off` failures were **not** caused by the 8-topic `results` cap—FTS `matchedSections` (8) + `matchedTables` (4) + `interleaveFts` already surfaced all target topics and tables in Round 1. Expanding `DEFAULT_SEARCH_RESULTS` without reranking increases Stage 1 prompt noise and can induce *more* `getTopicOverview` over-exploration.

---

## Recommended Implementation Order
1. Implement **#1** (`RETRIEVAL_SYSTEM_PROMPT` rules) + **#2** (normalized search cache key) first and measure round count / wall-clock latency on live `decision=off` queries.
2. Only add **#3** (deterministic outline highlighter / optional prefetch) if multi-round latency on large 40–66-section topics remains too high after **#1 + #2**.
