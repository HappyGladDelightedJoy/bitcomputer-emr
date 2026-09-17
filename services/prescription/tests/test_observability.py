"""관측 배선(observability.py)과 진단서 스팬의 계약.

꺼져 있을 때 아무것도 바뀌지 않는다는 것, 켜져 있어도 로그·스팬에 환자 식별값과
예외 메시지가 실리지 않는다는 것을 고정한다.
"""
from __future__ import annotations

import hashlib
import json
import logging
import os
import subprocess
import sys
from pathlib import Path

import pytest
from opentelemetry import context as otel_context
from opentelemetry import propagate, trace

import observability

TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
TRACEPARENT = f"00-{TRACE_ID}-b7ad6b7169203331-01"
_OTEL_ENV = ("OTEL_EXPORTER_OTLP_ENDPOINT", "OTEL_SDK_DISABLED", "OTEL_SERVICE_NAME", "OTEL_RESOURCE_ATTRIBUTES")


@pytest.fixture
def clean_otel_env(monkeypatch):
    for name in _OTEL_ENV:
        monkeypatch.delenv(name, raising=False)


def _record(msg, args=(), exc_info=None, level=logging.INFO):
    return logging.LogRecord("svc", level, __file__, 1, msg, args, exc_info)


# --- 스위치 -------------------------------------------------------------------


def test_disabled_without_endpoint(clean_otel_env):
    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="prescription-api") is False
    assert observability.tracing_active() is False

    # 같은 프로세스의 다른 테스트가 SDK 를 이미 import 했을 수 있어 새 인터프리터로 본다.
    env = {k: v for k, v in os.environ.items() if k not in _OTEL_ENV}
    code = (
        "import sys, observability\n"
        "assert observability.setup_observability(default_service_name='x') is False\n"
        "loaded = sorted(m for m in sys.modules if m.startswith(('opentelemetry.sdk', 'opentelemetry.exporter', 'grpc')))\n"
        "print(loaded)\n"
    )
    result = subprocess.run(
        [sys.executable, "-c", code],
        cwd=Path(observability.__file__).resolve().parent,
        env=env,
        capture_output=True,
        text=True,
        check=True,
    )
    assert result.stdout.strip() == "[]"


def test_blank_endpoint_is_disabled(clean_otel_env, monkeypatch):
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "   ")
    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="prescription-api") is False


def test_sdk_disabled_wins_over_endpoint(clean_otel_env, monkeypatch):
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://10.0.10.5:4317")
    monkeypatch.setenv("OTEL_SDK_DISABLED", "true")
    assert observability.otel_enabled() is False
    assert observability.setup_observability(default_service_name="prescription-api") is False


def test_inject_is_none_while_tracing_inactive(clean_otel_env):
    # NoOp 트레이서도 원격 부모를 전파한다. 꺼져 있으면 결과 메시지 headers 가 None 이어야 한다.
    token = otel_context.attach(propagate.extract({"traceparent": TRACEPARENT}))
    try:
        assert observability.tracing_active() is False
        assert observability.inject_amqp_headers() is None
    finally:
        otel_context.detach(token)


def test_service_name_env_wins_and_fallback(clean_otel_env, monkeypatch):
    from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

    monkeypatch.setenv("OTEL_RESOURCE_ATTRIBUTES", "deployment.environment=prod")
    fallback = observability.build_tracer_provider("prescription-api", span_exporter=InMemorySpanExporter())
    try:
        assert fallback.resource.attributes["service.name"] == "prescription-api"
        assert fallback.resource.attributes["deployment.environment"] == "prod"
    finally:
        fallback.shutdown()

    monkeypatch.setenv("OTEL_SERVICE_NAME", "certificate-api")
    named = observability.build_tracer_provider("prescription-api", span_exporter=InMemorySpanExporter())
    try:
        assert named.resource.attributes["service.name"] == "certificate-api"
        assert named.resource.attributes["deployment.environment"] == "prod"
    finally:
        named.shutdown()


# --- JSON 로그 ----------------------------------------------------------------


def test_json_log_keys_inside_and_outside_span(memory_tracing):
    formatter = observability.JsonLogFormatter()
    outside = json.loads(formatter.format(_record("hello %s", ("x",))))
    assert set(outside) == {"timestamp", "level", "logger", "message", "diagnostic"}
    assert outside["message"] == "hello x"
    assert outside["timestamp"].endswith("Z")

    with observability.start_span("t") as span:
        inside = json.loads(formatter.format(_record("hello %s", ("x",))))
        ctx = span.get_span_context()
    assert set(inside) == {"timestamp", "level", "logger", "message", "trace_id", "span_id", "diagnostic"}
    assert inside["trace_id"] == format(ctx.trace_id, "032x")
    assert inside["span_id"] == format(ctx.span_id, "016x")


def test_json_message_object_is_merged():
    out = json.loads(observability.JsonLogFormatter().format(_record('{"event": "llm_call", "attempts": 2}')))
    assert out["event"] == "llm_call" and out["attempts"] == 2
    assert "message" not in out
    assert {"timestamp", "level", "logger"} <= set(out)


def test_exception_message_never_logged(memory_tracing):
    secret = "홍" + "길동"
    try:
        raise ValueError(f"환자 {secret} 소견")
    except ValueError:
        record = _record("failed", exc_info=sys.exc_info(), level=logging.ERROR)
    text = observability.JsonLogFormatter().format(record)
    out = json.loads(text)
    assert secret not in text
    assert out["error.type"] == "ValueError"
    assert "error.stack" in out

    with pytest.raises(ValueError):
        with observability.start_span("boom"):
            raise ValueError(f"환자 {secret} 소견")
    (span,) = memory_tracing.get_finished_spans()
    assert span.status.description == "ValueError"
    dump = json.dumps(
        [dict(span.attributes), [dict(e.attributes) for e in span.events]], ensure_ascii=False
    )
    assert secret not in dump


# --- 로그 위생 (install_log_hygiene) ---------------------------------------------


def test_plain_formatter_drops_exception_message():
    secret = "-".join(["SECRET", "PATIENT"])
    try:
        raise ValueError(secret)
    except ValueError:
        record = _record("실패", exc_info=sys.exc_info(), level=logging.ERROR)
    text = observability.PlainLogFormatter().format(record)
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


# --- 진단서 스팬 ----------------------------------------------------------------


def test_certificate_generation_spans_carry_no_patient_data(memory_tracing, monkeypatch):
    import certificate_api as ca

    monkeypatch.setenv("LLM_PROVIDER", "stub")
    req = ca.CertificateGenerateRequest(
        history_id=42, patient_name="홍길동", symptom_detail="기침", certificate_type="GENERAL"
    )
    ca.run_certificate_generation(req)

    spans = {s.name: s for s in memory_tracing.get_finished_spans()}
    generate = dict(spans["certificate.generate"].attributes)
    verify = dict(spans["certificate.verify"].attributes)
    assert generate["emr.job.stage"] == "llm_generate"
    assert generate["llm.status"] == "stub"
    assert generate["certificate.type"] == "GENERAL"
    assert verify["emr.job.stage"] == "verify"
    assert verify["verification.status"]

    dump = json.dumps(
        [[dict(s.attributes), [dict(e.attributes) for e in s.events]] for s in spans.values()],
        ensure_ascii=False,
    )
    assert "홍길동" not in dump
    assert "기침" not in dump


def test_certificate_type_attr_closes_value_space():
    import certificate_api as ca

    assert ca._certificate_type_attr("GENERAL") == "GENERAL"
    assert ca._certificate_type_attr("MILITARY") == "MILITARY"
    assert ca._certificate_type_attr("ABC") == "OTHER"
    assert ca._certificate_type_attr(None) == "OTHER"


# --- 사본 ---------------------------------------------------------------------


def test_observability_copy_matches_siblings():
    services = Path(__file__).resolve().parents[2]
    copies = [
        services / "validation-agent" / "app" / "observability.py",
        services / "prescription" / "observability.py",
        services / "llm-gateway" / "app" / "observability.py",
        services / "xray-rag" / "app" / "observability.py",
    ]
    assert all(p.is_file() for p in copies), [str(p) for p in copies if not p.is_file()]

    def body_hash(path: Path) -> str:
        text = path.read_text(encoding="utf-8").replace("\r\n", "\n")
        start = text.index('"""')
        end = text.index('"""', start + 3) + 3
        return hashlib.sha256(text[end:].encode("utf-8")).hexdigest()

    assert len({body_hash(p) for p in copies}) == 1
