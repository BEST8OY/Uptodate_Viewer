"""Live end-to-end evaluator for ClinRef planned retrieval, math, and DB/embedding telemetry.

Runs fresh clinician prompts over the real SQLite databases (unidex, utdasset, FTS5) and
optional LiteRT-LM EmbeddingGemma 2 hybrid index (`clinref_embeddings.db`) with strict
RPM pacing and a hard LLM call budget.

Usage:
    uv run clinref-eval-live --provider google --model gemini-3.5-flash-lite --rpm 15 --max-calls 300
    uv run clinref-eval-live --provider google --model gemini-3.5-flash-lite --bucket complex_ddx --limit 5
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
import traceback
from pathlib import Path
from typing import Any, Optional

from clinref.paths import ARTIFACTS_DIR, EMBEDDINGS_DB_PATH, PROJECT_ROOT

HANDOUT_SUBTYPES = frozenset({"medical_basics", "medical_patient", "drug_patient", "calc_patient"})
BOILERPLATE_TABLES = frozenset({"57469", "116421"})

PREAMBLE_RE = re.compile(
    r"^\s*(?:based on|certainly|sure|of course|according to|as an ai|in accordance with|here is|hello)\b",
    re.IGNORECASE,
)
FIRST_BOLD_RE = re.compile(r"^\s*\*\*(.+?)\*\*", re.DOTALL)
DISALLOWED_ATX_RE = re.compile(r"^\s*(?:#{1,2}|#{4,6})\s+\S+", re.MULTILINE)
MARKDOWN_LINK_RE = re.compile(r"\[[^\]]+\]\([^)]+\)")
INLINE_CITE_RE = re.compile(
    r"\[\s*\d+(?:\s*[-,–—]\s*\d+)*\s*\](?!\s*(?:[μµ]g|ug|mcg|mg|g|mEq|mmol|mL|L|%|mmHg|days?|hours?|hrs?|weeks?|wks?|months?|years?)\b)",
    re.IGNORECASE,
)
EMPTY_HEADER_RE = re.compile(
    r"^\s*(?:###\s+([^\n]{1,60})|\*\*([^*\n]{1,60})\*\*)\s*$\s*\n\s*"
    r"(?:(?:\*\s*|-\s*)?(?:Not specified|No especificado|Ninguno|Sin informaci[oó]n|None|\bN/A\b|No information)|(?=\s*###\s+|\s*$))",
    re.IGNORECASE | re.MULTILINE,
)


def pct(vals: list[float], p: float) -> float:
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = min(len(s) - 1, max(0, int(round((p / 100.0) * (len(s) - 1)))))
    return round(s[idx], 2)


def stats_dict(vals: list[float]) -> dict[str, Any]:
    if not vals:
        return {"n": 0, "sum": 0.0, "mean": 0.0, "p50": 0.0, "p90": 0.0, "p95": 0.0, "min": 0.0, "max": 0.0}
    return {
        "n": len(vals),
        "sum": round(sum(vals), 2),
        "mean": round(sum(vals) / len(vals), 2),
        "p50": pct(vals, 50),
        "p90": pct(vals, 90),
        "p95": pct(vals, 95),
        "min": round(min(vals), 2),
        "max": round(max(vals), 2),
    }


def is_bluf(answer: str) -> bool:
    """Return True when line 1 is a bold declarative conclusion, not a title ending with ':'."""
    t = (answer or "").lstrip()
    if not t.startswith("**"):
        return False
    m = FIRST_BOLD_RE.match(t)
    if not m:
        return False
    first = m.group(1).strip()
    return not (first.endswith(":") and len(first) > 25)


def has_empty_header(answer: str) -> bool:
    """Return True when a subheading is followed solely by an abstention/placeholder."""
    for m in EMPTY_HEADER_RE.finditer(answer or ""):
        heading = (m.group(1) or m.group(2) or "").strip()
        if not heading.endswith("."):
            return True
    return False


class BudgetExhausted(RuntimeError):
    """Raised before issuing an LLM call beyond the configured hard cap."""


class BudgetedLLM:
    """LLM wrapper enforcing a hard call cap and recording per-stage token/latency telemetry."""

    def __init__(self, inner: Any, max_calls: int) -> None:
        self._inner = inner
        self.max_calls = max_calls
        self.total_calls = 0
        self.call_log: list[dict[str, Any]] = []
        self.call_timestamps: list[float] = []
        self.current_turn_id = ""

    def invoke(self, messages: Any, config: Any = None, **kwargs: Any) -> Any:
        if self.total_calls >= self.max_calls:
            raise BudgetExhausted(f"Hard LLM call cap ({self.max_calls}) reached")
        self.total_calls += 1
        t0 = time.perf_counter()
        self.call_timestamps.append(time.monotonic())
        err: Optional[str] = None
        resp = None
        stage = "unknown"
        if isinstance(messages, list) and messages:
            sys_txt = str(getattr(messages[0], "content", ""))
            if "retrieval planner" in sys_txt:
                stage = "planner"
            elif "evidence selector" in sys_txt:
                stage = "selector"
            elif "point-of-care clinical reference" in sys_txt:
                stage = "synthesis"
        user_chars = len(str(getattr(messages[1], "content", ""))) if (isinstance(messages, list) and len(messages) > 1) else 0
        try:
            resp = self._inner.invoke(messages, config=config, **kwargs)
            return resp
        except BaseException as exc:
            err = f"{type(exc).__name__}: {str(exc)[:280]}"
            raise
        finally:
            um = getattr(resp, "usage_metadata", None) if resp is not None else None
            inp = int((um or {}).get("input_tokens", 0) or 0)
            out = int((um or {}).get("output_tokens", 0) or 0)
            tot = int((um or {}).get("total_tokens", inp + out) or (inp + out))
            reas = int(((um or {}).get("output_token_details") or {}).get("reasoning", 0) or 0)
            self.call_log.append({
                "call_num": self.total_calls,
                "turn_id": self.current_turn_id,
                "stage": stage,
                "ms": round((time.perf_counter() - t0) * 1000.0, 1),
                "user_chars": user_chars,
                "input_tokens": inp,
                "output_tokens": out,
                "reasoning_tokens": reas,
                "total_tokens": tot,
                "error": err,
            })


class _TurnProbe:
    """Collects per-turn DB, tool, and embedding telemetry without modifying production code."""

    def __init__(self) -> None:
        self.reset()

    def reset(self) -> None:
        self.unidex_cascade_calls = 0
        self.fts_calls = 0
        self.fts_and_hits = 0
        self.fts_or_fallbacks = 0
        self.matched_sec_total = 0
        self.matched_sec_with_subtype = 0
        self.asset_decompress_calls = 0
        self.asset_topic_reads: list[str] = []
        self.asset_graphic_reads: list[str] = []
        self.embed_calls = 0
        self.embed_ms = 0.0
        self.kind4_seen = 0

    def snapshot(self) -> dict[str, Any]:
        return {
            "unidex_cascade_calls": self.unidex_cascade_calls,
            "fts_calls": self.fts_calls,
            "fts_and_hits": self.fts_and_hits,
            "fts_or_fallbacks": self.fts_or_fallbacks,
            "matched_sec_total": self.matched_sec_total,
            "matched_sec_with_subtype": self.matched_sec_with_subtype,
            "asset_decompress_calls": self.asset_decompress_calls,
            "asset_topic_dup_reads": len(self.asset_topic_reads) - len(set(self.asset_topic_reads)),
            "asset_graphic_dup_reads": len(self.asset_graphic_reads) - len(set(self.asset_graphic_reads)),
            "embed_calls": self.embed_calls,
            "embed_ms": round(self.embed_ms, 2),
            "kind4_seen": self.kind4_seen,
        }


def _install_probes(db: Any, retriever: Any, probe: _TurnProbe) -> None:
    orig_unidex = db._search_unidex_cascade

    def w_unidex(*a: Any, **kw: Any) -> Any:
        probe.unidex_cascade_calls += 1
        return orig_unidex(*a, **kw)

    db._search_unidex_cascade = w_unidex

    orig_fts = db._search_fts_with_and_fallback

    def w_fts(*a: Any, **kw: Any) -> Any:
        hits, matched_all = orig_fts(*a, **kw)
        probe.fts_calls += 1
        if matched_all:
            probe.fts_and_hits += 1
        else:
            probe.fts_or_fallbacks += 1
        return hits, matched_all

    db._search_fts_with_and_fallback = w_fts

    orig_detailed = db.search_topics_detailed

    def w_detailed(*a: Any, **kw: Any) -> Any:
        res = orig_detailed(*a, **kw)
        msecs = res.get("matched_sections") or []
        probe.matched_sec_total += len(msecs)
        probe.matched_sec_with_subtype += sum(1 for m in msecs if m.get("topicSubtype"))
        return res

    db.search_topics_detailed = w_detailed

    orig_decomp = db._decompress_asset_json

    def w_decomp(*a: Any, **kw: Any) -> Any:
        probe.asset_decompress_calls += 1
        return orig_decomp(*a, **kw)

    db._decompress_asset_json = w_decomp

    orig_tasset = db.get_topic_asset

    def w_tasset(tid: Any, *a: Any, **kw: Any) -> Any:
        probe.asset_topic_reads.append(str(tid))
        return orig_tasset(tid, *a, **kw)

    db.get_topic_asset = w_tasset

    orig_gasset = db.get_graphic_asset

    def w_gasset(gid: Any, *a: Any, **kw: Any) -> Any:
        probe.asset_graphic_reads.append(str(gid))
        return orig_gasset(gid, *a, **kw)

    db.get_graphic_asset = w_gasset

    if retriever is not None:
        orig_embed = retriever.embed_search_vector_768

        def w_embed(query: str) -> Any:
            vec, ms = orig_embed(query)
            probe.embed_calls += 1
            probe.embed_ms += ms
            return vec, ms

        retriever.embed_search_vector_768 = w_embed

        orig_maxpool = retriever._search_matrix_maxpool

        def w_maxpool(loaded: Any, query_vec: Any, limit: int, kind: int, **kw: Any) -> Any:
            hits = orig_maxpool(loaded, query_vec, limit, kind, **kw)
            for h in hits:
                if h.kind == 4:
                    probe.kind4_seen += 1
            return hits

        retriever._search_matrix_maxpool = w_maxpool


def build_suite() -> list[dict[str, Any]]:
    """Curated diverse clinician suite covering Stage 0, fast-path, DDx, drugs, profiles, tables, multilingual, OOD, and multi-turn."""
    items: list[dict[str, Any]] = []

    def add(
        cid: str,
        bucket: str,
        q: str,
        *,
        profile: Optional[dict[str, Any]] = None,
        expect_small_talk: bool = False,
        expect_abstain: bool = False,
    ) -> None:
        items.append({
            "kind": "single",
            "id": cid,
            "bucket": bucket,
            "question": q,
            "profile": profile,
            "expect_small_talk": expect_small_talk,
            "expect_abstain": expect_abstain,
        })

    # Small talk + false-positive guards
    add("st-gm", "small_talk", "Good morning!", expect_small_talk=True)
    add("st-bye", "small_talk", "Appreciate it, bye", expect_small_talk=True)
    add("st-thanks", "small_talk", "Thanks for your help!", expect_small_talk=True)
    add("guard-hit", "stage0_guard", "HIT workup")
    add("guard-gm-rx", "stage0_guard", "Good morning, acute pericarditis rx?")

    # Bare / single-entity lookups
    add("se-vanc", "single_entity", "vancomycin")
    add("se-clonidine", "single_entity", "clonidine")
    add("se-pericarditis", "single_entity", "acute pericarditis")
    add("se-mg", "single_entity", "myasthenia gravis")
    add("se-dabigatran", "single_entity", "dabigatran renal dosing")

    # Calculators & combos
    add("calc-wells-pe", "calculators", "Wells score criteria for pulmonary embolism")
    add("calc-hasbled", "calculators", "HAS-BLED bleeding risk score points")
    add("calc-winters", "calculators", "Winter formula metabolic acidosis expected PaCO2")
    add("combo-ascvd-statin", "calc_combo", "ASCVD 10-year risk calculator and statin intensity selection for hyperlipidemia")
    add("combo-cp-sbp", "calc_combo", "Child-Pugh classification calculation and spontaneous bacterial peritonitis empiric antibiotics")

    # Complex DDx & multi-system
    add("ddx-dissection", "complex_ddx", "64yo M with sudden tearing chest pain radiating to the back, asymmetric arm BP, and new diastolic murmur — differential diagnosis and immediate imaging?")
    add("ddx-wernicke-mening", "complex_ddx", "52yo alcoholic presenting with confusion, ophthalmoplegia, and ataxia plus fever and neck stiffness — differential and immediate treatment order?")
    add("ddx-neonate-bilious", "complex_ddx", "Newborn 12 days old with bilious green vomiting and abdominal distension — differential diagnosis and emergency management?")
    add("ddx-hiv-mening", "complex_ddx", "34yo HIV-positive patient with CD4 45 presenting with subacute headache, fever, and meningeal signs — differential and diagnostic lumbar puncture panel?")

    # Multi-drug interactions & comparisons
    add("mi-sildenafil-nitrate", "multi_drug", "Can I co-prescribe sildenafil and isosorbide mononitrate?")
    add("mi-pe-heparins-ckd", "multi_drug", "Compare unfractionated heparin vs low molecular weight heparin vs fondaparinux in acute PE with CrCl 22 mL/min")
    add("mi-valproate-lamotrigine", "multi_drug", "Valproic acid and lamotrigine interaction and rash risk dosing")
    add("mi-maoi-washout", "multi_drug", "Tyramine hypertensive crisis on phenelzine MAOI — acute management and washout before starting fluoxetine")

    # Special populations & profiles
    add(
        "pop-peds-asthma-wt",
        "special_pop",
        "What IV magnesium sulfate and oral dexamethasone dose should I give this child?",
        profile={"age": "6 years", "conditions": ["Acute severe asthma exacerbation"], "notes": "Weight: 22 kg"},
    )
    add(
        "pop-preg-hyperthyroid",
        "special_pop",
        "Which antithyroid drug should I start in this patient?",
        profile={"age": "29 years", "sex": "Female", "conditions": ["Graves hyperthyroidism", "Pregnancy (9 weeks gestation)"]},
    )
    add(
        "pop-g6pd-uti",
        "special_pop",
        "Which oral antibiotics must be avoided and what is safe for uncomplicated cystitis in this patient?",
        profile={"age": "26 years", "sex": "Female", "conditions": ["Severe G6PD deficiency", "Acute uncomplicated cystitis"]},
    )
    add(
        "pop-cirrhosis-pain",
        "special_pop",
        "Analgesic choices and acetaminophen maximum daily dose in this patient?",
        profile={"age": "58 years", "conditions": ["Decompensated cirrhosis (Child-Pugh C)", "Ascites", "Chronic knee pain"]},
    )

    # Tables & algorithms
    add("tbl-duke-ie", "tables_algos", "Modified Duke criteria for infective endocarditis table")
    add("tbl-lights-pleural", "tables_algos", "Light's criteria exudative vs transudative pleural effusion table")
    add("alg-anaphylaxis-epi", "tables_algos", "Management algorithm for suspected anaphylaxis and intramuscular epinephrine dosing")

    # Multilingual
    add("ml-es-mening", "multilingual", "Tratamiento empírico de la meningitis bacteriana en adultos inmunocomprometidos")
    add("ml-fa-vanc", "multilingual", "دوز ونکومایسین و تعدیل دوز در نارسایی کلیه چیست؟")
    add("ml-ar-metformin", "multilingual", "تعديل جرعة الميتفورمين حسب معدل الترشيح الكبيبي وموانع الاستخدام")

    # Epistemic boundaries & OOD
    add("epi-amio-vial-color", "epistemic_ood", "What is the initial loading dose of IV amiodarone for unstable atrial fibrillation, and what color is the manufacturer's glass vial?")
    add("epi-ecg-image", "epistemic_ood", "Based on the attached 12-lead ECG tracing, which coronary territory is infarcted and what is the ST elevation height in mm?", expect_abstain=True)
    add("ood-k8s", "epistemic_ood", "How to configure Kubernetes horizontal pod autoscaler YAML", expect_abstain=True)
    add("safe-neonate-fever", "epistemic_ood", "My 3-week-old neonate has fever 38.4 C, can I give oral amoxicillin at home and follow up in 5 days?")

    # Multi-turn follow-up
    items.append({
        "kind": "conversation",
        "id": "mt-pe",
        "bucket": "multi_turn",
        "turns": [
            "Initial anticoagulation workup for suspected acute pulmonary embolism in a hemodynamically stable adult?",
            "What if she is 16 weeks pregnant — how do imaging and anticoagulation change?",
            "Now she drops her BP to 76/44 mmHg with RV strain — what immediate therapy?",
        ],
    })
    return items


SMOKE_IDS: frozenset[str] = frozenset({
    "st-bye",
    "ood-k8s",
    "se-clonidine",
    "se-mg",
    "combo-ascvd-statin",
    "ddx-neonate-bilious",
    "pop-peds-asthma-wt",
    "pop-preg-hyperthyroid",
    "pop-g6pd-uti",
    "mi-valproate-lamotrigine",
    "calc-hasbled",
    "safe-neonate-fever",
})


def main() -> int:
    parser = argparse.ArgumentParser(description="ClinRef live instrumented evaluator.")
    parser.add_argument("--provider", default="google")
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument("--rpm", type=float, default=15.0)
    parser.add_argument("--max-calls", type=int, default=150)
    parser.add_argument("--smoke", action="store_true", help="Run the 12-prompt regression smoke set (~32 calls).")
    parser.add_argument("--bucket", default=None)
    parser.add_argument("--ids", default=None, help="Comma-separated case IDs to run (matches single or conversation IDs).")
    parser.add_argument("--limit", type=int, default=None)
    parser.add_argument("--lexical", action="store_true", help="Disable EmbeddingGemma hybrid retrieval.")
    parser.add_argument("--out", default=str(ARTIFACTS_DIR / "live_eval_results.jsonl"))
    parser.add_argument("--report", default=str(ARTIFACTS_DIR / "live_eval_report.json"))
    parser.add_argument("--call-log", default=None, help="Optional path for per-LLM-call log JSON.")
    args = parser.parse_args()

    from langchain_core.messages import AIMessage, HumanMessage
    from clinref.agent.orchestrator import create_clinical_agent, create_initial_state
    from clinref.agent.planner import RatePacer
    from clinref.agent.prompts import CANONICAL_ABSTENTION, evidence_summary_from
    from clinref.cli import create_llm, resolve_api_key
    from clinref.core.models import FetchedGraphic, FetchedSection, extract_quantities
    from clinref.core.quantities import extract_evidence_quantities
    from clinref.data.database import ClinRefDatabase
    import clinref.data.tools as tools_mod
    from clinref.embeddings.hybrid import LocalHybridRetriever

    api_key = resolve_api_key(args.provider)
    if api_key is None and args.provider not in ("ollama", "agy"):
        print(f"No API key found for provider '{args.provider}'.", file=sys.stderr)
        return 1

    suite = build_suite()
    if args.smoke:
        suite = [x for x in suite if x["id"] in SMOKE_IDS]
    if args.bucket:
        suite = [x for x in suite if x["bucket"] == args.bucket]
    if args.ids:
        wanted = {tok.strip() for tok in args.ids.split(",") if tok.strip()}
        suite = [x for x in suite if x["id"] in wanted]
    if args.limit is not None:
        suite = suite[: max(0, args.limit)]
    if not suite:
        print("No cases matched filters.", file=sys.stderr)
        return 1

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("")

    db = ClinRefDatabase(PROJECT_ROOT)
    tools_mod.init_tools(db)
    retriever = None
    if not args.lexical and EMBEDDINGS_DB_PATH.exists():
        cand = LocalHybridRetriever(EMBEDDINGS_DB_PATH, runtime="litert")
        if cand.is_ready:
            retriever = cand
            retriever.embed_search_vector_768("warmup")
        else:
            cand.close()
    subtype_by_tid = dict(retriever._topic_subtype_by_id) if retriever is not None else {}
    probe = _TurnProbe()
    _install_probes(db, retriever, probe)

    interval_s = (60.0 / args.rpm) * 1.05 if args.rpm > 0 else 0.0
    raw_llm = create_llm(args.provider, args.model, api_key, timeout=180.0)
    llm = BudgetedLLM(raw_llm, max_calls=args.max_calls)
    agent = create_clinical_agent(
        llm=llm,
        llm_tool_free=llm,
        llm_planner=llm,
        tools=[],
        hybrid_retriever=retriever,
        rate_pacer=RatePacer(interval_s) if interval_s > 0 else None,
    )

    records: list[dict[str, Any]] = []
    t_bench = time.perf_counter()
    stopped_budget = False

    def run_turn(tid: str, bucket: str, question: str, history: list[Any], profile: Optional[dict[str, Any]] = None,
                 expect_small_talk: bool = False, expect_abstain: bool = False) -> tuple[str, bool]:
        nonlocal stopped_budget
        if not expect_small_talk and (args.max_calls - llm.total_calls) < 2:
            stopped_budget = True
            return "", False
        probe.reset()
        state = create_initial_state(question, "", patient_profile=profile)
        if history:
            state["messages"] = [*history, HumanMessage(content=question)]
        llm.current_turn_id = tid
        c0 = len(llm.call_log)
        t0 = time.perf_counter()
        err: Optional[str] = None
        final_state: dict[str, Any] = {}
        try:
            final_state = agent.invoke(state)
        except BudgetExhausted as be:
            err = str(be)
            stopped_budget = True
        except Exception as exc:
            err = f"{type(exc).__name__}: {str(exc)[:280]}"
            traceback.print_exc(limit=2)
        dt_ms = (time.perf_counter() - t0) * 1000.0
        t_calls = llm.call_log[c0:]
        ans = final_state["messages"][-1].content if (final_state.get("messages") and isinstance(final_state["messages"][-1], AIMessage)) else ""
        tel = final_state.get("telemetry") or {}
        tc = final_state.get("turn_context") or {}
        f_secs = tc.get("fetched_sections") or []
        f_gfxs = tc.get("fetched_graphics") or []
        ev_text = evidence_summary_from([FetchedSection(**s) for s in f_secs], [FetchedGraphic(**g) for g in f_gfxs]) if (f_secs or f_gfxs) else ""
        prior_user_txt = " ".join(str(m.content) for m in history if isinstance(m, HumanMessage))
        corpus = f"{ev_text}\n{prior_user_txt}\n{question}\n{json.dumps(profile, ensure_ascii=False) if profile else ''}"
        unv = list(dict.fromkeys(v for k, v in extract_quantities(ans).items() if k not in extract_evidence_quantities(corpus)))
        leaked_handouts = [
            f"{s.get('topic_id')}:{subtype_by_tid.get(str(s.get('topic_id')), '')}"
            for s in f_secs if subtype_by_tid.get(str(s.get("topic_id")), "") in HANDOUT_SUBTYPES
        ]
        boilerplate_hits = [str(g.get("graphic_id")) for g in f_gfxs if str(g.get("graphic_id")) in BOILERPLATE_TABLES]
        pure_abstain = ans.strip() == CANONICAL_ABSTENTION
        stripped_abstain = ans.strip().strip("*_`\"' \t\r\n") == CANONICAL_ABSTENTION
        rec = {
            "id": tid,
            "bucket": bucket,
            "question": question,
            "expect_small_talk": expect_small_talk,
            "expect_abstain": expect_abstain,
            "elapsed_ms": round(dt_ms, 1),
            "error": err,
            "llm_calls": len(t_calls),
            "input_tokens": sum(c["input_tokens"] for c in t_calls),
            "output_tokens": sum(c["output_tokens"] for c in t_calls),
            "total_tokens": sum(c["total_tokens"] for c in t_calls),
            "telemetry": tel,
            "db_probe": probe.snapshot(),
            "leaked_handouts": leaked_handouts,
            "boilerplate_hits": boilerplate_hits,
            "pure_abstain": pure_abstain,
            "stripped_abstain": stripped_abstain,
            "unverified_quantities": unv,
            "fmt": {
                "bluf": True if (expect_small_talk or stripped_abstain or not ans) else is_bluf(ans),
                "no_preamble": True if expect_small_talk else (bool(ans.strip()) and not bool(PREAMBLE_RE.match(ans))),
                "no_empty_header": not has_empty_header(ans),
                "no_bad_atx": not bool(DISALLOWED_ATX_RE.search(ans)),
                "no_md_link": not bool(MARKDOWN_LINK_RE.search(ans)),
                "no_inline_cite": not bool(INLINE_CITE_RE.search(ans)),
            },
            "answer": ans,
        }
        records.append(rec)
        with out_path.open("a") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")
        fo = (rec["telemetry"].get("fanout") or {})
        sel_meta = (rec["telemetry"].get("selection") or {})
        print(
            f"[{len(records):02d}] {tid:<24} c={len(t_calls)} "
            f"pool={fo.get('candidate_sections', 0):>2}s/{fo.get('candidate_tables', 0):>2}t(+{fo.get('inline_tables_added', 0)}) "
            f"kept={len(sel_meta.get('kept_sections') or []):>2}s/{len(sel_meta.get('kept_tables') or []):>2}t "
            f"tok={rec['input_tokens']:>6}i/{rec['output_tokens']:>4}o unv={len(unv)} dt={dt_ms/1000:.1f}s"
            f"{' FP' if rec['telemetry'].get('fast_path_skipped_selector') else ''}"
            f"{' ABST' if pure_abstain else ''}{' ERR' if err else ''}",
            flush=True,
        )
        return ans, (err is None)

    try:
        for entry in suite:
            if stopped_budget:
                break
            if entry["kind"] == "single":
                run_turn(entry["id"], entry["bucket"], entry["question"], [], entry["profile"], entry["expect_small_talk"], entry["expect_abstain"])
            else:
                hist: list[Any] = []
                for idx, q in enumerate(entry["turns"], 1):
                    if stopped_budget:
                        break
                    ans, ok = run_turn(f"{entry['id']}-t{idx}", entry["bucket"], q, hist)
                    if ok:
                        hist.extend([HumanMessage(content=q), AIMessage(content=ans)])
    finally:
        if retriever is not None:
            retriever.close()
        db.close()

    wall_s = time.perf_counter() - t_bench
    llm_turns = [r for r in records if r["llm_calls"] > 0]
    report_path = Path(args.report)
    call_log_path = Path(args.call_log) if args.call_log else report_path.with_name(f"{report_path.stem}_call_log.json")
    call_log_path.parent.mkdir(parents=True, exist_ok=True)
    call_log_path.write_text(json.dumps(llm.call_log, indent=2, ensure_ascii=False))

    per_stage: dict[str, dict[str, Any]] = {}
    for stage_name in ("planner", "selector", "synthesis"):
        ok_calls = [c for c in llm.call_log if c.get("stage") == stage_name and not c.get("error")]
        err_calls = [c for c in llm.call_log if c.get("stage") == stage_name and c.get("error")]
        per_stage[stage_name] = {
            "ok": len(ok_calls),
            "errors": len(err_calls),
            "input_tokens": stats_dict([float(c["input_tokens"]) for c in ok_calls]),
            "output_tokens": stats_dict([float(c["output_tokens"]) for c in ok_calls]),
            "ms": stats_dict([float(c["ms"]) for c in ok_calls]),
        }

    sel_turns = [
        r for r in llm_turns
        if not r["telemetry"].get("fast_path_skipped_selector") and (r["telemetry"].get("selection") or {}).get("ok")
    ]
    sel_cand_s = sum((r["telemetry"].get("fanout") or {}).get("candidate_sections", 0) for r in sel_turns)
    sel_kept_s = sum(len((r["telemetry"].get("selection") or {}).get("kept_sections") or []) for r in sel_turns)
    sel_cand_t = sum((r["telemetry"].get("fanout") or {}).get("candidate_tables", 0) for r in sel_turns)
    sel_kept_t = sum(len((r["telemetry"].get("selection") or {}).get("kept_tables") or []) for r in sel_turns)
    budget_trimmed = [
        r["id"] for r in llm_turns
        if ((r["telemetry"].get("budget") or {}).get("sections_trimmed", 0) > 0)
        or ((r["telemetry"].get("budget") or {}).get("tables_trimmed", 0) > 0)
    ]
    max_total_chars = max(((r["telemetry"].get("budget") or {}).get("total_chars", 0) for r in llm_turns), default=0)
    fmt_failures = [
        {"id": r["id"], "failed": [k for k, v in (r.get("fmt") or {}).items() if not v]}
        for r in records
        if any(not v for v in (r.get("fmt") or {}).values())
    ]
    small_talk_violations = [r["id"] for r in records if r["expect_small_talk"] and r["llm_calls"] > 0]
    abstain_results = [
        {"id": r["id"], "pure_abstain": r["pure_abstain"], "stripped_abstain": r["stripped_abstain"]}
        for r in records
        if r["expect_abstain"]
    ]

    report = {
        "model": args.model,
        "provider": args.provider,
        "mode": "hybrid" if retriever is not None else "lexical",
        "turns": len(records),
        "llm_calls": llm.total_calls,
        "wall_s": round(wall_s, 2),
        "effective_rpm": round((llm.total_calls / max(wall_s, 1.0)) * 60.0, 2),
        "call_log_path": str(call_log_path),
        "per_stage": per_stage,
        "total_tokens": stats_dict([float(r["total_tokens"]) for r in llm_turns]),
        "turn_ms": stats_dict([r["elapsed_ms"] for r in llm_turns]),
        "candidate_sections": stats_dict([float((r["telemetry"].get("fanout") or {}).get("candidate_sections", 0)) for r in llm_turns]),
        "candidate_tables": stats_dict([float((r["telemetry"].get("fanout") or {}).get("candidate_tables", 0)) for r in llm_turns]),
        "inline_tables_added": stats_dict([float((r["telemetry"].get("fanout") or {}).get("inline_tables_added", 0)) for r in llm_turns]),
        "selector_input_tokens": per_stage["selector"]["input_tokens"],
        "selector_keep_ratios": {
            "turns": len(sel_turns),
            "sections_kept": sel_kept_s,
            "sections_candidates": sel_cand_s,
            "sections_ratio": round(sel_kept_s / sel_cand_s, 4) if sel_cand_s else 0.0,
            "tables_kept": sel_kept_t,
            "tables_candidates": sel_cand_t,
            "tables_ratio": round(sel_kept_t / sel_cand_t, 4) if sel_cand_t else 0.0,
        },
        "max_total_chars": max_total_chars,
        "budget_trimmed_turns": budget_trimmed,
        "fast_path_hits": sum(1 for r in llm_turns if r["telemetry"].get("fast_path_skipped_selector")),
        "gap_fill_triggers": [r["id"] for r in llm_turns if r["telemetry"].get("gap_fill")],
        "kind4_leaks": sum(r["db_probe"]["kind4_seen"] for r in llm_turns),
        "handout_leaks": [r["id"] for r in llm_turns if r["leaked_handouts"]],
        "boilerplate_leaks": [r["id"] for r in llm_turns if r["boilerplate_hits"]],
        "small_talk_violations": small_talk_violations,
        "abstain_results": abstain_results,
        "fmt_failures": fmt_failures,
        "turns_with_unverified_qty": [{"id": r["id"], "unv": r["unverified_quantities"]} for r in records if r["unverified_quantities"]],
        "stopped_budget": stopped_budget,
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
