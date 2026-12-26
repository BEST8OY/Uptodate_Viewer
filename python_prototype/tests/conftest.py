"""Shared pytest configuration and markers for ClinRef Python tests."""

from __future__ import annotations

import pytest

from clinref.paths import PROJECT_ROOT


def pytest_configure(config: pytest.Config) -> None:
    config.addinivalue_line("markers", "integration: requires root SQLite databases")
    config.addinivalue_line("markers", "e2e: runs full end-to-end agent scenarios")


@pytest.fixture(scope="session")
def project_root():
    return PROJECT_ROOT
