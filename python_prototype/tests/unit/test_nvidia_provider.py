"""Unit tests for the NVIDIA NIM provider in clinref.cli."""

import pytest
from langchain_openai import ChatOpenAI

from clinref.cli import (
    DEFAULT_MAX_OUTPUT_TOKENS_CLOUD,
    DEFAULT_NVIDIA_BASE_URL,
    DEFAULT_NVIDIA_MODEL,
    create_llm,
    normalize_nvidia_base_url,
    resolve_api_key,
)


@pytest.mark.parametrize(
    ("raw_url", "expected"),
    [
        (None, DEFAULT_NVIDIA_BASE_URL),
        ("", DEFAULT_NVIDIA_BASE_URL),
        ("   ", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com/", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com/v1", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com/v1/", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com/v1/chat/completions", DEFAULT_NVIDIA_BASE_URL),
        ("https://integrate.api.nvidia.com/V1/CHAT/COMPLETIONS/", "https://integrate.api.nvidia.com/V1"),
        ("http://nim-host:8000", "http://nim-host:8000/v1"),
        ("http://nim-host:8000/v1", "http://nim-host:8000/v1"),
        ("http://nim-host:8000/v1/chat/completions", "http://nim-host:8000/v1"),
        ("https://proxy.example.com/api/chat/completions", "https://proxy.example.com/api"),
    ],
)
def test_normalize_nvidia_base_url(raw_url, expected):
    assert normalize_nvidia_base_url(raw_url) == expected


def test_resolve_api_key_nvidia(monkeypatch):
    monkeypatch.delenv("NVIDIA_API_KEY", raising=False)
    assert resolve_api_key("nvidia") is None

    monkeypatch.setenv("NVIDIA_API_KEY", "nvapi-env-key")
    assert resolve_api_key("nvidia") == "nvapi-env-key"
    assert resolve_api_key("nvidia", api_key="nvapi-explicit") == "nvapi-explicit"


def test_create_llm_nvidia_defaults(monkeypatch):
    monkeypatch.delenv("NVIDIA_BASE_URL", raising=False)
    monkeypatch.setenv("NVIDIA_API_KEY", "nvapi-test-key")

    llm = create_llm("nvidia")
    assert isinstance(llm, ChatOpenAI)
    assert llm.model_name == DEFAULT_NVIDIA_MODEL
    assert llm.openai_api_base == DEFAULT_NVIDIA_BASE_URL
    assert llm.max_tokens == DEFAULT_MAX_OUTPUT_TOKENS_CLOUD
    assert llm.request_timeout == 180.0
    assert llm.reasoning_effort is None


def test_create_llm_nvidia_overrides_and_reasoning_effort(monkeypatch):
    monkeypatch.setenv("NVIDIA_BASE_URL", "https://integrate.api.nvidia.com/v1/chat/completions")

    llm = create_llm(
        "nvidia",
        model="moonshotai/kimi-k3.1-pro",
        api_key="nvapi-override",
        max_tokens=4096,
        thinking_level="LOW",
        timeout=60.0,
    )
    assert isinstance(llm, ChatOpenAI)
    assert llm.model_name == "moonshotai/kimi-k3.1-pro"
    assert llm.openai_api_base == DEFAULT_NVIDIA_BASE_URL
    assert llm.max_tokens == 4096
    assert llm.request_timeout == 60.0
    assert llm.reasoning_effort == "low"

    llm_none = create_llm(
        "nvidia",
        model="z-ai/glm-5.3-flash",
        api_key="nvapi-override",
        thinking_level="none",
    )
    assert llm_none.reasoning_effort is None


def test_create_llm_omits_max_tokens_only_where_provider_defaults_are_safe():
    openai_llm = create_llm("openai", api_key="sk-test")
    assert openai_llm.max_tokens is None

    mistral_llm = create_llm("mistral", api_key="mistral-test")
    assert mistral_llm.max_tokens is None

    google_llm = create_llm("google", api_key="google-test")
    assert google_llm.max_output_tokens is None

    ollama_llm = create_llm("ollama")
    assert getattr(ollama_llm, "max_tokens", None) is None
    assert getattr(ollama_llm, "num_predict", None) is None

    anthropic_llm = create_llm("anthropic", api_key="ant-test")
    assert anthropic_llm.max_tokens == DEFAULT_MAX_OUTPUT_TOKENS_CLOUD

    openrouter_llm = create_llm("openrouter", api_key="or-test")
    assert openrouter_llm.max_tokens == DEFAULT_MAX_OUTPUT_TOKENS_CLOUD
