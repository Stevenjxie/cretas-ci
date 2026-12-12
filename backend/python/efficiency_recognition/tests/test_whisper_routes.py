"""Sprint 6 W2-C-2 — whisper_routes smoke tests.

Validates:
- /api/efficiency/whisper-transcribe accepts well-formed request
- Reports unavailable backends without returning a transcript
- Empty audio_url returns success=false with message
- X-Internal-Secret enforcement, failing closed when no secret is configured (B696)
"""
from __future__ import annotations

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from efficiency_recognition.api.whisper_routes import router as whisper_router


TEST_SECRET = "test-internal-secret"


@pytest.fixture()
def client(monkeypatch: pytest.MonkeyPatch) -> TestClient:
    monkeypatch.setattr("efficiency_recognition.api.whisper_routes.INTERNAL_SECRET", TEST_SECRET)
    app = FastAPI()
    # Mirror main.py prefix
    app.include_router(whisper_router, prefix="/api/efficiency")
    return TestClient(app, headers={"X-Internal-Secret": TEST_SECRET})


@pytest.mark.parametrize("backend", ["stub", "aliyun", "openai", "unknown"])
def test_unavailable_backend_does_not_report_a_transcript(
    client: TestClient, monkeypatch: pytest.MonkeyPatch, backend: str
) -> None:
    monkeypatch.setattr("efficiency_recognition.api.whisper_routes.WHISPER_BACKEND", backend)
    response = client.post(
        "/api/efficiency/whisper-transcribe",
        json={
            "audio_url": "https://cretas-media.example.com/F006/audio/test.mp3",
            "factory_id": "F006",
            "call_record_id": 42,
            "language": "zh",
        },
    )
    assert response.status_code == 200
    body = response.json()
    assert body["success"] is False
    assert body["data"] is None
    assert body["message"] == "未转写"


def test_transcribe_empty_url_returns_failure(client: TestClient) -> None:
    response = client.post(
        "/api/efficiency/whisper-transcribe",
        json={
            "audio_url": "   ",  # blank URL
            "factory_id": "F006",
            "call_record_id": 1,
            "language": "zh",
        },
    )
    # Endpoint returns 200 OK with success=false (degraded response, mirror Java contract)
    assert response.status_code == 200
    body = response.json()
    assert body["success"] is False
    assert "audio_url" in body["message"]


def test_transcribe_missing_audio_url_returns_422(client: TestClient) -> None:
    # audio_url is required by pydantic schema
    response = client.post(
        "/api/efficiency/whisper-transcribe",
        json={"factory_id": "F006"},
    )
    assert response.status_code == 422


def test_internal_secret_header_check_when_configured(
    monkeypatch: pytest.MonkeyPatch, client: TestClient
) -> None:
    # Set the secret in module so the check kicks in
    monkeypatch.setattr(
        "efficiency_recognition.api.whisper_routes.INTERNAL_SECRET",
        "expected-secret-xyz",
    )

    # Without header → 401
    response_no_header = client.post(
        "/api/efficiency/whisper-transcribe",
        json={"audio_url": "https://example.com/test.mp3"},
    )
    assert response_no_header.status_code == 401

    # With wrong header → 401
    response_wrong = client.post(
        "/api/efficiency/whisper-transcribe",
        headers={"X-Internal-Secret": "wrong-value"},
        json={"audio_url": "https://example.com/test.mp3"},
    )
    assert response_wrong.status_code == 401

    # With correct header → 200
    response_ok = client.post(
        "/api/efficiency/whisper-transcribe",
        headers={"X-Internal-Secret": "expected-secret-xyz"},
        json={"audio_url": "https://example.com/test.mp3"},
    )
    assert response_ok.status_code == 200


def test_unconfigured_secret_fails_closed(monkeypatch: pytest.MonkeyPatch) -> None:
    """B696: an empty secret used to mean "no check"; now nobody gets in."""
    monkeypatch.setattr("efficiency_recognition.api.whisper_routes.INTERNAL_SECRET", "")
    app = FastAPI()
    app.include_router(whisper_router, prefix="/api/efficiency")
    bare = TestClient(app)
    for headers in ({}, {"X-Internal-Secret": ""}, {"X-Internal-Secret": "anything"}):
        response = bare.post(
            "/api/efficiency/whisper-transcribe",
            headers=headers,
            json={"audio_url": "https://example.com/test.mp3"},
        )
        assert response.status_code == 401, headers


def test_secret_comes_from_internal_api_secret_like_java(monkeypatch: pytest.MonkeyPatch) -> None:
    """Java sends cretas.python.internal-secret = INTERNAL_API_SECRET; production
    sets only that variable, so the route must read it."""
    import importlib

    import efficiency_recognition.api.whisper_routes as routes

    original = routes.INTERNAL_SECRET
    monkeypatch.setenv("INTERNAL_API_SECRET", "java-side-secret")
    monkeypatch.delenv("CRETAS_INTERNAL_SECRET", raising=False)
    try:
        reloaded = importlib.reload(routes)
        assert reloaded.INTERNAL_SECRET == "java-side-secret"
    finally:
        monkeypatch.delenv("INTERNAL_API_SECRET", raising=False)
        importlib.reload(routes)
        monkeypatch.setattr(routes, "INTERNAL_SECRET", original)
