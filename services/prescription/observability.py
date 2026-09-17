"""관측(OpenTelemetry) 배선 - prescription 사본(prescription-api·certificate-api 공용).

켜는 스위치는 OTEL_EXPORTER_OTLP_ENDPOINT 하나다. 비어 있거나 OTEL_SDK_DISABLED=true 면
아무것도 설정하지 않고 SDK·gRPC 도 import 하지 않는다 - 로그 형식과 AMQP 메시지 속성이
지금과 같다.

서비스마다 Docker 빌드 컨텍스트가 따로라 공유 패키지 대신 같은 모듈을 사본으로 둔다.
이 docstring 바로 다음부터 파일 끝까지의 본문이 네 사본에서 같아야 한다
(`tests/test_observability.py::test_observability_copy_matches_siblings`).
docstring 은 첫 줄만 사본마다 다르다.
- services/validation-agent/app/observability.py
- services/prescription/observability.py
- services/llm-gateway/app/observability.py
- services/xray-rag/app/observability.py
"""
from __future__ import annotations

import json
import logging
import copy
import os
import re
import traceback
from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Any, Dict, Iterable, Iterator, Mapping, Optional

from opentelemetry import context as otel_context
from opentelemetry import propagate, trace
from opentelemetry.trace import SpanKind, Status, StatusCode

TRACER_NAME = "bitcomputer"
EXCLUDED_URLS = "health,favicon.ico"
DEFAULT_JSON_LOGGERS = ("", "uvicorn", "uvicorn.access")
# baggage 는 옮기지 않는다. 트레이스를 잇는 데 필요한 두 헤더만 메시지에 싣는다.
TRACE_HEADERS = ("traceparent", "tracestate")
_KINDS = {
    "internal": SpanKind.INTERNAL,
    "server": SpanKind.SERVER,
    "client": SpanKind.CLIENT,
    "producer": SpanKind.PRODUCER,
    "consumer": SpanKind.CONSUMER,
}

_state: Dict[str, Any] = {"configured": False, "provider": None}

# 원문 메시지/예외와 별개인 외부 전송 계약. 자유 텍스트를 여기에 옮기지 않는다.
DIAGNOSTIC_SCHEMA = "emr.diagnostic.v1"
DIAGNOSTIC_CODES = frozenset({
    "APP_LOG", "EXCEPTION", "JOB_FAILED", "JOB_COMPLETED", "JOB_STARTED",
    "MQ_PAYLOAD_INVALID", "MQ_CONNECTION_RETRY", "MQ_PUBLISH_FAILED",
    "UPSTREAM_FAILED", "UPSTREAM_TIMEOUT", "UPSTREAM_CONNECTION_FAILED",
    "UPSTREAM_RATE_LIMITED", "UPSTREAM_AUTH_FAILED", "CONFIGURATION_FAILED",
})
_TOKEN = re.compile(r"[A-Za-z_$][A-Za-z0-9_.$<>-]{0,199}")
_FILE = re.compile(r"[A-Za-z0-9_.-]{1,120}\.(?:py|java|js|ts)")
_JOB_ID = re.compile(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

# 제공자 본문/메시지 대신 공개된 오류 타입만 보존한다. llm-gateway 의
# app/upstream.py 가 실제로 상류에서 받는 닫힌 목록과 같다 - upstream.py 는
# 이 집합을 그대로 참조한다(SAFE_PROVIDER_ERRORS 별칭). 임의의 error.code 도
# 보내지 않는다.
SAFE_PROVIDER_CODES = frozenset({
    "AccessDeniedException", "InternalServerException", "ModelErrorException",
    "ModelNotReadyException", "ModelTimeoutException", "ResourceNotFoundException",
    "ServiceQuotaExceededException", "ServiceUnavailableException", "ThrottlingException",
    "ValidationException",
})


def _safe_name(value: str, pattern=_TOKEN) -> str:
    return value if pattern.fullmatch(value or "") else "unknown"


def safe_exception(exc: BaseException) -> Dict[str, Any]:
    """메시지, locals, 소스 줄, 절대 경로 없이 타입·프레임·cause만 보존한다."""
    lines = []
    seen = set()
    current = exc
    while current is not None and id(current) not in seen and len(seen) < 8:
        seen.add(id(current))
        if len(seen) > 1:
            lines.append("Caused by:")
        lines.append("Traceback (most recent call last):")
        for frame, lineno in list(traceback.walk_tb(current.__traceback__))[-16:]:
            # format_tb/extract_tb 는 소스 줄까지 읽어 문자열 리터럴을 유출할 수 있다.
            filename = _safe_name(frame.f_code.co_filename.replace("\\", "/").rsplit("/", 1)[-1], _FILE)
            function = _safe_name(frame.f_code.co_name)
            lines.append(f'  File "{filename}", line {lineno}, in {function}')
        lines.append(_safe_name(type(current).__name__))
        current = current.__cause__ or (None if current.__suppress_context__ else current.__context__)
    return {"error_type": _safe_name(type(exc).__name__), "stack": "\n".join(lines)[:8192]}


class _Diagnostic:
    def __init__(self, code: str, exception: Optional[BaseException], context: Mapping[str, Any]):
        self.fields: Dict[str, Any] = {"code": code if code in DIAGNOSTIC_CODES else "APP_LOG"}
        if exception is not None:
            self.fields.update(safe_exception(exception))
            # 예외를 실은 일반 로그는 EXCEPTION 이다. _record_diagnostic 의 승격 규칙과 같아야
            # 메시지 본문의 JSON 과 레코드 속성의 code 가 어긋나지 않는다.
            if self.fields["code"] == "APP_LOG":
                self.fields["code"] = "EXCEPTION"
        enums = {
            "stage": {"parse", "run", "publish", "connect", "consume_result", "save", "startup", "upstream"},
            "dependency": {"mq", "rds", "redis", "storage", "llm", "arango", "application"},
        }
        for key, allowed in enums.items():
            if isinstance(context.get(key), str) and context[key] in allowed:
                self.fields[key] = context[key]
        # 제공자 코드는 SAFE_PROVIDER_CODES 닫힌 목록으로만 통과시킨다. 아무
        # *Exception 이나 받는 정규식이 아니다 - 임의 extra/JSON도 여기 오지 않는다.
        provider_code = context.get("provider_code")
        if isinstance(provider_code, str) and provider_code in SAFE_PROVIDER_CODES:
            self.fields["provider_code"] = provider_code
        job_id = context.get("job_id")
        if isinstance(job_id, str) and _JOB_ID.fullmatch(job_id):
            self.fields["job_id"] = job_id.lower()
        for key in ("attempt", "retry_count", "retry_delay_ms", "elapsed_ms", "http_status"):
            value = context.get(key)
            if (type(value) is int or (key == "elapsed_ms" and type(value) is float)) and 0 <= value <= 1e9:
                if key != "http_status" or 100 <= value <= 599:
                    self.fields[key] = value


def diagnostic(logger: logging.Logger, code: str, *, level: int = logging.INFO,
               exception: Optional[BaseException] = None, **context: Any) -> None:
    detail = _Diagnostic(code, exception, context)
    # exception 을 exc_info 로도 넘긴다 - 안 넘기면 record.exc_info 가 비어 JsonLogFormatter 의
    # 최상위 error.type/error.stack 이 만들어지지 않는다. 단, 핸들러가 하나도 없는 로거는
    # logging.lastResort 가 원문 traceback(예외 메시지 포함)을 stderr 로 찍으므로 그때는 넘기지
    # 않는다. 안전한 진단 JSON 은 메시지 본문에 이미 있다.
    carries = exception is not None and logger.hasHandlers()
    exc_info = (type(exception), exception, exception.__traceback__) if carries else None
    # SDK가 꺼진 평문 로그에서도 안전한 타입/단계/작업 ID를 잃지 않는다.
    logger.log(level, "EMR %s", json.dumps(detail.fields, ensure_ascii=False),
               extra={"_emr_diagnostic": detail}, exc_info=exc_info, stacklevel=2)


def diagnostic_extra(code: str, *, exception: Optional[BaseException] = None, **context: Any) -> Dict[str, Any]:
    """기존 계측 로그 한 건에 진단 계약을 붙인다. 로그 수/레벨은 바꾸지 않는다."""
    return {"_emr_diagnostic": _Diagnostic(code, exception, context)}


def _record_diagnostic(record: logging.LogRecord) -> Dict[str, Any]:
    detail = getattr(record, "_emr_diagnostic", None)
    fields = dict(detail.fields) if isinstance(detail, _Diagnostic) else {"code": "APP_LOG"}
    if record.exc_info and isinstance(record.exc_info[1], BaseException):
        fields.update(safe_exception(record.exc_info[1]))
        fields.setdefault("code", "EXCEPTION")
        if fields["code"] == "APP_LOG":
            fields["code"] = "EXCEPTION"
    fields.update({
        "schema": DIAGNOSTIC_SCHEMA,
        "code_file": _safe_name(record.pathname.replace("\\", "/").rsplit("/", 1)[-1], _FILE),
        "code_function": _safe_name(record.funcName),
        "code_line": max(0, record.lineno),
    })
    return fields


def otel_enabled() -> bool:
    if (os.environ.get("OTEL_SDK_DISABLED") or "").strip().lower() == "true":
        return False
    return bool((os.environ.get("OTEL_EXPORTER_OTLP_ENDPOINT") or "").strip())


def tracing_active() -> bool:
    return bool(_state["configured"])


def build_tracer_provider(default_service_name: str, span_exporter: Any = None) -> Any:
    # 꺼져 있을 때 SDK·gRPC 를 import 하지 않도록 함수 안에서 불러온다.
    from opentelemetry.sdk.resources import SERVICE_NAME, Resource
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    # Resource.create() 가 OTEL_SERVICE_NAME·OTEL_RESOURCE_ATTRIBUTES 를 읽는다.
    # 차트가 이름을 주지 않은 경우(compose 등)에만 서비스 기본 이름을 쓴다.
    resource = Resource.create()
    if str(resource.attributes.get(SERVICE_NAME, "")).startswith("unknown_service"):
        resource = resource.merge(Resource({SERVICE_NAME: default_service_name}))
    provider = TracerProvider(resource=resource)
    if span_exporter is None:
        from opentelemetry.exporter.otlp.proto.grpc.trace_exporter import OTLPSpanExporter

        span_exporter = OTLPSpanExporter()
    provider.add_span_processor(BatchSpanProcessor(span_exporter))
    return provider


class JsonLogFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        message: Optional[str] = record.getMessage()
        out: Dict[str, Any] = {}
        # 이미 JSON 객체 한 줄을 찍는 로거(llm-gateway 계측)는 키를 최상위로 합쳐
        # 한 줄 JSON 형식을 유지한다.
        if message and message.startswith("{"):
            try:
                parsed = json.loads(message)
            except ValueError:
                parsed = None
            if isinstance(parsed, dict):
                out.update(parsed)
                message = None
        out["timestamp"] = (
            datetime.fromtimestamp(record.created, tz=timezone.utc)
            .isoformat(timespec="milliseconds")
            .replace("+00:00", "Z")
        )
        out["level"] = record.levelname
        out["logger"] = record.name
        # 메시지가 JSON이어도 그 안의 diagnostic 객체는 신뢰하지 않는다.
        out["diagnostic"] = _record_diagnostic(record)
        if message is not None:
            out["message"] = message
        span_context = trace.get_current_span().get_span_context()
        if span_context.is_valid:
            out["trace_id"] = format(span_context.trace_id, "032x")
            out["span_id"] = format(span_context.span_id, "016x")
        if record.exc_info and record.exc_info[0] is not None:
            # 예외 메시지는 싣지 않는다(mark_error 주석). 타입과 프레임만 남긴다.
            out["error.type"] = record.exc_info[0].__name__
            out["error.stack"] = out["diagnostic"]["stack"]
        return json.dumps(out, ensure_ascii=False)


# OTel 이 꺼져 있으면 기존 핸들러는 logging.Formatter 그대로라, exc_info 를 실은 로그의
# 마지막 줄에 "TypeName: 메시지" 가 그대로 찍힌다. formatException 만 override 해서
# JsonLogFormatter 의 error.type/error.stack 과 같은 원칙(타입 이름 + 프레임, 메시지 없음)을
# 적용한다.
#
# fmt 문자열만 뽑아 새 logging.Formatter(fmt=...) 로 재생성하지 않는다 - uvicorn 의
# DefaultFormatter/AccessFormatter 는 formatMessage 를 오버라이드해서 record 사본에
# levelprefix/client_addr/request_line 같은 필드를 얹은 뒤 자기 자신의 _style 로 포맷한다.
# fmt 문자열("%(levelprefix)s ...")만 가져와 순정 logging.Formatter 를 새로 만들면 그
# 필드들을 아무도 채워주지 않아 ValueError('Formatting field not found in record: ...')
# 가 나고(실측), exc_info 가 실린 레코드에서는 Handler.handleError 가 원래 예외까지
# 그 traceback 에 실어 stderr 로 흘린다 - 메시지를 빼려던 조치가 되레 새는 경로다.
# 그래서 기존 포매터 인스턴스를 inner 로 감싸 formatMessage/formatTime/usesTime 을
# 그대로 위임하고, formatException 만 바꾼다.
class PlainLogFormatter(logging.Formatter):
    def __init__(
        self,
        inner: Optional[logging.Formatter] = None,
        fmt: Optional[str] = None,
        datefmt: Optional[str] = None,
        style: str = "%",
    ) -> None:
        super().__init__(fmt=fmt, datefmt=datefmt, style=style)
        self._inner = inner

    def format(self, record: logging.LogRecord) -> str:
        safe_record = copy.copy(record)
        # 다른 핸들러가 캐시한 원문 예외도 재사용하지 않는다.
        safe_record.exc_text = None
        safe_record.stack_info = None
        return super().format(safe_record)

    def usesTime(self) -> bool:
        if self._inner is not None:
            return self._inner.usesTime()
        return super().usesTime()

    def formatTime(self, record: logging.LogRecord, datefmt: Optional[str] = None) -> str:
        if self._inner is not None:
            return self._inner.formatTime(record, datefmt)
        return super().formatTime(record, datefmt)

    def formatMessage(self, record: logging.LogRecord) -> str:
        if self._inner is not None:
            return self._inner.formatMessage(record)
        return super().formatMessage(record)

    def formatException(self, ei) -> str:
        return safe_exception(ei[1])["stack"] if isinstance(ei[1], BaseException) else "Exception"


# uvicorn 의 access 레코드는 args = (client_addr, method, full_path, http_version, status_code)
# 5-튜플이다. full_path 에 쿼리스트링과 patientId/historyId 같은 숫자·UUID 식별자가
# 그대로 실려 나간다. 레코드는 버리지 않는다 - 항상 True 를 돌려준다.
_UUID_RE = re.compile(
    r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)


def scrub_path(path: str) -> str:
    path = path.split("?", 1)[0]
    segments = path.split("/")
    scrubbed = ["{id}" if seg.isdigit() or _UUID_RE.match(seg) else seg for seg in segments]
    return "/".join(scrubbed)


class AccessLogHygieneFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        args = record.args
        if isinstance(args, tuple) and len(args) == 5:
            client_addr, method, full_path, http_version, status_code = args
            record.args = (client_addr, method, scrub_path(full_path), http_version, status_code)
        return True


# opentelemetry-instrumentation-logging 은 쓰지 않는다. LoggingInstrumentor 가 루트 로거에
# OTel LoggingHandler 를 붙여 서비스의 logging.basicConfig 를 무력화하고 stdout 로그가
# 사라진다(0.65b0 실측). 그래서 기존 핸들러의 포매터만 바꾸고, trace_id·span_id 는
# JsonLogFormatter 가 현재 스팬에서 직접 읽는다. 레벨이나 핸들러는 더하지 않는다.
def install_json_logging(logger_names: Iterable[str]) -> None:
    formatter = JsonLogFormatter()
    for name in logger_names:
        for handler in logging.getLogger(name or None).handlers:
            handler.setFormatter(formatter)


# node Collector 를 켜기 전에도(OTel 이 꺼져 있어도) 적용해야 하는 로그 위생 조치 둘:
# (a) 기존 핸들러 포매터를 PlainLogFormatter 로 바꿔 예외 메시지를 뺀다 - OTel 이 켜지면
#     뒤이어 install_json_logging 이 JsonLogFormatter 로 덮어써 결과는 지금과 같다.
# (b) uvicorn.access 로거에 AccessLogHygieneFilter 를 달아 요청 경로의 쿼리·식별자를 지운다.
# 두 번 불러도 안전하다 - 이미 PlainLogFormatter/JsonLogFormatter 면 다시 감싸지 않고,
# 필터도 같은 클래스 인스턴스가 이미 있으면 새로 달지 않는다.
def install_log_hygiene(logger_names: Iterable[str] = DEFAULT_JSON_LOGGERS) -> None:
    for name in logger_names:
        for handler in logging.getLogger(name or None).handlers:
            existing = handler.formatter
            if isinstance(existing, (PlainLogFormatter, JsonLogFormatter)):
                continue
            handler.setFormatter(PlainLogFormatter(inner=existing))
    access_logger = logging.getLogger("uvicorn.access")
    if not any(isinstance(f, AccessLogHygieneFilter) for f in access_logger.filters):
        access_logger.addFilter(AccessLogHygieneFilter())


# opentelemetry-instrument CLI 대신 코드로 켠다. 차트와 compose 가 command 를 덮어써서
# Dockerfile CMD 에 감싼 래퍼를 거치지 않기 때문이다. 앱 import 시점에 부르면 command 와
# 상관없이 동작한다.
def setup_observability(
    app: Any = None,
    *,
    default_service_name: str,
    instrument_httpx: bool = True,
    json_loggers: Iterable[str] = DEFAULT_JSON_LOGGERS,
) -> bool:
    # OTel 스위치와 무관하게 늘 적용한다 - node Collector 를 켜기 전에도 stdout 로그가
    # 예외 메시지나 요청 경로의 식별자를 실어 나르면 안 된다.
    install_log_hygiene(json_loggers)
    if not otel_enabled():
        return False
    if not _state["configured"]:
        provider = build_tracer_provider(default_service_name)
        trace.set_tracer_provider(provider)
        if instrument_httpx:
            from opentelemetry.instrumentation.httpx import HTTPXClientInstrumentor

            HTTPXClientInstrumentor().instrument(tracer_provider=provider)
        install_json_logging(json_loggers)
        _state["provider"] = provider
        _state["configured"] = True
    if app is not None and not getattr(app, "_is_instrumented_by_opentelemetry", False):
        from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

        # exclude_spans 가 없으면 asgi 내부 'http send' 스팬이 요청마다 2개씩 생긴다(실측).
        FastAPIInstrumentor.instrument_app(
            app,
            tracer_provider=_state["provider"],
            excluded_urls=EXCLUDED_URLS,
            exclude_spans=["receive", "send"],
        )
    return True


def tracer() -> Any:
    # 테스트가 전역 provider 를 건드리지 않고 provider 를 주입하는 통로다.
    provider = _state["provider"] or trace.get_tracer_provider()
    return provider.get_tracer(TRACER_NAME)


# 예외 메시지는 스팬에도 로그에도 싣지 않는다. pydantic ValidationError 의 input_value 나
# 게이트웨이 오류의 content 에 환자 이름이나 모델 원문이 섞인다. 타입 이름만 남긴다.
def mark_error(span: Any, exc: BaseException) -> None:
    name = type(exc).__name__
    span.set_attribute("error.type", name)
    span.set_status(Status(StatusCode.ERROR, name))


@contextmanager
def start_span(
    name: str,
    *,
    kind: str = "internal",
    parent: Any = None,
    attributes: Optional[Mapping[str, Any]] = None,
) -> Iterator[Any]:
    # record_exception 은 예외 이벤트에 메시지를, set_status_on_exception 은 상태 설명에
    # 'ValueError: <메시지>' 를 싣는다(실측). 둘 다 끄고 mark_error 로 타입만 남긴다.
    with tracer().start_as_current_span(
        name,
        context=parent,
        kind=_KINDS[kind],
        attributes=_clean(attributes),
        record_exception=False,
        set_status_on_exception=False,
    ) as span:
        try:
            yield span
        except BaseException as exc:
            mark_error(span, exc)
            raise


def set_current_span_attributes(attributes: Mapping[str, Any]) -> None:
    trace.get_current_span().set_attributes(_clean(attributes) or {})


def add_current_span_event(name: str, attributes: Mapping[str, Any]) -> None:
    trace.get_current_span().add_event(name, _clean(attributes) or {})


# 워커 모듈이 opentelemetry 를 직접 import 하지 않고 스레드 사이로 컨텍스트를 넘기는 래퍼다.
def current_context() -> Any:
    return otel_context.get_current()


def attach_context(ctx: Any) -> Any:
    return otel_context.attach(ctx)


def detach_context(token: Any) -> None:
    otel_context.detach(token)


def inject_amqp_headers() -> Optional[Dict[str, str]]:
    # NoOp 트레이서도 원격 부모를 전파하므로(실측) 꺼져 있으면 직접 막는다.
    # 그래야 결과 메시지의 headers 가 지금처럼 None 이다.
    if not tracing_active():
        return None
    carrier: Dict[str, str] = {}
    propagate.inject(carrier)
    headers = {k: v for k, v in carrier.items() if k in TRACE_HEADERS}
    return headers or None


def extract_amqp_context(properties: Any) -> Any:
    headers = getattr(properties, "headers", None)
    carrier: Dict[str, str] = {}
    if isinstance(headers, Mapping):
        for key in TRACE_HEADERS:
            value = headers.get(key)
            # pika 는 헤더 문자열을 bytes 로 돌려줄 수 있다.
            if isinstance(value, bytes):
                value = value.decode("utf-8", "replace")
            if isinstance(value, str):
                carrier[key] = value
    return propagate.extract(carrier)


def job_attempt(method: Any, properties: Any) -> int:
    headers = getattr(properties, "headers", None)
    if isinstance(headers, Mapping) and headers.get("x-delivery-count") is not None:
        try:
            return int(headers["x-delivery-count"]) + 1
        except (TypeError, ValueError):
            pass
    return 2 if getattr(method, "redelivered", False) else 1


# job 속성은 Java 쪽과 같은 emr.job.* 이름을 쓴다. 같은 job 을 두 언어가 이어서 다룬다.
@contextmanager
def consume_job_span(job_type: str, queue: str, method: Any, properties: Any) -> Iterator[Any]:
    with start_span(
        f"process {queue}",
        kind="consumer",
        parent=extract_amqp_context(properties),
        attributes={
            "messaging.system": "rabbitmq",
            "messaging.operation.type": "process",
            "messaging.destination.name": queue,
            "emr.job.type": job_type,
            "emr.job.attempt": job_attempt(method, properties),
        },
    ) as span:
        yield span


@contextmanager
def publish_span(queue: str, status: str) -> Iterator[Any]:
    with start_span(
        f"send {queue}",
        kind="producer",
        attributes={
            "messaging.system": "rabbitmq",
            "messaging.operation.type": "send",
            "messaging.destination.name": queue,
            "emr.job.status": status,
        },
    ) as span:
        yield span


def _clean(attributes: Optional[Mapping[str, Any]]) -> Optional[Dict[str, Any]]:
    if attributes is None:
        return None
    return {k: v for k, v in attributes.items() if v is not None and v != ""}
