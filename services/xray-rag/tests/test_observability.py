"""관측(OpenTelemetry) 스위치와 로그·스팬 금지 목록 계약 - xray-rag(xraygraph).

- 스위치는 OTEL_EXPORTER_OTLP_ENDPOINT 하나다. 비어 있거나 OTEL_SDK_DISABLED=true 면
  아무것도 설정하지 않고 FastAPI 앱도 계측하지 않는다 - 로그 형식이 지금과 같다.
- 켜져 있으면 로그는 한 줄 JSON 이고, trace_id·span_id 는 스팬 안에서만 붙는다.
- 예외는 타입과 프레임만 남기고 메시지는 싣지 않는다(환자 이름·모델 원문이 섞일 수 있다).
- app/observability.py 는 네 서비스 사본과 본문이 같아야 한다.

memory_tracing 픽스처는 이 파일 안에 둔다(xray-rag 에는 conftest 가 없다).
전역 trace.set_tracer_provider 는 부르지 않는다. 한 번만 설정되는 전역이라 다른 테스트와
순서 의존이 생긴다. 대신 observability._state 에 provider 를 넣는다.
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest
from opentelemetry import propagate

from app import observability

PARENT_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
PARENT_TRACEPARENT = f"00-{PARENT_TRACE_ID}-b7ad6b7169203331-01"


@pytest.fixture
def memory_tracing(monkeypatch):
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import SimpleSpanProcessor
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    monkeypatch.setitem(observability._state, "provider", provider)
    monkeypatch.setitem(observability._state, "configured", True)
    yield exporter
    provider.shutdown()


def _record(message, level=logging.INFO, exc_info=None):
    return logging.getLogger("xraygraph.test").makeRecord(
        "xraygraph.test", level, __file__, 1, message, (), exc_info
    )


def test_disabled_without_endpoint(monkeypatch):
    monkeypatch.delenv("OTEL_EXPORTER_OTLP_ENDPOINT", raising=False)
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    configured = observability._state["configured"]

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="xraygraph") is False
    assert observability._state["configured"] is configured


def test_blank_endpoint_is_disabled(monkeypatch):
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "  ")

    assert observability.otel_enabled() is False


def test_sdk_disabled_wins_over_endpoint(monkeypatch):
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4317")
    monkeypatch.setenv("OTEL_SDK_DISABLED", "true")

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="xraygraph") is False


def test_inject_is_none_while_tracing_inactive(monkeypatch):
    monkeypatch.setitem(observability._state, "provider", None)
    monkeypatch.setitem(observability._state, "configured", False)
    parent = observability.extract_amqp_context(
        SimpleNamespace(headers={"traceparent": PARENT_TRACEPARENT.encode()})
    )

    with observability.tracer().start_as_current_span("job", context=parent):
        # NoOp 트레이서도 원격 부모를 그대로 전파한다. 그래서 inject 가 직접 막아야 한다.
        carrier = {}
        propagate.inject(carrier)
        assert PARENT_TRACE_ID in carrier.get("traceparent", "")
        assert observability.inject_amqp_headers() is None


def test_service_name_env_wins_and_fallback(monkeypatch):
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    monkeypatch.delenv("OTEL_SERVICE_NAME", raising=False)
    monkeypatch.setenv("OTEL_RESOURCE_ATTRIBUTES", "deployment.environment=prod")
    provider = observability.build_tracer_provider("xraygraph", span_exporter=InMemorySpanExporter())
    try:
        assert provider.resource.attributes["service.name"] == "xraygraph"
        assert provider.resource.attributes["deployment.environment"] == "prod"
    finally:
        provider.shutdown()

    monkeypatch.setenv("OTEL_SERVICE_NAME", "from-env")
    provider = observability.build_tracer_provider("xraygraph", span_exporter=InMemorySpanExporter())
    try:
        assert provider.resource.attributes["service.name"] == "from-env"
    finally:
        provider.shutdown()


def test_json_log_keys_inside_and_outside_span(memory_tracing):
    formatter = observability.JsonLogFormatter()

    outside = json.loads(formatter.format(_record("outside")))
    assert set(outside) == {"timestamp", "level", "logger", "message", "diagnostic"}
    assert outside["timestamp"].endswith("Z")

    with observability.start_span("job"):
        inside = json.loads(formatter.format(_record("inside")))
    assert set(inside) == {"timestamp", "level", "logger", "message", "trace_id", "span_id", "diagnostic"}

    span = memory_tracing.get_finished_spans()[0]
    assert inside["trace_id"] == format(span.context.trace_id, "032x")
    assert inside["span_id"] == format(span.context.span_id, "016x")


def test_json_message_object_is_merged():
    line = json.loads(observability.JsonLogFormatter().format(_record('{"outcome": "success"}')))

    assert line["outcome"] == "success"
    assert "message" not in line


def test_exception_message_never_logged():
    # 소스 줄이 error.stack 에 찍히므로 비밀 문자열은 리터럴이 아니라 조립해서 쓴다.
    secret = "-".join(["patient", "name", "sentinel"])
    try:
        raise RuntimeError(secret)
    except RuntimeError:
        out = observability.JsonLogFormatter().format(
            _record("inference failed", logging.ERROR, sys.exc_info())
        )

    assert secret not in out
    line = json.loads(out)
    assert line["error.type"] == "RuntimeError"
    assert "error.stack" in line


def test_plain_formatter_drops_exception_message():
    secret = "-".join(["SECRET", "PATIENT"])
    try:
        raise ValueError(secret)
    except ValueError:
        text = observability.PlainLogFormatter().format(
            _record("실패", logging.ERROR, sys.exc_info())
        )
    assert secret not in text
    assert "ValueError" in text
    assert "test_plain_formatter_drops_exception_message" in text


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


def test_observability_copy_matches_siblings():
    services = Path(__file__).resolve().parents[2]
    copies = [
        services / "validation-agent" / "app" / "observability.py",
        services / "prescription" / "observability.py",
        services / "llm-gateway" / "app" / "observability.py",
        services / "xray-rag" / "app" / "observability.py",
    ]
    for path in copies:
        assert path.is_file(), path

    def body_hash(path):
        text = path.read_text(encoding="utf-8").replace("\r\n", "\n")
        start = text.index('"""')
        end = text.index('"""', start + 3) + 3
        return hashlib.sha256(text[end:].encode("utf-8")).hexdigest()

    assert len({body_hash(path) for path in copies}) == 1


def test_app_not_instrumented_when_disabled(monkeypatch):
    monkeypatch.delenv("OTEL_EXPORTER_OTLP_ENDPOINT", raising=False)
    # app.main 은 import 시점에 ARANGO_PASSWORD 를 요구한다(test_smoke 와 같은 더미 값).
    os.environ.setdefault("ARANGO_PASSWORD", "test-only-not-used")

    from app.main import app

    assert getattr(app, "_is_instrumented_by_opentelemetry", False) is False
