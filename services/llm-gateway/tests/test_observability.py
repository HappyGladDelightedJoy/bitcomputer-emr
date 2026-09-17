"""관측(OpenTelemetry) 스위치와 로그·스팬 금지 목록 계약 - llm-gateway.

- 스위치는 OTEL_EXPORTER_OTLP_ENDPOINT 하나다. 비어 있거나 OTEL_SDK_DISABLED=true 면
  아무것도 설정하지 않는다 - 계측 로그 형식이 지금과 같다.
- 켜져 있으면 로그는 한 줄 JSON 이고, trace_id·span_id 는 스팬 안에서만 붙는다.
- 상류 호출은 llm.upstream 스팬 하나로 남기고, 실패는 예외 타입만 싣는다.
  계측 레코드는 서버 스팬 속성으로 옮기되 failureDetail(상류 본문)은 옮기지 않는다.
- JSON 로그 설정은 루트 로거를 건드리지 않는다(app/main.py _configure_logging 과 같은 이유).
- app/observability.py 는 네 서비스 사본과 본문이 같아야 한다.

memory_tracing 픽스처는 tests/conftest.py 에 있다.
"""
from __future__ import annotations

import hashlib
import io
import json
import logging
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx
from fastapi.testclient import TestClient
from opentelemetry import propagate, trace

import app.main as main
import app.providers as providers_module
from app import observability
from factories import make_settings

PARENT_TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
PARENT_TRACEPARENT = f"00-{PARENT_TRACE_ID}-b7ad6b7169203331-01"
JSON_LOGGERS = ("llm-gateway", "uvicorn", "uvicorn.access")


def _record(message, level=logging.INFO, exc_info=None):
    return logging.getLogger("llm-gateway.test").makeRecord(
        "llm-gateway.test", level, __file__, 1, message, (), exc_info
    )


# ── 공통: 스위치 ────────────────────────────────────────────────


def test_disabled_without_endpoint(monkeypatch):
    monkeypatch.delenv("OTEL_EXPORTER_OTLP_ENDPOINT", raising=False)
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    configured = observability._state["configured"]

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="llm-gateway") is False
    assert observability._state["configured"] is configured


def test_blank_endpoint_is_disabled(monkeypatch):
    monkeypatch.delenv("OTEL_SDK_DISABLED", raising=False)
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "  ")

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="llm-gateway") is False


def test_sdk_disabled_wins_over_endpoint(monkeypatch):
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:4317")
    monkeypatch.setenv("OTEL_SDK_DISABLED", "true")

    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="llm-gateway") is False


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
    provider = observability.build_tracer_provider("llm-gateway", span_exporter=InMemorySpanExporter())
    try:
        assert provider.resource.attributes["service.name"] == "llm-gateway"
        assert provider.resource.attributes["deployment.environment"] == "prod"
    finally:
        provider.shutdown()

    monkeypatch.setenv("OTEL_SERVICE_NAME", "from-env")
    provider = observability.build_tracer_provider("llm-gateway", span_exporter=InMemorySpanExporter())
    try:
        assert provider.resource.attributes["service.name"] == "from-env"
    finally:
        provider.shutdown()


# ── 공통: JSON 로그 ─────────────────────────────────────────────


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
    secret = "-".join(["prompt", "text", "sentinel"])
    try:
        raise RuntimeError(secret)
    except RuntimeError:
        out = observability.JsonLogFormatter().format(
            _record("upstream call failed", logging.ERROR, sys.exc_info())
        )

    assert secret not in out
    line = json.loads(out)
    assert line["error.type"] == "RuntimeError"
    assert "error.stack" in line


def test_diagnostic_provider_code_only_accepts_closed_list():
    # SAFE_PROVIDER_CODES 는 닫힌 목록이다 - "<아무거나>Exception" 정규식으로 통과시키지 않는다.
    forged = observability._Diagnostic(
        "UPSTREAM_FAILED", None, {"provider_code": "SyntheticSecretException"}
    )
    assert "provider_code" not in forged.fields

    real = observability._Diagnostic(
        "UPSTREAM_FAILED", None, {"provider_code": "ThrottlingException"}
    )
    assert real.fields["provider_code"] == "ThrottlingException"


# ── 공통: 로그 위생(install_log_hygiene) ──────────────────────────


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


# ── llm-gateway: 상류 스팬과 계측 레코드 속성 ─────────────────────


def test_upstream_span_marks_failure_type_without_secrets(memory_tracing, monkeypatch, caplog):
    # factories 의 api_key 가 'super-secret-key' 다. 상류가 그 키를 본문에 되돌려 줘도
    # 스팬에는 실리지 않아야 한다(상류 본문은 failureDetail 로만 간다).
    settings = make_settings()
    monkeypatch.setattr(main, "SETTINGS", settings)
    monkeypatch.setattr(main, "PROVIDER", providers_module.resolve_provider(settings))

    def handler(_request):
        return httpx.Response(401, text="bad key super-secret-key")

    monkeypatch.setattr(
        main,
        "make_upstream_client",
        lambda **_kwargs: httpx.AsyncClient(transport=httpx.MockTransport(handler)),
    )

    with TestClient(main.app) as client:
        response = client.post("/v1/chat/completions", json={"model": "m", "messages": []})
    assert response.status_code == 502
    record = next(r for r in caplog.records if r.name == "llm-gateway" and hasattr(r, "_emr_diagnostic"))
    safe = json.loads(observability.JsonLogFormatter().format(record))["diagnostic"]
    assert safe["code"] == "UPSTREAM_AUTH_FAILED"
    assert safe["http_status"] == 401
    assert safe["attempt"] == 1
    assert "super-secret-key" not in json.dumps(safe)

    spans = memory_tracing.get_finished_spans()
    upstream = [span for span in spans if span.name == "llm.upstream"]
    assert len(upstream) == 1
    span = upstream[0]
    assert span.kind == trace.SpanKind.CLIENT
    assert span.status.status_code == trace.StatusCode.ERROR
    assert span.status.description == "UpstreamError"
    assert span.attributes["error.type"] == "UpstreamError"
    assert span.attributes["server.address"] == "upstream.test"

    dumped = json.dumps(
        [
            {
                "attributes": dict(s.attributes),
                "events": [dict(e.attributes) for e in s.events],
                "status": s.status.description,
            }
            for s in spans
        ],
        ensure_ascii=False,
    )
    assert "super-secret-key" not in dumped
    assert "bad key" not in dumped


def test_record_attributes_exclude_failure_detail(memory_tracing):
    with observability.start_span("server"):
        main._log_record(
            settings=main.SETTINGS,
            model="m",
            caller="c",
            usage=main.RawUsage(),
            latency_ms=1,
            attempts=1,
            outcome="failed",
            param_notes=[],
            execution=main.facts_for(main.PROVIDER, None),
            upstream_status=None,
            failure_detail="upstream returned 400: prompt text",
        )

    attrs = dict(memory_tracing.get_finished_spans()[0].attributes)
    assert attrs["llm.outcome"] == "failed"
    assert attrs["llm.caller"] == "c"
    assert attrs["gen_ai.request.model"] == "m"
    assert "prompt text" not in json.dumps(attrs, ensure_ascii=False)
    # 옮기는 키는 표에 적은 것뿐이다. failureDetail·authMode·latencyMs 는 없다.
    assert set(attrs) <= set(main._SPAN_ATTRIBUTE_KEYS.values())


def test_json_logging_setup_leaves_root_untouched():
    root = logging.getLogger()
    root_handlers = list(root.handlers)
    root_level = root.level
    root_formatters = [(h, h.formatter) for h in root.handlers]
    saved = [(h, h.formatter) for name in JSON_LOGGERS for h in logging.getLogger(name).handlers]
    try:
        observability.install_json_logging(JSON_LOGGERS)

        assert root.handlers == root_handlers
        assert root.level == root_level
        assert all(h.formatter is formatter for h, formatter in root_formatters)
        assert not logging.getLogger("httpx").isEnabledFor(logging.INFO)
        gateway = logging.getLogger("llm-gateway")
        assert any(isinstance(h.formatter, observability.JsonLogFormatter) for h in gateway.handlers)
    finally:
        # 다른 테스트가 보는 계측 줄 형식(평문 JSON 한 줄)을 되돌린다.
        for handler, formatter in saved:
            handler.setFormatter(formatter)


def test_diagnostic_without_any_handler_never_reaches_last_resort_with_the_message(monkeypatch):
    # 핸들러가 없는 로거는 logging.lastResort 로 떨어진다. 그 핸들러는 원문 traceback 을
    # 찍으므로 exc_info 를 넘기면 예외 메시지가 stderr 로 샌다. 진단 JSON 만 나가야 한다.
    root = logging.getLogger()
    saved = root.handlers[:]
    root.handlers = []
    captured = io.StringIO()
    monkeypatch.setattr(sys, "stderr", captured)
    try:
        log = logging.getLogger("probe.no_handlers")
        log.handlers = []
        log.propagate = True
        try:
            raise RuntimeError("PATIENT_SECRET_NAME")
        except RuntimeError as exc:
            observability.diagnostic(log, "JOB_FAILED", level=logging.ERROR, exception=exc,
                                     stage="run", dependency="application")
    finally:
        root.handlers = saved
    out = captured.getvalue()
    assert "PATIENT_SECRET_NAME" not in out
    assert '"code": "JOB_FAILED"' in out


def test_diagnostic_with_a_handler_carries_exc_info_for_the_top_level_error_fields():
    log = logging.getLogger("probe.with_handler")
    records = []

    class Keep(logging.Handler):
        def emit(self, record):
            records.append(record)

    log.addHandler(Keep())
    log.propagate = False
    try:
        try:
            raise RuntimeError("PATIENT_SECRET_NAME")
        except RuntimeError as exc:
            observability.diagnostic(log, "JOB_FAILED", level=logging.ERROR, exception=exc,
                                     stage="run", dependency="application")
    finally:
        log.handlers = []
    assert records and records[0].exc_info[0] is RuntimeError
    line = json.loads(observability.JsonLogFormatter().format(records[0]))
    assert line["error.type"] == "RuntimeError"
    assert "PATIENT_SECRET_NAME" not in line["error.stack"]
    assert line["diagnostic"]["code"] == "JOB_FAILED"


def test_a_plain_log_with_an_exception_is_promoted_to_exception_code():
    try:
        raise ValueError("PATIENT_SECRET_NAME")
    except ValueError as exc:
        detail = observability._Diagnostic("APP_LOG", exc, {})
        unknown = observability._Diagnostic("NOT_A_REGISTERED_CODE", exc, {})
    assert detail.fields["code"] == "EXCEPTION"
    assert unknown.fields["code"] == "EXCEPTION"
    assert observability._Diagnostic("APP_LOG", None, {}).fields["code"] == "APP_LOG"

