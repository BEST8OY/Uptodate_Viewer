# Pathway Quirks (`utdpathways.db`)

Reference of all 19 calculators, engine-handled formatting/evaluation quirks, and raw UpToDate database anomalies preserved verbatim across `utdpathways.db`. Verified end-to-end by `PathwayLiveDatabaseAuditTest` (`all 19 calculators complete cleanly with formatted outputs and zero raw variable leaks`).

## Inventory (19 Calculators)

| # | Pathway ID | Calculator | Nodes | Notable Behavior / Quirk |
|---|------------|------------|------:|--------------------------|
| 1 | `120884` | MME calculator | 124 | `format = "OneDecimalPlace"`; 61+ calculator `text` nodes store template in `description`; `autoRoute` guarded against `IN_PROGRESS` |
| 2 | `120056` | CHA2DS2-VASc male | 37 | 19 unreachable embedded HAS-BLED nodes |
| 3 | `120056` | CHA2DS2-VASc scores female | 37 | 19 unreachable embedded HAS-BLED nodes |
| 4 | `120057` | PSI clinical prediction rule | 32 | `defaultUnit = "%"` + `OneDecimalPlace`; Class I has no `%` in template, Classes II–V already include `%`; `autoRouteFormula` compares raw decimals (`== 0.001`, `== 0.006`, `== 0.009`) |
| 5 | `120057` | CURB-65 | 11 | Scores 0–3 assign decimal strings (`"0.007"`–`"0.145"`) with `defaultUnit = "%"`; scores 4–5 assign pre-formatted `"40.0%"` with no unit; optional `Multi` defaults to `0` (`0.7%`) |
| 6 | `120064` | Headache start calculator - Final version | 26 | `Multi` `isNoneOfAbove` option uses `selectedValue = "1"` |
| 7 | `120060` | PE initial management (hemodynamically stable) | 44 | Nested `$(wells_score)` / `$(geneva_score)` inside `function` string literals |
| 8 | `120061` | PE initial management (hemodynamically unstable) | 38 | Nested `$(...)` in `function` string literals; `display_text` has current `"Geneva score"` in `value` and stale `"Wells score"` in `description` |
| 9 | `120066` | PE diagnostic evaluation (hemodynamically stable) | 52 | Nested `$(...)` in `function` string literals |
| 10 | `120062` | Wells calculator | 11 | Uses `tfFormat(..., 1)` |
| 11 | `120062` | Modified Geneva calculator | 12 | Standard sum + range `decision` |
| 12 | `122238` | Prediabetes any criteria | 11 | Table (`0.1` = Not done); reachable dead-end `info` node `"No tests"` when all rows are `0.1` (`sum == 0.3`) |
| 13 | `122238` | Diabetes data input no sx question | 13 | Table (`>= 2` yes, `== 1` partially, else no) |
| 14 | `126698` | Lab value entry | 111 | `OneDecimalPlace` on `r_value`/`r_value_SI`; nested `$(...)` in 8 `function` strings; 2 reachable bilirubin `Warning` dead ends; raw `albumin_SI / 3.3` formula typo |
| 15 | `120417` | Determine when to screen - simplified | 62 | Nested `$(...)` in 11 `function` strings; `age_relative_crc` and `age_relative_ap` marked `required: false` but required by arithmetic; orphaned `CRC_age_display2` |
| 16 | `120063` | Corrected serum sodium | 5 | Raw endpoint HTML prints `mg/dL` instead of `mEq/L` |
| 17 | `120065` | Probability of successful vaginal delivery (VBAC) | 23 | `round(exp(t)/(1+exp(t))*100, 0)/100` with `defaultUnit = "%"`; `autoRouteFormula` checks `>= 0` |
| 18 | `120055` | CAT and mMRC dyspnea scale | 28 | Dual-field `text` nodes (`value` preferred over stale `description`) |
| 19 | `138287` | PHQ-9 | 9 | Rating scale (`0–3` × 9 items); orphaned `phq_9_user_entry` input node |

---

## Engine-Handled Quirks

1. **Percentage & decimal formatting without mutating numeric values** (`PathwayModels.kt`, `PathwaySession.kt`, `PathwayExpressionEngine.kt`)
   - `PathwayValue.NumberValue` stores an optional `formatted: String? = null` display override while `asNumberOrNull()` always returns the raw numeric value.
   - `FunctionNode.defaultUnit == "%"` multiplies the numeric value by `100` and appends `%` (with 1 fixed decimal when `format == "OneDecimalPlace"`, otherwise compact `formatPathwayNumber`).
     - CURB-65 (`120057`): `0.007`/`0.021`/`0.092`/`0.145` → `0.7%`/`2.1%`/`9.2%`/`14.5%`; scores 4–5 stay `"40.0%"`.
     - PSI (`120057`): Class I → `0.1%` (raw `0.001`); Classes II–V → `0.6%`/`0.9%`/`9.3%`/`27.0%` (raw `0.006`–`0.27` preserved for `autoRouteFormula`).
     - VBAC (`120065`): e.g. `0.74` → `74%` (raw `0.74 >= 0` preserved for `autoRouteFormula`).
   - `FunctionNode.format == "OneDecimalPlace"` without `%` rounds display text to at most 1 decimal place (prevents floating-point tails like `1.8333333333333333` on `126698` `r_value` and `120884` MME).
   - `interpolateVariables(...)` deduplicates trailing `%` when a template already writes `$(var)%` (fixes PSI Classes II–V so they render `0.6%`, not `0.6%%`).
   - `defaultUnit = "number"` and `defaultUnit = "number/mg"` (e.g. `120056` `bleed_risk = "approximately 1.0 in 100"`) are ignored.

2. **Nested `$(...)` interpolation inside `function` string literals** (`PathwayExpressionEngine.kt`)
   - 35 calculator `function` assignments embed `$(...)` inside quoted strings (16 in PE `120060`/`120061`/`120066`, 8 in Lab `126698`, 11 in CRC `120417`).
   - `evalNode` expands `Expr.Literal` strings containing `$(` at assignment time so `computedSummaryHtml` and plain-text Review Plan exports (`formatReviewPlanPlainText()`) do not leak raw tokens.

3. **`NumberInput.required: false` deliberately ignored** (`PathwaySession.kt`)
   - The only two reachable `NumberInput` nodes in all 19 calculators with explicit `"required": false` are `age_relative_crc` and `age_relative_ap` in `120417`.
   - Their prompts explicitly instruct *"if unknown, enter 60?"*, and downstream nodes immediately compute `$(age_relative_crc) - 10` and `smallerEq(...)`.
   - Empty `NumberInput` nodes remain blocked so downstream arithmetic never receives unset values.

4. **Choice option IDs, `TextValue` fields, and mid-form `autoRoute`**
   - Missing `id` fields on `radio`/`multi` options (`2,038 / 4,691` across all 65 docs) are synthesized deterministically as `opt_$idx`.
   - `TextValue` prefers `value` over `description` over `text` because 61 calculator (and 14 order-set) nodes leave `value` blank while dual-field nodes (`120061` Geneva, `120055` CAT/mMRC) store current text in `value`.
   - `tryAutoRoute()` refuses to advance while an interactive calculator/order set on the current step is still `IN_PROGRESS` (24 `contentNode`s combine `autoRoute` with an extension, e.g. `120884` MME Step 3).

---

## Raw UpToDate DB Anomalies (Not Engine Bugs)

### Unreachable (Orphaned) Nodes
Leftover nodes inside UpToDate's JSON with no path from `start`. Our engine never visits them, so they have no runtime impact:

- **`120056` — CHA2DS2-VASc male & female (19 unreachable nodes in each)**
  - An old embedded, disconnected HAS-BLED subgraph: `HAS-BLED opening paragraph` (`info`), `patient_characteristics_HAS_BLED` (`multi`), `HAS-BLED score` (`decision`), `Bleed risk = 0..5-9` (`function`), `node_text_HAS_BLED_calculated` (`text`), and age warning `if`/`info` nodes (`<65`, `≥65`, `≥75`, routing).
  - Only the 10 `Stroke risk = 0..9` function nodes connect to `endpoint`.
- **`120417` — Determine when to screen - simplified (1 unreachable node)**
  - `CRC_age_display2` (`text`, description `" (when $(age_relative_crc) years-old)"`), referenced only once in the document (its own definition).
- **`138287` — PHQ-9 (1 unreachable node)**
  - `phq_9_user_entry` (`input`, `required: false`, placeholder `"Unknown (will launch PHQ-9 questionnaire)"`), completely disconnected with zero incoming or outgoing connections.

### Reachable Dead-End `info` Nodes (0 Outgoing Connections)
- **`122238` — Prediabetes any criteria**: `"No tests"` (`info`) when all 3 table rows are marked `"Not done"` (`0.1 + 0.1 + 0.1 == 0.3`).
- **`126698` — Lab value entry**: 2 `"Warning"` (`info`) nodes triggered when `bilirubin_total < bilirubin_direct` (Imperial and SI branches).

### Raw Content / Formula Typos Preserved Verbatim
- **`120063` — Corrected serum sodium**: endpoint HTML literally says `mg/dL` instead of `mEq/L`.
- **`126698` — Lab value entry**: `albumin_SI` (range `0–70 g/L`) divides by `3.3` instead of `33` in the raw DB expression (`$(albumin_magnitude_SI)=round($(albumin_SI)/3.3, 1)`).
- **`120413` — Acute pharyngitis in adults: Evaluation**: Step 3 carries an orphaned `isSummaryLink` (`690d3c4c7133c46ade3612f1`) with malformed template `$(covid19test |"No testing selected"_copy)` (undefined variable + `_copy` outside quotes). `buildReviewPlan()` skips any summary item still containing raw `$(` after interpolation.

### Pre-Interaction `COMPLETED` State on Optional `Multi` Calculators
- On `Multi`-only calculators whose options specify `notSelectedValue = "0"` (e.g. **CURB-65** `120057`), `evaluateExtension` immediately evaluates to `COMPLETED` with score `0` (`Estimated mortality: 0.7%`) before the clinician taps any option or `"None"`, because unselected items default to `0`. This behavior is currently left intact.

---

## Verification

```bash
./gradlew :shared:desktopTest --tests "com.clinref.app.domain.pathways.*" --tests "com.clinref.app.ui.pathways.*" --stacktrace
```
