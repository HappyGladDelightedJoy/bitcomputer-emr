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
    """스위치가 없으면 SDK·gRPC 를 import 하지 않는다. 로그 포매터는 스위치와 무관하게
    install_log_hygiene 이 PlainLogFormatter 로 바꾼다(예외 메시지 억제)."""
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
        "formatters": ["PlainLogFormatter"],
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
    assert set(outside) == {"timestamp", "level", "logger", "message", "diagnostic"}
    assert outside["message"] == "job done"
    assert outside["level"] == "INFO"
    assert outside["logger"] == "validation_agent"
    assert re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z", outside["timestamp"])

    with observability.start_span("job") as span:
        inside = json.loads(formatter.format(record))
    assert set(inside) == {"timestamp", "level", "logger", "message", "trace_id", "span_id", "diagnostic"}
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


def test_plain_formatter_drops_exception_message():
    secret = "-".join(["SECRET", "PATIENT"])
    try:
        raise ValueError(secret)
    except ValueError:
        record = logging.LogRecord(
            "validation_agent", logging.ERROR, __file__, 1, "실패", (), sys.exc_info()
        )
    text = observability.PlainLogFormatter().format(record)
    assert secret not in text
    assert "ValueError" in text
    assert "test_plain_formatter_drops_exception_message" in text


def test_job_failed_keeps_top_level_error_type_and_stack(caplog):
    # diagnostic() 이 exception 을 exc_info 로도 넘기지 않으면 record.exc_info 가 비어
    # JsonLogFormatter 의 최상위 error.type/error.stack 이 만들어지지 않는다(회귀).
    secret = "-".join(["SYNTHETIC", "PATIENT", "NAME"])
    try:
        raise ValueError(secret)
    except ValueError as exc:
        with caplog.at_level(logging.ERROR):
            observability.diagnostic(logging.getLogger("validation_agent"), "JOB_FAILED",
                                     level=logging.ERROR, exception=exc,
                                     job_id="32443676-5a17-4a42-9a4f-559ceba972d3",
                                     stage="run", dependency="application")
    record = caplog.records[-1]
    actual = json.loads(observability.JsonLogFormatter().format(record))
    assert actual["diagnostic"]["code"] == "JOB_FAILED"
    assert actual["error.type"] == "ValueError"
    assert "error.stack" in actual
    assert "test_job_failed_keeps_top_level_error_type_and_stack" in actual["error.stack"]
    assert secret not in json.dumps(actual)

    plain = observability.PlainLogFormatter().format(record)
    assert secret not in plain
    assert "ValueError" in plain


def test_access_log_filter_scrubs_query_and_ids():
    record = logging.LogRecord(
        "uvicorn.access", logging.INFO, __file__, 1,
        '%s - "%s %s HTTP/%s" %d',
        ("127.0.0.1:1234", "GET", "/api/patients/123/histories/45?x=1", "1.1", 200),
        None,
    )
    assert observability.AccessLogHygieneFilter().filter(record) is True
    assert record.args[2] == "/api/patients/{id}/histories/{id}"
    assert record.args[0] == "127.0.0.1:1234"
    assert record.args[3] == "1.1"
    assert record.args[4] == 200

    plain = logging.LogRecord(
        "uvicorn.access", logging.INFO, __file__, 1, "%s %s %s %s", ("a", "b", "c", "d"), None
    )
    before = plain.args
    assert observability.AccessLogHygieneFilter().filter(plain) is True
    assert plain.args == before


def test_install_log_hygiene_preserves_uvicorn_formatters(capsys):
    """uvicorn CLI 기본 로깅(dictConfig(uvicorn.config.LOGGING_CONFIG)) 위에
    install_log_hygiene 을 걸어도 DefaultFormatter/AccessFormatter 가 formatMessage 에서
    채우는 levelprefix/client_addr/request_line 필드가 없어서 나는 'Logging error' 가
    없어야 하고, exc_info 의 원본 예외 메시지가 stderr 로 새면 안 된다.
    """
    import copy
    import io
    import logging.config

    import uvicorn.config

    logging.config.dictConfig(copy.deepcopy(uvicorn.config.LOGGING_CONFIG))
    try:
        observability.install_log_hygiene(("uvicorn", "uvicorn.access"))

        access_logger = logging.getLogger("uvicorn.access")
        access_stream = io.StringIO()
        for handler in access_logger.handlers:
            handler.stream = access_stream
        access_logger.info(
            '%s - "%s %s HTTP/%s" %d',
            "127.0.0.1:1234", "GET", "/api/patients/123/histories/45?x=1", "1.1", 200,
        )

        error_logger = logging.getLogger("uvicorn.error")
        error_stream = io.StringIO()
        for handler in logging.getLogger("uvicorn").handlers:
            handler.stream = error_stream
        secret = "-".join(["SECRET", "PATIENT", "999"])
        try:
            raise ValueError(secret)
        except ValueError:
            error_logger.error("failed", exc_info=True)

        captured = capsys.readouterr()
        access_out = access_stream.getvalue()
        error_out = error_stream.getvalue()

        assert "Logging error" not in captured.err
        assert "Logging error" not in access_out
        assert "Logging error" not in error_out
        assert access_out.count("\n") == 1
        assert "/api/patients/{id}/histories/{id}" in access_out
        assert error_out.count("ERROR:") == 1
        assert "ValueError" in error_out
        assert secret not in error_out
        assert secret not in captured.err
    finally:
        for name in ("uvicorn", "uvicorn.access", "uvicorn.error"):
            logger = logging.getLogger(name)
            logger.handlers.clear()
            logger.filters.clear()
            logger.propagate = True
            logger.setLevel(logging.NOTSET)


def test_log_hygiene_is_idempotent():
    logger_name = "test.observability.hygiene.idempotent"
    logger = logging.getLogger(logger_name)
    handler = logging.StreamHandler()
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.addHandler(handler)
    try:
        observability.install_log_hygiene((logger_name,))
        first = logger.handlers[0].formatter
        assert isinstance(first, observability.PlainLogFormatter)

        observability.install_log_hygiene((logger_name,))
        assert logger.handlers[0].formatter is first

        access_logger = logging.getLogger("uvicorn.access")
        filters = [f for f in access_logger.filters if isinstance(f, observability.AccessLogHygieneFilter)]
        assert len(filters) == 1
    finally:
        logger.removeHandler(handler)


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
