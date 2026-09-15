"""관측 배선(app/observability.py)의 계약.

켜는 스위치는 OTEL_EXPORTER_OTLP_ENDPOINT 하나다. 꺼져 있으면 로그 형식과 AMQP 메시지
속성이 지금과 같아야 하고, 켜져 있어도 환자 데이터(증상·처방·이름)와 예외 메시지는
스팬·로그로 나가지 않아야 한다.
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import re
import subprocess
import sys
import textwrap
from pathlib import Path

import pytest

import app.agent as agent
from app import observability
from app.models import ValidationAgentRequest

SERVICE_ROOT = Path(__file__).resolve().parents[1]
TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
TRACEPARENT = f"00-{TRACE_ID}-b7ad6b7169203331-01"
OTEL_SWITCHES = ("OTEL_EXPORTER_OTLP_ENDPOINT", "OTEL_SDK_DISABLED")


class _Props:
    def __init__(self, headers=None) -> None:
        self.headers = headers


def test_disabled_without_endpoint(monkeypatch):
    """스위치가 없으면 SDK·gRPC 를 import 하지 않고 로그 포매터도 바꾸지 않는다."""
    for name in OTEL_SWITCHES:
        monkeypatch.delenv(name, raising=False)
    assert observability.otel_enabled() is False
    assert observability.tracing_active() is False

    # 같은 프로세스의 다른 테스트가 SDK 를 이미 불러왔을 수 있어 새 프로세스에서 확인한다.
    script = textwrap.dedent(
        """
        import json, logging, sys
        logging.basicConfig()
        from fastapi import FastAPI
        from app import observability
        app = FastAPI()
        enabled = observability.setup_observability(app, default_service_name="validation-agent")
        prefixes = ("opentelemetry.sdk", "opentelemetry.exporter", "opentelemetry.instrumentation", "grpc")
        print(json.dumps({
            "enabled": enabled,
            "configured": observability.tracing_active(),
            "instrumented": getattr(app, "_is_instrumented_by_opentelemetry", False),
            "loaded": sorted(m for m in sys.modules if m.startswith(prefixes)),
            "formatters": [type(h.formatter).__name__ for h in logging.getLogger().handlers],
        }))
        """
    )
    env = {k: v for k, v in os.environ.items() if k not in OTEL_SWITCHES}
    completed = subprocess.run(
        [sys.executable, "-c", script],
        cwd=SERVICE_ROOT, env=env, capture_output=True, text=True, check=True,
    )
    result = json.loads(completed.stdout.strip().splitlines()[-1])

    assert result == {
        "enabled": False,
        "configured": False,
        "instrumented": False,
        "loaded": [],
        "formatters": ["Formatter"],
    }


def test_blank_endpoint_is_disabled(monkeypatch):
    # 차트가 빈 값으로 두는 경우다. 공백만 있어도 꺼진 것으로 본다.
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "   ")

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="validation-agent") is False
    assert observability.tracing_active() is False


def test_sdk_disabled_wins_over_endpoint(monkeypatch):
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4317")
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    assert observability.otel_enabled() is True

    for value in ("true", "TRUE", " True "):
        monkeypatch.setenv("OTEL_SDK_DISABLED", value)
        assert observability.otel_enabled() is False
        assert observability.setup_observability(default_service_name="validation-agent") is False
    assert observability.tracing_active() is False


def test_inject_is_none_while_tracing_inactive():
    """NoOp 트레이서도 원격 부모를 전파한다. 꺼져 있을 때 결과 메시지 headers 가
    None 으로 남으려면 inject 가 직접 막아야 한다."""
    from opentelemetry import propagate

    assert observability.tracing_active() is False
    token = observability.attach_context(observability.extract_amqp_context(_Props({"traceparent": TRACEPARENT})))
    try:
        carrier: dict = {}
        propagate.inject(carrier)
        assert TRACE_ID in carrier.get("traceparent", "")
        assert observability.inject_amqp_headers() is None
    finally:
        observability.detach_context(token)


def test_service_name_env_wins_and_fallback(monkeypatch):
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    monkeypatch.delenv("OTEL_SERVICE_NAME", raising=False)
    monkeypatch.setenv(
        "OTEL_RESOURCE_ATTRIBUTES",
        "deployment.environment=prod,service.version=sha-test,k8s.pod.ip=10.0.10.5",
    )
    fallback = observability.build_tracer_provider("validation-agent", span_exporter=InMemorySpanExporter())
    try:
        attrs = dict(fallback.resource.attributes)
        assert attrs["service.name"] == "validation-agent"
        assert attrs["deployment.environment"] == "prod"
        assert attrs["service.version"] == "sha-test"
        assert attrs["k8s.pod.ip"] == "10.0.10.5"
    finally:
        fallback.shutdown()

    # 차트가 주는 OTEL_SERVICE_NAME 이 서비스 기본 이름보다 앞선다.
    monkeypatch.setenv("OTEL_SERVICE_NAME", "from-chart")
    named = observability.build_tracer_provider("validation-agent", span_exporter=InMemorySpanExporter())
    try:
        attrs = dict(named.resource.attributes)
        assert attrs["service.name"] == "from-chart"
        assert attrs["deployment.environment"] == "prod"
    finally:
        named.shutdown()


def test_json_log_keys_inside_and_outside_span(memory_tracing):
    formatter = observability.JsonLogFormatter()
    record = logging.LogRecord("validation_agent", logging.INFO, __file__, 1, "job %s", ("done",), None)

    outside = json.loads(formatter.format(record))
    assert set(outside) == {"timestamp", "level", "logger", "message"}
    assert outside["message"] == "job done"
    assert outside["level"] == "INFO"
    assert outside["logger"] == "validation_agent"
    assert re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z", outside["timestamp"])

    with observability.start_span("job") as span:
        inside = json.loads(formatter.format(record))
    assert set(inside) == {"timestamp", "level", "logger", "message", "trace_id", "span_id"}
    assert inside["trace_id"] == format(span.get_span_context().trace_id, "032x")
    assert inside["span_id"] == format(span.get_span_context().span_id, "016x")


def test_json_message_object_is_merged():
    formatter = observability.JsonLogFormatter()
    record = logging.LogRecord(
        "llm-gateway", logging.INFO, __file__, 1,
        json.dumps({"provider": "stub", "outcome": "ok"}), (), None,
    )

    out = json.loads(formatter.format(record))
    assert "message" not in out
    assert out["provider"] == "stub"
    assert out["outcome"] == "ok"
    assert {"timestamp", "level", "logger"} <= set(out)

    # '{' 로 시작해도 객체가 아니면 메시지로 그대로 둔다.
    broken = logging.LogRecord("validation_agent", logging.INFO, __file__, 1, "{ 검증 완료", (), None)
    text = formatter.format(broken)
    assert json.loads(text)["message"] == "{ 검증 완료"
    assert "검증 완료" in text


def test_exception_message_never_logged(memory_tracing):
    # 소스 줄에 값이 드러나지 않게 변수로 조립한다. error.stack 에는 소스 줄이 실린다.
    name = "홍" + "길동"
    try:
        raise ValueError(f"input_value={name}")
    except ValueError:
        record = logging.LogRecord("validation_agent", logging.ERROR, __file__, 1, "실행 실패", (), sys.exc_info())

    text = observability.JsonLogFormatter().format(record)
    out = json.loads(text)
    assert name not in text
    assert out["error.type"] == "ValueError"
    assert "test_exception_message_never_logged" in out["error.stack"]

    with pytest.raises(ValueError):
        with observability.start_span("job"):
            raise ValueError(name)
    span = memory_tracing.get_finished_spans()[-1]
    assert span.status.description == "ValueError"
    assert list(span.events) == []
    assert name not in json.dumps(dict(span.attributes), ensure_ascii=False)


def test_pipeline_steps_become_span_events(memory_tracing, monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "stub")

    with observability.start_span("job"):
        agent.run_validation_agent(ValidationAgentRequest(historyId=1, symptoms="기침 가래"))

    span = memory_tracing.get_finished_spans()[-1]
    events = [dict(e.attributes) for e in span.events if e.name == "validation.step"]
    stages = [e["emr.job.stage"] for e in events]
    assert "Prescription Finder" in stages
    assert "Rule-based Finalize" in stages
    assert all(set(e) == {"emr.job.stage", "validation.step.status", "validation.step.source"} for e in events)
    assert "기침" not in json.dumps(events, ensure_ascii=False)


SIBLING_COPIES = (
    "validation-agent/app/observability.py",
    "prescription/observability.py",
    "llm-gateway/app/observability.py",
    "xray-rag/app/observability.py",
)


def _body_after_docstring(path: Path) -> str:
    text = path.read_text(encoding="utf-8").replace("\r\n", "\n")
    start = text.index('"""')
    return text[text.index('"""', start + 3) + 3:]


def test_observability_copy_matches_siblings():
    """서비스마다 빌드 컨텍스트가 따로라 같은 모듈을 사본으로 둔다. 하나만 고치면 서비스끼리
    속성 이름이 어긋난다. services/ 전체가 있어야 통과한다."""
    services = Path(__file__).resolve().parents[2]
    paths = [services / rel for rel in SIBLING_COPIES]

    missing = [str(p) for p in paths if not p.is_file()]
    assert not missing, f"observability.py 사본이 없다: {missing}"
    digests = {hashlib.sha256(_body_after_docstring(p).encode("utf-8")).hexdigest() for p in paths}
    assert len(digests) == 1, "observability.py 사본 본문이 서로 다르다"
