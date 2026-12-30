"""Main entry point for ClinRef Python prototype.

Usage:
    python run.py                          # Interactive mode with GPT-4o
    python run.py --provider anthropic     # Use Claude
    python run.py --provider ollama        # Use local Ollama
    python run.py --provider agy           # Use local Antigravity CLI (no LLM API key needed)
    python run.py --query "AFib treatment" # Single query mode
    python run.py --test                   # Run test suite
"""

import argparse
import json
import os
import sys
import time
from pathlib import Path
from typing import Optional

from dotenv import load_dotenv

load_dotenv()

from clinref.data.database import ClinRefDatabase
from clinref.data.html_parser import extract_outline_sections
from clinref.core.models import PatientProfile, ToolCallRecord, TurnContext
from clinref.agent.prompts import build_system_prompt, extract_patient_context
from clinref.agent.planner import DEFAULT_MAX_EVIDENCE_CHARS
from clinref.data.tools import init_tools

# ---------------------------------------------------------------------------
# Default max_tokens only for providers that require it (Anthropic), pre-check credits
# against worst-case output (OpenRouter), or apply small backend defaults (NVIDIA NIM).
DEFAULT_MAX_OUTPUT_TOKENS_CLOUD = 16384
_PROVIDERS_REQUIRING_MAX_TOKENS = frozenset({"anthropic", "openrouter", "nvidia"})


def collect_patient_profile() -> Optional[dict]:
    """Interactively collect an optional patient profile (parity with the Kotlin UI's PatientProfile editor).

    Answers feed both the system prompt context and the evidence corpus, so values the
    clinician supplies are never flagged as invented quantities.
    """
    print("Patient profile (press Enter to skip a field — an empty profile disables patient context):")
    try:
        age = input("  Age: ").strip()
        sex = input("  Sex: ").strip()
        conditions = input("  Conditions (comma-separated): ").strip()
        medications = input("  Medications (comma-separated): ").strip()
        allergies = input("  Allergies (comma-separated): ").strip()
        notes = input("  Notes: ").strip()
    except (EOFError, KeyboardInterrupt):
        print()
        return None

    profile: dict = {}
    if age:
        profile["age"] = age
    if sex:
        profile["sex"] = sex
    for key, raw in (("conditions", conditions), ("medications", medications), ("allergies", allergies)):
        items = [part.strip() for part in raw.split(",") if part.strip()]
        if items:
            profile[key] = items
    if notes:
        profile["notes"] = notes
    return profile or None


def _build_references_section(validation_result: dict) -> str:
    """Build a formatted references section from validation result."""
    if not validation_result:
        return ""

    refs_lines = []

    if validation_result.get("topic_refs"):
        from collections import defaultdict
        by_topic = defaultdict(list)
        seen = set()
        for r in validation_result["topic_refs"]:
            key = (r.get("topic_id", ""), r.get("section_id", ""))
            if key not in seen:
                seen.add(key)
                display_title = r.get("topic_title") or r.get("topic_id", "Unknown")
                by_topic[display_title].append(
                    (r.get("label", ""), r.get("section_id", ""))
                )
        if by_topic:
            refs_lines.append("References:")
            for topic, sections in by_topic.items():
                refs_lines.append(f"  {topic}")
                for label, section_id in sections:
                    refs_lines.append(f"    - {label} (ID: {section_id})")

    if validation_result.get("graphic_refs"):
        if not refs_lines:
            refs_lines.append("References:")
        for g in validation_result["graphic_refs"]:
            refs_lines.append(f"  - Graphic {g.get('graphic_id', '')}: {g.get('label', '')}")

    return "\n\n" + "\n".join(refs_lines) if refs_lines else ""


# Provider -> environment variable mapping
_API_KEY_ENV = {
    "openai": "OPENAI_API_KEY",
    "anthropic": "ANTHROPIC_API_KEY",
    "mistral": "MISTRAL_API_KEY",
    "google": "GOOGLE_API_KEY",
    "openrouter": "OPENROUTER_API_KEY",
    "nvidia": "NVIDIA_API_KEY",
}

DEFAULT_NVIDIA_BASE_URL = "https://integrate.api.nvidia.com/v1"
DEFAULT_NVIDIA_MODEL = "nvidia/nemotron-3.5-super-vl-120b-a12b"


def normalize_nvidia_base_url(raw_url: Optional[str]) -> str:
    """Normalize NVIDIA / self-hosted NIM endpoint URLs to the base_url expected by ChatOpenAI."""
    cleaned = (raw_url or "").strip().rstrip("/")
    if not cleaned:
        return DEFAULT_NVIDIA_BASE_URL
    lower = cleaned.lower()
    if lower.endswith("/chat/completions"):
        base = cleaned[: -len("/chat/completions")].rstrip("/")
        return base or DEFAULT_NVIDIA_BASE_URL
    if lower.endswith("/v1"):
        return cleaned
    return f"{cleaned}/v1"


def resolve_api_key(provider: str, api_key: str = None) -> str | None:
    """Resolve API key: explicit arg > env var (None for key-free local providers)."""
    if api_key:
        return api_key
    if provider in ("agy", "ollama"):
        return None
    env_var = _API_KEY_ENV.get(provider)
    if env_var:
        return os.environ.get(env_var)
    # litellm providers use OPENAI_API_KEY by convention
    return os.environ.get("OPENAI_API_KEY")


def create_llm(
    provider: str,
    model: Optional[str] = None,
    api_key: Optional[str] = None,
    max_tokens: Optional[int] = None,
    thinking_level: Optional[str] = None,
    timeout: Optional[float] = 180.0,
):
    """Create a LangChain chat model with provider-appropriate defaults.

    Omits max_tokens by default for OpenAI, Google, Mistral, and Ollama so each provider
    uses its own model limit. Applies 16384 only for Anthropic, OpenRouter, and NVIDIA NIM.
    Sampling parameters are omitted to use provider defaults.
    """
    if max_tokens is None and provider in _PROVIDERS_REQUIRING_MAX_TOKENS:
        max_tokens = DEFAULT_MAX_OUTPUT_TOKENS_CLOUD

    if provider == "openai":
        from langchain_openai import ChatOpenAI
        kwargs: dict = {"model": model or "gpt-4o", "api_key": api_key, "timeout": timeout}
        if max_tokens is not None:
            kwargs["max_tokens"] = max_tokens
        return ChatOpenAI(**kwargs)
    elif provider == "anthropic":
        from langchain_anthropic import ChatAnthropic
        return ChatAnthropic(
            model=model or "claude-sonnet-4-20250514",
            api_key=api_key,
            max_tokens=max_tokens,
            timeout=timeout,
        )
    elif provider == "mistral":
        from langchain_mistralai import ChatMistralAI
        kwargs = {"model": model or "mistral-large-latest", "api_key": api_key, "timeout": timeout}
        if max_tokens is not None:
            kwargs["max_tokens"] = max_tokens
        return ChatMistralAI(**kwargs)
    elif provider == "google":
        from langchain_google_genai import ChatGoogleGenerativeAI
        kwargs = {
            "model": model or "gemini-2.5-flash",
            "google_api_key": api_key,
            "max_retries": 0,
            "timeout": timeout,
        }
        if max_tokens is not None:
            kwargs["max_output_tokens"] = max_tokens
        if thinking_level and thinking_level.lower() != "none":
            kwargs["thinking_config"] = {"thinking_level": thinking_level.upper()}
        return ChatGoogleGenerativeAI(**kwargs)
    elif provider == "openrouter":
        from langchain_openai import ChatOpenAI
        kwargs = {
            "model": model or "nvidia/nemotron-3.5-super-vl:free",
            "api_key": api_key or os.environ.get("OPENROUTER_API_KEY"),
            "base_url": os.environ.get("OPENROUTER_BASE_URL", "https://openrouter.ai/api/v1"),
            "timeout": timeout,
        }
        if max_tokens is not None:
            kwargs["max_tokens"] = max_tokens
        return ChatOpenAI(**kwargs)
    elif provider == "nvidia":
        from langchain_openai import ChatOpenAI
        kwargs = {
            "model": model or DEFAULT_NVIDIA_MODEL,
            "api_key": api_key or os.environ.get("NVIDIA_API_KEY"),
            "base_url": normalize_nvidia_base_url(os.environ.get("NVIDIA_BASE_URL")),
            "timeout": timeout,
        }
        if max_tokens is not None:
            kwargs["max_tokens"] = max_tokens
        if thinking_level and thinking_level.lower() != "none":
            kwargs["reasoning_effort"] = thinking_level.lower()
        return ChatOpenAI(**kwargs)
    elif provider == "agy":
        from clinref.agent.agy_model import AgyChatModel
        return AgyChatModel(model_name=model)
    elif provider == "ollama":
        try:
            from langchain_community.chat_models import ChatOllama
            kwargs = {"model": model or "llama3.2", "base_url": "http://localhost:11434", "timeout": timeout}
            if max_tokens is not None:
                kwargs["num_predict"] = max_tokens
            return ChatOllama(**kwargs)
        except ImportError:
            from langchain_openai import ChatOpenAI
            kwargs = {
                "model": model or "llama3.2",
                "api_key": "ollama",
                "base_url": os.environ.get("OLLAMA_BASE_URL", "http://localhost:11434/v1"),
                "timeout": timeout,
            }
            if max_tokens is not None:
                kwargs["max_tokens"] = max_tokens
            return ChatOpenAI(**kwargs)
    else:
        # Use litellm if langchain_community is present, otherwise fallback to OpenAI-compatible ChatOpenAI
        try:
            from langchain_community.chat_models import ChatLiteLLM
            model_name = model or f"{provider}/gpt-4o"
            kwargs = {"model": model_name, "api_key": api_key, "timeout": timeout}
            if max_tokens is not None:
                kwargs["max_tokens"] = max_tokens
            return ChatLiteLLM(**kwargs)
        except ImportError:
            from langchain_openai import ChatOpenAI
            kwargs = {"model": model or "gpt-4o", "api_key": api_key, "timeout": timeout}
            if max_tokens is not None:
                kwargs["max_tokens"] = max_tokens
            return ChatOpenAI(**kwargs)


def _stream_agent_turn(agent, initial_state: dict, token_tracker) -> tuple[str, Optional[dict], float]:
    """Run one agent turn with structured status logs and return (answer, validation_result, elapsed_s)."""
    from langchain_core.messages import AIMessage

    answer = ""
    validation_result = None
    config = {"callbacks": [token_tracker]}
    turn_t0 = time.perf_counter()
    step_t0 = turn_t0
    phase2_round = 0
    is_small_talk = False

    for event in agent.stream(initial_state, config=config, stream_mode="updates"):
        now = time.perf_counter()
        dt = now - step_t0
        step_t0 = now

        for node_name, node_output in event.items():
            if not node_output or not isinstance(node_output, dict):
                continue
            messages = node_output.get("messages", [])

            if node_name == "small_talk_reply":
                is_small_talk = True
                for msg in messages:
                    if hasattr(msg, "content") and msg.content:
                        answer = msg.content

            elif node_name == "node_plan_retrieval":
                plan = (node_output.get("telemetry") or {}).get("plan") or {}
                print(
                    f"  [Plan | {dt:.2f}s] ok={plan.get('ok')} intent={plan.get('intent')} "
                    f"queries={len(plan.get('queries') or [])} facets={len(plan.get('facets') or [])} "
                    f"need_calc={plan.get('need_calculator')}"
                )
                if plan.get("facets"):
                    print(f"    [Facets] {', '.join(plan['facets'])}")
                for q in plan.get("queries") or []:
                    print(f"    [Query] {q.get('q')!r} (scope={q.get('scope')}, tables={q.get('want_tables')})")

            elif node_name == "node_fanout_retrieve":
                tel = node_output.get("telemetry") or {}
                fo = tel.get("fanout") or {}
                print(
                    f"  [Fan-Out | {dt:.2f}s] mode={fo.get('mode')} "
                    f"embed={fo.get('embed_ms', 0.0):.0f}ms lex={fo.get('lex_ms', 0.0):.0f}ms "
                    f"rank={fo.get('rank_ms', 0.0):.0f}ms fetch={fo.get('fetch_ms', 0.0):.0f}ms | "
                    f"cands={fo.get('candidate_sections', 0)}s/{fo.get('candidate_tables', 0)}t "
                    f"filtered=(handouts:{fo.get('filtered_handouts', 0)}, drugs:{fo.get('filtered_drugs', 0)}) "
                    f"enrich=(tbl+{fo.get('inline_tables_added', 0)}, relBoost:{fo.get('related_boosted_topics', 0)}, calc+{fo.get('linked_calcs_added', 0)})"
                )
                for pq in fo.get("per_query") or []:
                    print(
                        f"    [SubQ] {pq.get('q')!r} [{pq.get('match_type')}, maxSim={pq.get('max_topic_sim', 0.0):.3f}] "
                        f"-> {', '.join(pq.get('top_topics') or [])}"
                    )
                if tel.get("fast_path_skipped_selector"):
                    print("    [Fast-Path] single-entity exact hit -> skipped selector (2 LLM calls total)")

            elif node_name == "node_select_evidence":
                sel = (node_output.get("telemetry") or {}).get("selection") or {}
                print(
                    f"  [Select | {dt:.2f}s] ok={sel.get('ok')} fallback={sel.get('used_fallback')} | "
                    f"kept={len(sel.get('kept_sections') or [])}s/{len(sel.get('kept_tables') or [])}t "
                    f"gaps={len(sel.get('gap_queries') or [])}"
                )
                if sel.get("kept_sections"):
                    print(f"    [Sections] {'; '.join(sel['kept_sections'])}")
                if sel.get("kept_tables"):
                    print(f"    [Tables] {'; '.join(sel['kept_tables'])}")
                for g in sel.get("gap_queries") or []:
                    print(f"    [GapQ] {g.get('q')!r} (scope={g.get('scope')})")

            elif node_name == "node_gap_fill_retrieve":
                gf = (node_output.get("telemetry") or {}).get("gap_fill") or {}
                print(
                    f"  [Gap-Fill | {dt:.2f}s] mode={gf.get('mode')} "
                    f"queries={gf.get('queries')} | "
                    f"added={len(gf.get('added_sections') or [])}s/{len(gf.get('added_tables') or [])}t"
                )
                if gf.get("added_sections"):
                    print(f"    [Added Sections] {'; '.join(gf['added_sections'])}")
                if gf.get("added_tables"):
                    print(f"    [Added Tables] {'; '.join(gf['added_tables'])}")

            elif node_name == "node_clinical_synthesis":
                phase2_round += 1
                if node_output.get("validation_result"):
                    validation_result = node_output["validation_result"]
                b = (node_output.get("telemetry") or {}).get("budget") or {}
                if b:
                    print(
                        f"    [Budget] {b.get('sections_out')}/{b.get('sections_in')}s "
                        f"(trim={b.get('sections_trimmed')}, stubs={b.get('dropped_stubs')}), "
                        f"{b.get('tables_out')}/{b.get('tables_in')}t (trim={b.get('tables_trimmed')}), "
                        f"{b.get('total_chars', 0):,} chars"
                    )
                for msg in messages:
                    if hasattr(msg, "content") and msg.content:
                        answer = msg.content
                        words = len(str(msg.content).split())
                        print(f"  [Phase 2 #{phase2_round} | {dt:.2f}s] LLM synthesized draft ({len(str(msg.content)):,} chars, {words} words)")


    elapsed = time.perf_counter() - turn_t0
    if not is_small_talk:
        print(f"  [Turn Elapsed] {elapsed:.2f}s")

    if validation_result and not validation_result.get("passed") and validation_result.get("blocked_reason"):
        blocked_reason = validation_result["blocked_reason"]
        if not answer.startswith("Clinical Response Verification Blocked:"):
            answer = f"Clinical Response Verification Blocked: {blocked_reason}"
    else:
        answer += _build_references_section(validation_result)

    return answer, validation_result, elapsed


def _resolve_hybrid_retriever(
    db_path: str,
    disable_embeddings: bool,
    embed_runtime: str,
):
    """Auto-load local EmbeddingGemma 2 index when clinref_embeddings.db exists."""
    if disable_embeddings:
        return None
    emb_path = Path(db_path) / "clinref_embeddings.db"
    if not emb_path.exists():
        return None
    try:
        from clinref.embeddings.hybrid import LocalHybridRetriever

        retriever = LocalHybridRetriever(emb_path, runtime=embed_runtime)
        if not retriever.is_ready:
            print(
                f"Warning: local embeddings unavailable ({retriever.disabled_reason}); "
                "falling back to lexical retrieval.",
                file=sys.stderr,
            )
            return None
        st = retriever.status
        print(
            f"[Embeddings] loaded {emb_path.name} in {retriever.load_ms / 1000.0:.2f}s "
            f"(runtime={embed_runtime}, tier={st.effective_tier}, topics={st.topic_count}, "
            f"sections={st.section_count}, tables={st.table_count}, calcs={st.calc_count}, "
            f"ui_only_kind4={st.ui_media_count})"
        )
        return retriever
    except Exception as exc:
        print(
            f"Warning: failed to initialize local embeddings ({exc}); falling back to lexical retrieval.",
            file=sys.stderr,
        )
        return None


def _create_runtime_session(
    provider: str,
    model: Optional[str],
    db_path: str,
    system_prompt: str,
    disable_embeddings: bool = False,
    embed_runtime: str = "litert",
    thinking_level: Optional[str] = None,
    min_call_interval: float = 0.0,
    max_evidence_chars: int = DEFAULT_MAX_EVIDENCE_CHARS,
):
    """Initialize DB tools, LLM, optional local embeddings, and planned agent graph."""
    db = ClinRefDatabase(db_dir=Path(db_path))
    tools = init_tools(db)
    api_key = resolve_api_key(provider)
    eff_thinking = thinking_level if thinking_level and thinking_level.lower() != "none" else None
    llm = create_llm(provider, model, api_key, thinking_level=eff_thinking)
    llm_planner = (
        create_llm(
            provider,
            model,
            api_key,
            thinking_level=eff_thinking,
            timeout=90.0,
        )
        if provider == "google"
        else llm
    )

    from clinref.agent.orchestrator import create_clinical_agent
    from clinref.agent.planner import RatePacer
    from clinref.agent.token_tracker import TokenTracker

    token_tracker = TokenTracker()
    pacer = RatePacer(min_call_interval) if min_call_interval > 0 else None
    hybrid_retriever = _resolve_hybrid_retriever(
        db_path, disable_embeddings=disable_embeddings, embed_runtime=embed_runtime
    )
    agent = create_clinical_agent(
        llm=llm,
        tools=tools,
        system_prompt=system_prompt,
        callbacks=[token_tracker],
        llm_tool_free=llm,
        hybrid_retriever=hybrid_retriever,
        llm_planner=llm_planner,
        rate_pacer=pacer,
        max_evidence_chars=max_evidence_chars,
    )
    return db, agent, token_tracker, hybrid_retriever


def run_interactive(
    provider: str,
    model: str,
    db_path: str,
    disable_embeddings: bool = False,
    embed_runtime: str = "litert",
    thinking_level: Optional[str] = None,
    min_call_interval: float = 0.0,
    max_evidence_chars: int = DEFAULT_MAX_EVIDENCE_CHARS,
):
    """Run interactive chat loop."""
    patient_profile = collect_patient_profile()
    system_prompt = build_system_prompt(patient_context=extract_patient_context(patient_profile))
    db, agent, token_tracker, hybrid_retriever = _create_runtime_session(
        provider,
        model,
        db_path,
        system_prompt,
        disable_embeddings=disable_embeddings,
        embed_runtime=embed_runtime,
        thinking_level=thinking_level,
        min_call_interval=min_call_interval,
        max_evidence_chars=max_evidence_chars,
    )

    print(f"ClinRef Prototype — Provider: {provider}, Model: {model or 'default'}")
    print("Type your clinical question, or 'quit' to exit.\n")

    conversation_history = []
    while True:
        try:
            user_input = input("You: ").strip()
        except (EOFError, KeyboardInterrupt):
            print("\nGoodbye.")
            break
        if not user_input or user_input.lower() in ("quit", "exit", "q"):
            print("Goodbye.")
            break

        from langchain_core.messages import AIMessage, HumanMessage, SystemMessage
        turn_context = TurnContext(
            patient_profile=PatientProfile(**patient_profile) if patient_profile else None
        ).model_dump()
        initial_state = {
            "messages": (
                [SystemMessage(content=system_prompt)]
                + list(conversation_history)
                + [HumanMessage(content=user_input)]
            ),
            "system_prompt": system_prompt,
            "turn_context": turn_context,
            "user_question": user_input,
            "validation_result": None,
            "telemetry": {},
        }
        print()
        answer, _, elapsed = _stream_agent_turn(agent, initial_state, token_tracker)
        print(f"\nClinRef: {answer}\n")
        token_tracker.print_summary(elapsed_seconds=elapsed)
        conversation_history.append(HumanMessage(content=user_input))
        conversation_history.append(AIMessage(content=answer))

    if hybrid_retriever is not None:
        hybrid_retriever.close()
    db.close()


def run_single_query(
    query: str,
    provider: str,
    model: str,
    db_path: str,
    patient_profile: Optional[dict] = None,
    disable_embeddings: bool = False,
    embed_runtime: str = "litert",
    thinking_level: Optional[str] = None,
    min_call_interval: float = 0.0,
    max_evidence_chars: int = DEFAULT_MAX_EVIDENCE_CHARS,
):
    """Run a single query and print the result with structured step logs."""
    if patient_profile is None and sys.stdin.isatty():
        patient_profile = collect_patient_profile()
    system_prompt = build_system_prompt(patient_context=extract_patient_context(patient_profile))
    db, agent, token_tracker, hybrid_retriever = _create_runtime_session(
        provider,
        model,
        db_path,
        system_prompt,
        disable_embeddings=disable_embeddings,
        embed_runtime=embed_runtime,
        thinking_level=thinking_level,
        min_call_interval=min_call_interval,
        max_evidence_chars=max_evidence_chars,
    )

    from clinref.agent.orchestrator import create_initial_state
    initial_state = create_initial_state(query, system_prompt, patient_profile=patient_profile)

    print(f"Query: {query}")
    print(
        f"Config: provider={provider} | model={model or 'default'} | "
        f"thinking={thinking_level or 'default'} | "
        f"min_interval={min_call_interval}s | "
        f"embeddings={f'on({embed_runtime})' if hybrid_retriever is not None else 'off'}\n"
    )
    answer, _, elapsed = _stream_agent_turn(agent, initial_state, token_tracker)
    print(f"\n{answer}")
    token_tracker.print_summary(elapsed_seconds=elapsed)
    if hybrid_retriever is not None:
        hybrid_retriever.close()
    db.close()


def run_tests(db_path: str):
    """Run basic tests against the database."""
    print("Running database tests...\n")
    db = ClinRefDatabase(db_dir=Path(db_path))

    # Test 1: Search
    print("Test 1: Search for 'atrial fibrillation'")
    search_results = db.search_topics("atrial fibrillation")
    print(f"  Found {len(search_results)} results")
    for r in search_results[:3]:
        print(f"  - [{r['id']}] {r['title']}")
    assert len(search_results) > 0, "Search returned no results"
    print("  PASS\n")

    # Test 2: Suggestions
    print("Test 2: Suggestions for 'anticoagulation'")
    results = db.get_suggestions("anticoagulation")
    print(f"  Found {len(results)} suggestions")
    for r in results[:3]:
        print(f"  - {r}")
    assert len(results) > 0, "Suggestions returned no results"
    print("  PASS\n")

    # Test 3: Topic asset
    if search_results:
        topic_id = search_results[0]["id"]
        print(f"Test 3: Load topic asset for {topic_id}")
        asset = db.get_topic_asset(topic_id)
        if asset:
            title = db.get_topic_title(topic_id)
            print(f"  Title: {title}")
            outline = db.get_topic_outline(topic_id)
            if outline:
                sections = extract_outline_sections(outline)
                print(f"  Sections: {len(sections)}")
                for s in sections[:3]:
                    print(f"    - [{s['id']}] {s['title']}")
            print("  PASS\n")
        else:
            print(f"  SKIP — asset not found for {topic_id}\n")

    # Test 4: Evidence context tracking
    print("Test 4: Evidence context tracking")
    ctx = TurnContext(answer="The dose is 5 mg.")
    assert not ctx.has_evidence
    print("  Zero evidence context: PASS")

    ctx2 = TurnContext(
        tool_calls=[ToolCallRecord(
            tool_name="search_topics",
            arguments={"query": "test"},
            result="[]",
            success=True,
        )]
    )
    assert not ctx2.has_evidence
    print("  Search-only turn lacks section evidence: PASS")

    print("\nAll tests passed!")
    db.close()


def main():
    parser = argparse.ArgumentParser(description="ClinRef Python Prototype")
    parser.add_argument("--provider", default="openai", help="LLM provider (openai, anthropic, google, mistral, ollama, openrouter, nvidia, agy)")
    parser.add_argument("--model", default=None, help="Model name override")
    parser.add_argument("--query", default=None, help="Single query mode")
    parser.add_argument("--test", action="store_true", help="Run test suite")
    from clinref.paths import PROJECT_ROOT

    parser.add_argument("--db-path", default=str(PROJECT_ROOT), help="Path to database directory")
    parser.add_argument(
        "--disable-embeddings",
        action="store_true",
        help="Disable local EmbeddingGemma 2 hybrid retrieval even if clinref_embeddings.db exists",
    )
    parser.add_argument(
        "--embed-runtime",
        choices=["litert", "onnx"],
        default="litert",
        help="Local query embedding runtime for clinref_embeddings.db (default: litert)",
    )
    parser.add_argument(
        "--thinking-level",
        choices=["none", "minimal", "low", "medium", "high"],
        default="none",
        help="Optional thinking override (Gemini thinking_level / NVIDIA reasoning_effort; default: none/provider default)",
    )
    parser.add_argument(
        "--min-call-interval",
        type=float,
        default=0.0,
        help="Minimum seconds between LLM API calls (e.g. 13.0 to respect Google 5 RPM limit)",
    )
    parser.add_argument(
        "--max-evidence-chars",
        type=int,
        default=DEFAULT_MAX_EVIDENCE_CHARS,
        help="Character budget for Stage 2 <retrieved_evidence> (water-filled fairly when exceeded)",
    )
    args = parser.parse_args()

    if args.test:
        run_tests(args.db_path)
    elif args.query:
        run_single_query(
            args.query,
            args.provider,
            args.model,
            args.db_path,
            disable_embeddings=args.disable_embeddings,
            embed_runtime=args.embed_runtime,
            thinking_level=args.thinking_level,
            min_call_interval=args.min_call_interval,
            max_evidence_chars=args.max_evidence_chars,
        )
    else:
        run_interactive(
            args.provider,
            args.model,
            args.db_path,
            disable_embeddings=args.disable_embeddings,
            embed_runtime=args.embed_runtime,
            thinking_level=args.thinking_level,
            min_call_interval=args.min_call_interval,
            max_evidence_chars=args.max_evidence_chars,
        )


if __name__ == "__main__":
    main()
