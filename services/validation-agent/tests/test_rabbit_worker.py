"""RabbitMQ 컨슈머의 하트비트 계약 (F-H7).

**재현됨(2026-08-30, 로컬 bit-rabbitmq).** heartbeat 를 60s -> 2s 로 축소하고
동기 콜백 안에서 10초를 블로킹하자:

    [deliver #1] redelivered=False - 콜백 안에서 10s 블로킹 시작
    [deliver #1] basic_ack 실패: StreamLostError: Stream connection lost:
                 ConnectionAbortedError(10053, ...)
    [consume] start_consuming 예외로 종료: StreamLostError
    [verify] ack 되지 않고 큐에 남은 메시지 수 = 1
    [verify] 재전달 플래그 redelivered = True

pika `BlockingConnection` 은 사용자 콜백이 도는 동안 하트비트 프레임을 보내지
않는다. 콜백이 하트비트 주기 두 번을 넘기면 브로커가 연결을 닫고, 이어지는
`basic_ack` 가 실패하며, 예외가 바깥 재접속 루프로 빠져나가고, ack 되지 않은
메시지가 재전달되어 **같은 비싼 작업이 다시 돈다.** `prefetch_count=1` 이므로
뒤에 있는 모든 환자 작업이 그 뒤에서 무기한 대기한다.

대책은 두 겹이다.
1. 무거운 작업을 워커 스레드로 넘기고, 연결 스레드는 `process_data_events` 로
   폴링하며 하트비트를 계속 보낸다(이 파일).
2. `run_validation_agent` 에 전역 예산을 준다(app/deadline.py). 예산 기본값은
   브로커가 연결을 닫는 문턱(2 x heartbeat)보다 작다.

둘 다 필요하다. 1만 있으면 작업이 25분을 돌아도 아무도 멈추지 않고, 2만
있으면 예산 안의 작업도 하트비트를 놓칠 수 있다.
"""
from __future__ import annotations

import json
import logging
import ssl
import threading
import time

import pytest
from opentelemetry import trace

from app import deadline, rabbit_worker


class _FakeConnection:
    """`process_data_events` 호출 횟수와 호출 스레드를 기록하는 대역."""

    def __init__(self) -> None:
        self.pump_calls = 0
        self.pump_threads: list[str] = []

    def process_data_events(self, time_limit=0):
        self.pump_calls += 1
        self.pump_threads.append(threading.current_thread().name)
        time.sleep(min(0.02, time_limit or 0.02))


class _FakeChannel:
    def __init__(self) -> None:
        self.published: list[dict] = []
        self.properties: list = []
        self.acked: list[int] = []
        self.ack_threads: list[str] = []

    def basic_publish(self, exchange, routing_key, body, properties=None):
        self.published.append(json.loads(body.decode("utf-8")))
        self.properties.append(properties)

    def basic_ack(self, delivery_tag):
        self.acked.append(delivery_tag)
        self.ack_threads.append(threading.current_thread().name)


class _Method:
    delivery_tag = 7
    routing_key = "validation.prescription.request"
    redelivered = False


def _body(job_id: str = "job-1") -> bytes:
    return json.dumps({"jobId": job_id, "historyId": 1}).encode("utf-8")


class _Result:
    def __init__(self, payload=None):
        self._payload = payload or {"overallStatus": "PASS", "summary": "s"}

    def model_dump(self):
        return self._payload


def test_heartbeat_pump_runs_while_the_job_is_in_flight():
    """작업이 도는 동안 연결 스레드가 하트비트를 계속 보내야 한다.

    이 폴링을 지우면(=옛 동기 콜백) 브로커가 연결을 닫는다. 위 재현 로그가
    그 결과다.
    """
    connection, channel = _FakeConnection(), _FakeChannel()

    def slow_runner(_request):
        time.sleep(0.4)
        return _Result()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q", runner=slow_runner
    )

    assert connection.pump_calls >= 2, (
        "작업이 도는 동안 하트비트를 한 번도 보내지 않았다 — F-H7 이 그대로 남아 있다"
    )


def test_job_runs_off_the_connection_thread():
    """무거운 작업이 연결 스레드를 붙잡고 있으면 하트비트를 보낼 수 없다."""
    connection, channel = _FakeConnection(), _FakeChannel()
    caller_thread = threading.current_thread().name
    seen = {}

    def runner(_request):
        seen["thread"] = threading.current_thread().name
        time.sleep(0.1)
        return _Result()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q", runner=runner
    )

    assert seen["thread"] != caller_thread


def test_ack_and_publish_happen_on_the_connection_thread():
    """pika `BlockingConnection` 은 스레드 안전하지 않다. ack/publish 를 워커
    스레드에서 하면 프레임이 뒤섞인다."""
    connection, channel = _FakeConnection(), _FakeChannel()
    caller_thread = threading.current_thread().name

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q", runner=lambda _r: _Result()
    )

    assert channel.acked == [7]
    assert channel.ack_threads == [caller_thread]


def test_result_is_published_before_ack():
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body("job-9"), "result.q",
        runner=lambda _r: _Result({"overallStatus": "PASS"}),
    )

    statuses = [m["status"] for m in channel.published]
    assert statuses == ["RUNNING", "DONE"]
    assert channel.published[-1]["jobId"] == "job-9"
    assert channel.acked == [7]


def test_failed_job_is_reported_and_acked():
    """실패해도 ack 한다 — 재시도/DLQ 가 없는 현재 설계의 알려진 한계이며,
    ack 하지 않으면 F-H7 과 같은 무한 재처리가 된다."""
    connection, channel = _FakeConnection(), _FakeChannel()

    def exploding(_request):
        raise RuntimeError("검증 실패")

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q", runner=exploding
    )

    assert [m["status"] for m in channel.published] == ["RUNNING", "FAILED"]
    assert channel.acked == [7]


def test_malformed_body_is_reported_not_crashed():
    """본문 파싱 실패가 콜백 밖으로 나가면 재접속 루프가 돌고 메시지가
    재전달된다 — 같은 본문이 다시 실패하므로 영원히 반복된다."""
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), b"{ not json", "result.q", runner=lambda _r: _Result()
    )

    assert [m["status"] for m in channel.published] == ["FAILED"]
    assert channel.acked == [7]


def test_heartbeat_stays_enabled():
    """heartbeat=0 으로 끄는 것은 즉효이지만 죽은 연결 탐지를 잃는다.

    폴링으로 하트비트를 보내게 됐으므로 끌 이유가 없다 — 끄면 이 테스트가
    실패하고, 그 트레이드오프가 의도된 것인지 다시 묻게 된다.
    """
    params = rabbit_worker._rabbit_params()
    assert params.heartbeat and params.heartbeat > 0


def test_job_budget_default_is_below_the_broker_close_threshold():
    """예산이 2 x heartbeat 를 넘으면, 폴링이 실패했을 때 곧바로 재전달 폭주다."""
    params = rabbit_worker._rabbit_params()
    assert deadline.DEFAULT_BUDGET_SECONDS < 2 * params.heartbeat


@pytest.mark.parametrize("poll", [0.05])
def test_pump_stops_when_the_worker_finishes(poll):
    """작업이 끝난 뒤에도 폴링이 계속되면 다음 메시지를 못 받는다."""
    connection = _FakeConnection()
    done = threading.Event()
    worker = threading.Thread(target=lambda: (time.sleep(0.15), done.set()), daemon=True)
    worker.start()

    rabbit_worker.pump_until_done(connection, worker, poll_seconds=poll)

    assert done.is_set()
    assert not worker.is_alive()


# ── AmazonMQ TLS ────────────────────────────────────────────────────────────
#
# AmazonMQ 는 amqps 5671 만 연다. ssl_options 가 없으면 붙지 못하는데, 그 실패는
# "브로커가 없다" 와 구별되지 않는 연결 오류로만 보인다.

def test_ssl_off_by_default(monkeypatch):
    """기본값은 꺼짐이다.

    켜짐을 기본으로 두면 평문 브로커를 쓰는 로컬 compose 가 조용히 깨진다.
    """
    monkeypatch.delenv("RABBITMQ_SSL_ENABLED", raising=False)
    assert rabbit_worker._rabbit_params().ssl_options is None


def test_ssl_on_when_enabled(monkeypatch):
    monkeypatch.setenv("RABBITMQ_SSL_ENABLED", "true")
    monkeypatch.setenv("RABBITMQ_HOST", "b-xxx.mq.ap-northeast-2.amazonaws.com")

    options = rabbit_worker._rabbit_params().ssl_options

    assert options is not None
    # 호스트명 검증이 성립하려면 server_hostname 이 실제 호스트여야 한다.
    # 비워 두면 인증서 검증이 통과할 수 없다.
    assert options.server_hostname == "b-xxx.mq.ap-northeast-2.amazonaws.com"


def test_ssl_verification_not_disabled(monkeypatch):
    """검증을 끄지 않는다.

    끄면 이 연결이 TLS 인 척만 하게 된다 - 암호화는 되지만 상대가 누구인지
    확인하지 않으므로, 중간자가 있어도 로그에는 정상으로 보인다.
    """
    monkeypatch.setenv("RABBITMQ_SSL_ENABLED", "1")

    context = rabbit_worker._rabbit_params().ssl_options.context

    assert context.check_hostname is True
    assert context.verify_mode == ssl.CERT_REQUIRED


# ── 트레이스 전파 ───────────────────────────────────────────────────────────
#
# Java 가 요청 메시지 헤더에 traceparent 를 싣고, 이 워커가 이어받아 결과 메시지에
# 다시 싣는다. 그래야 Java 결과 소비 스팬이 같은 트레이스에 붙는다.

TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
PARENT_SPAN_ID = "b7ad6b7169203331"
TRACEPARENT = f"00-{TRACE_ID}-{PARENT_SPAN_ID}-01"


class _Props:
    def __init__(self, headers=None) -> None:
        self.headers = headers


def _consumer_span(exporter):
    spans = [s for s in exporter.get_finished_spans() if s.kind == trace.SpanKind.CONSUMER]
    assert len(spans) == 1
    return spans[0]


def test_results_carry_no_trace_headers_when_tracing_off():
    """꺼져 있으면 결과 메시지 속성이 지금과 같아야 한다(headers=None).

    요청에 traceparent 가 있어도 싣지 않는다 - NoOp 트레이서도 원격 부모를 전파한다.
    """
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q",
        runner=lambda _r: _Result(), properties=_Props({"traceparent": TRACEPARENT}),
    )

    assert [m["status"] for m in channel.published] == ["RUNNING", "DONE"]
    assert [p.headers for p in channel.properties] == [None, None]


def test_trace_context_flows_request_to_results(memory_tracing):
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body("job-42"), "result.q",
        runner=lambda _r: _Result(), properties=_Props({"traceparent": TRACEPARENT.encode()}),
    )

    headers = [p.headers for p in channel.properties]
    assert len(headers) == 2
    assert all(h["traceparent"].split("-")[1] == TRACE_ID for h in headers)

    consumer = _consumer_span(memory_tracing)
    assert consumer.name == "process validation.prescription.request"
    assert format(consumer.context.trace_id, "032x") == TRACE_ID
    assert format(consumer.parent.span_id, "016x") == PARENT_SPAN_ID
    attrs = dict(consumer.attributes)
    assert attrs["emr.job.id"] == "job-42"
    assert attrs["emr.job.type"] == "validation"
    assert attrs["emr.job.attempt"] == 1
    assert attrs["emr.job.stage"] == "publish"
    assert attrs["emr.job.result"] == "DONE"
    assert attrs["messaging.destination.name"] == "validation.prescription.request"

    sends = [s for s in memory_tracing.get_finished_spans() if s.name == "send result.q"]
    assert [dict(s.attributes)["emr.job.status"] for s in sends] == ["RUNNING", "DONE"]
    assert all(s.kind == trace.SpanKind.PRODUCER for s in sends)
    assert all(s.parent.span_id == consumer.context.span_id for s in sends)
    # 결과 메시지의 부모는 그 메시지를 보낸 send 스팬이다.
    assert [h["traceparent"].split("-")[2] for h in headers] == [
        format(s.context.span_id, "016x") for s in sends
    ]


def test_runner_runs_inside_consumer_trace(memory_tracing):
    """작업은 워커 스레드에서 돈다. 컨텍스트를 붙이지 않으면 파이프라인 이벤트가
    트레이스 밖으로 떨어진다."""
    connection, channel = _FakeConnection(), _FakeChannel()
    seen = {}

    def runner(_request):
        span_context = trace.get_current_span().get_span_context()
        seen["thread"] = threading.current_thread().name
        seen["trace_id"] = format(span_context.trace_id, "032x")
        seen["span_id"] = span_context.span_id
        return _Result()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body(), "result.q",
        runner=runner, properties=_Props({"traceparent": TRACEPARENT}),
    )

    consumer = _consumer_span(memory_tracing)
    assert seen["thread"] != threading.current_thread().name
    assert seen["trace_id"] == TRACE_ID
    assert seen["span_id"] == consumer.context.span_id


def test_redelivered_message_is_second_attempt(memory_tracing):
    connection, channel = _FakeConnection(), _FakeChannel()
    method = _Method()
    method.redelivered = True

    rabbit_worker.handle_delivery(
        connection, channel, method, _body(), "result.q", runner=lambda _r: _Result()
    )

    assert dict(_consumer_span(memory_tracing).attributes)["emr.job.attempt"] == 2


def test_failed_job_records_type_not_message(memory_tracing, caplog):
    """예외 메시지에는 환자 이름이나 증상이 섞일 수 있다. 스팬과 로그 메시지에는
    타입만 남기고, 결과 메시지의 error 는 기존 계약대로 둔다."""
    connection, channel = _FakeConnection(), _FakeChannel()
    name = "홍" + "길동"

    def exploding(_request):
        raise RuntimeError(f"환자 {name} 검증 실패")

    with caplog.at_level(logging.ERROR, logger="validation_agent.rabbit"):
        rabbit_worker.handle_delivery(
            connection, channel, _Method(), _body(), "result.q", runner=exploding
        )

    consumer = _consumer_span(memory_tracing)
    assert consumer.status.status_code == trace.StatusCode.ERROR
    assert consumer.status.description == "RuntimeError"
    assert dict(consumer.attributes)["emr.job.result"] == "FAILED"
    assert dict(consumer.attributes)["error.type"] == "RuntimeError"
    dump = json.dumps([
        {
            "attributes": dict(s.attributes),
            "events": [dict(e.attributes) for e in s.events],
            "status": s.status.description,
        }
        for s in memory_tracing.get_finished_spans()
    ], ensure_ascii=False)
    assert name not in dump
    assert caplog.records
    assert all(name not in r.getMessage() for r in caplog.records)
    assert channel.published[-1]["status"] == "FAILED"


def test_running_message_carries_redelivered_flag():
    connection, channel = _FakeConnection(), _FakeChannel()
    method = _Method()
    method.redelivered = True

    rabbit_worker.handle_delivery(
        connection, channel, method, _body("job-3"), "result.q", runner=lambda _r: _Result()
    )

    assert channel.published[0] == {"jobId": "job-3", "status": "RUNNING", "redelivered": True}


def test_first_delivery_is_not_redelivered():
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), _body("job-4"), "result.q", runner=lambda _r: _Result()
    )

    assert channel.published[0]["redelivered"] is False


def test_parse_failure_marks_stage_parse(memory_tracing):
    connection, channel = _FakeConnection(), _FakeChannel()

    rabbit_worker.handle_delivery(
        connection, channel, _Method(), b"{ not json", "result.q", runner=lambda _r: _Result()
    )

    consumer = _consumer_span(memory_tracing)
    attrs = dict(consumer.attributes)
    assert attrs["emr.job.stage"] == "parse"
    assert attrs["emr.job.result"] == "FAILED"
    assert "emr.job.id" not in attrs
    assert consumer.status.description == "JSONDecodeError"
    assert [m["status"] for m in channel.published] == ["FAILED"]
    assert channel.acked == [7]
