"""워커 예산이 게이트웨이·NLI 타임아웃을 실제로 자르는지 검증한다.

RabbitMQ 워커는 브로커 close 문턱(2 x heartbeat = 120s) 안에 끝나야 한다.
run_certificate_generation 이 예산을 받으면 그 안의 HTTP 타임아웃이 예산 잔여로
잘려야 한다 - 안 잘리면 예산은 장식이다.
"""
from __future__ import annotations

import httpx
import pytest

import certificate_api as ca
from certificate_api import CertificateGenerateRequest

_REAL_HTTPX_CLIENT = httpx.Client


def _req() -> CertificateGenerateRequest:
    return CertificateGenerateRequest(
        history_id=1, certificate_type="GENERAL", patient_name="홍길동", patient_age=30,
        patient_gender="M", entry_date="2026-09-04", symptom_detail="기침",
        diagnosis_kind="최종 진단", purpose="", diseases=[], diagnoses=[],
    )


def _capture_timeouts(monkeypatch, seen: list[float], body: str = "소견"):
    def _factory(*args, **kwargs):
        seen.append(float(kwargs.get("timeout")))
        kwargs["transport"] = httpx.MockTransport(lambda r: httpx.Response(
            200, json={"choices": [{"message": {"content": body}}]}))
        return _REAL_HTTPX_CLIENT(*args, **kwargs)
    monkeypatch.setattr(ca.httpx, "Client", _factory)


def test_budget_caps_gateway_timeout(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "180")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    out = ca.run_certificate_generation(_req(), budget_seconds=50)

    assert out.llmStatus == "real"
    assert seen and seen[0] <= 50


def test_without_budget_uses_env_timeout(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "180")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    ca.run_certificate_generation(_req())

    assert seen[0] == 180.0


def test_exhausted_budget_fails_before_calling_gateway(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    with pytest.raises(RuntimeError, match="budget_exhausted"):
        ca.run_certificate_generation(_req(), budget_seconds=0)
    assert seen == []


def test_stub_provider_ignores_budget(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "stub")
    out = ca.run_certificate_generation(_req(), budget_seconds=0.001)
    assert out.llmStatus == "stub"
    assert out.medicalCertificate


def test_unparsable_env_timeout_falls_back_and_warns(monkeypatch, caplog):
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://gw/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "abc")
    seen: list[float] = []
    _capture_timeouts(monkeypatch, seen)

    with caplog.at_level("WARNING"):
        out = ca.run_certificate_generation(_req(), budget_seconds=50)

    assert out.llmStatus == "real"
    # 180(fallback) 과 예산 50 중 작은 값이 실제로 쓰인다
    assert seen and seen[0] <= 50
    assert any("LLM_GATEWAY_TIMEOUT_SECONDS" in record.message for record in caplog.records)
