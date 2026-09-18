"""진단서 워커의 하트비트·발행 순서 계약. validation-agent 의
tests/test_rabbit_worker.py 와 같은 대역을 쓴다.

pika BlockingConnection 은 콜백이 도는 동안 하트비트를 보내지 않는다. 진단서
생성은 최대 180초라 하트비트 두 번(120초)을 넘기면 브로커가 연결을 닫고
메시지가 재전달돼 같은 비싼 LLM 호출이 무한히 반복된다. 그래서 (1) 작업은
워커 스레드에서, 연결 스레드는 펌프, (2) 예산은 120초 미만.
"""
from __future__ import annotations

import json
import logging
import threading
import time

import pytest
from opentelemetry import trace

import certificate_worker as cw

TRACE_ID = "0af7651916cd43dd8448eb211c80319c"
PARENT_SPAN_ID = "b7ad6b7169203331"
TRACEPARENT = f"00-{TRACE_ID}-{PARENT_SPAN_ID}-01"


class _FakeConnection:
    def __init__(self) -> None:
        self.pump_calls = 0

    def process_data_events(self, time_limit=0):
        self.pump_calls += 1
        time.sleep(min(0.02, time_limit or 0.02))


class _FakeChannel:
    def __init__(self) -> None:
        self.published: list[dict] = []
        self.acked: list[int] = []
        self.ack_threads: list[str] = []
        self.publish_threads: list[str] = []
        self.properties: list = []

    def basic_publish(self, exchange, routing_key, body, properties=None):
        self.published.append(json.loads(body.decode("utf-8")))
        self.properties.append(properties)
        self.publish_threads.append(threading.current_thread().name)

    def basic_ack(self, delivery_tag):
        self.acked.append(delivery_tag)
        self.ack_threads.append(threading.current_thread().name)


class _Method:
    delivery_tag = 7
    routing_key = "certificate.document.request"
    redelivered = False


class _Props:
    def __init__(self, headers) -> None:
        self.headers = headers


def _body(job_id: str = "job-1") -> bytes:
    return json.dumps({
        "jobId": job_id,
        "historyId": 42,
        "request": {
            "history_id": 42, "certificate_type": "GENERAL", "patient_name": "홍길동",
            "patient_age": 30, "patient_gender": "M", "entry_date": "2026-09-04",
            "symptom_detail": "기침", "diagnosis_kind": "최종 진단", "purpose": "",
            "diseases": [], "diagnoses": [],
        },
    }).encode("utf-8")


def _ok(_payload):
    return {"medicalCertificate": "소견", "llmStatus": "stub", "verification": None}


def test_running_then_done_then_ack():
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body("j-9"), "result.q", runner=_ok)
    assert [m["status"] for m in ch.published] == ["RUNNING", "DONE"]
    assert ch.published[-1]["jobId"] == "j-9"
    assert ch.published[-1]["result"]["medicalCertificate"] == "소견"
    assert ch.acked == [7]


def test_heartbeat_pump_runs_while_job_is_in_flight():
    conn, ch = _FakeConnection(), _FakeChannel()

    def slow(_p):
        time.sleep(0.4)
        return _ok(_p)

    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=slow)
    assert conn.pump_calls >= 2


def test_publish_and_ack_on_connection_thread():
    conn, ch = _FakeConnection(), _FakeChannel()
    me = threading.current_thread().name
    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=_ok)
    assert set(ch.publish_threads) == {me}
    assert ch.ack_threads == [me]


def test_failed_job_is_reported_and_acked():
    conn, ch = _FakeConnection(), _FakeChannel()

    def boom(_p):
        raise RuntimeError("gateway timeout")

    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=boom)
    assert [m["status"] for m in ch.published] == ["RUNNING", "FAILED"]
    assert "gateway timeout" in ch.published[-1]["error"]
    assert ch.acked == [7]


def test_malformed_body_is_reported_not_crashed():
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), b"{ not json", "result.q", runner=_ok)
    assert [m["status"] for m in ch.published] == ["FAILED"]
    assert ch.acked == [7]


def test_running_message_carries_redelivered_flag():
    conn, ch = _FakeConnection(), _FakeChannel()
    method = _Method()
    method.redelivered = True
    cw.handle_delivery(conn, ch, method, _body("j-5"), "result.q", runner=_ok)
    assert ch.published[0] == {"jobId": "j-5", "status": "RUNNING", "redelivered": True}


def test_default_runner_uses_budget_and_request_payload(monkeypatch):
    seen = {}

    def fake_run(req, budget_seconds=None):
        seen["name"] = req.patient_name
        seen["budget"] = budget_seconds

        class _R:
            def model_dump(self):
                return {"medicalCertificate": "x", "llmStatus": "stub", "verification": None}
        return _R()

    monkeypatch.setattr(cw, "run_certificate_generation", fake_run)
    monkeypatch.setenv("CERTIFICATE_JOB_BUDGET_SECONDS", "77")
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body(), "result.q")
    assert seen == {"name": "홍길동", "budget": 77.0}
    assert ch.published[-1]["status"] == "DONE"


def test_budget_default_below_broker_close_threshold():
    params = cw._rabbit_params()
    assert params.heartbeat and params.heartbeat > 0
    assert cw.DEFAULT_BUDGET_SECONDS < 2 * params.heartbeat


def test_worker_disabled_by_default(monkeypatch):
    monkeypatch.delenv("CERTIFICATE_RABBITMQ_ENABLED", raising=False)
    assert cw.worker_enabled() is False
    monkeypatch.setenv("CERTIFICATE_RABBITMQ_ENABLED", "true")
    assert cw.worker_enabled() is True


def test_ssl_options_only_when_enabled(monkeypatch):
    monkeypatch.delenv("RABBITMQ_SSL_ENABLED", raising=False)
    assert cw._rabbit_ssl_options() is None
    monkeypatch.setenv("RABBITMQ_SSL_ENABLED", "true")
    monkeypatch.setenv("RABBITMQ_HOST", "b-1.mq.ap-northeast-2.amazonaws.com")
    assert cw._rabbit_ssl_options() is not None


# --- 트레이스 ------------------------------------------------------------------
# 요청 헤더의 traceparent 를 이어받아 워커 스레드와 결과 발행까지 한 트레이스로 잇는다.
# 꺼져 있으면 결과 메시지는 지금과 같다(headers=None).


def test_results_carry_no_trace_headers_when_tracing_off():
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body("j-1"), "result.q", runner=_ok,
                       properties=_Props({"traceparent": TRACEPARENT}))
    assert [m["status"] for m in ch.published] == ["RUNNING", "DONE"]
    assert [p.headers for p in ch.properties] == [None, None]


def test_trace_context_flows_request_to_results(memory_tracing):
    conn, ch = _FakeConnection(), _FakeChannel()
    cw.handle_delivery(conn, ch, _Method(), _body("j-1"), "result.q", runner=_ok,
                       properties=_Props({"traceparent": TRACEPARENT.encode("utf-8")}))

    assert len(ch.properties) == 2
    assert all(p.headers["traceparent"].split("-")[1] == TRACE_ID for p in ch.properties)

    spans = memory_tracing.get_finished_spans()
    consumer = next(s for s in spans if s.name == "process certificate.document.request")
    assert consumer.kind == trace.SpanKind.CONSUMER
    assert format(consumer.context.trace_id, "032x") == TRACE_ID
    assert format(consumer.parent.span_id, "016x") == PARENT_SPAN_ID
    attrs = dict(consumer.attributes)
    assert attrs["emr.job.id"] == "j-1"
    assert attrs["emr.job.type"] == "certificate"
    assert attrs["emr.job.attempt"] == 1
    assert attrs["emr.job.stage"] == "publish"
    assert attrs["emr.job.result"] == "DONE"
    assert attrs["messaging.destination.name"] == "certificate.document.request"

    sends = [s for s in spans if s.name == "send result.q"]
    assert [dict(s.attributes)["emr.job.status"] for s in sends] == ["RUNNING", "DONE"]
    assert all(s.parent.span_id == consumer.context.span_id for s in sends)


def test_runner_runs_inside_consumer_trace(memory_tracing):
    conn, ch = _FakeConnection(), _FakeChannel()
    seen = {}

    def runner(payload):
        ctx = trace.get_current_span().get_span_context()
        seen["trace_id"] = format(ctx.trace_id, "032x")
        seen["span_id"] = ctx.span_id
        seen["thread"] = threading.current_thread().name
        return _ok(payload)

    cw.handle_delivery(conn, ch, _Method(), _body("j-2"), "result.q", runner=runner,
                       properties=_Props({"traceparent": TRACEPARENT}))

    consumer = next(s for s in memory_tracing.get_finished_spans() if s.kind == trace.SpanKind.CONSUMER)
    assert seen["thread"] == "certificate-job-j-2"
    assert seen["trace_id"] == TRACE_ID
    assert seen["span_id"] == consumer.context.span_id


def test_failed_job_records_type_not_message(memory_tracing, caplog):
    conn, ch = _FakeConnection(), _FakeChannel()
    patient_name = json.loads(_body())["request"]["patient_name"]

    def boom(payload):
        raise RuntimeError(f"환자 {payload['request']['patient_name']} 소견 생성 실패")

    with caplog.at_level(logging.ERROR, logger="certificate_api.rabbit"):
        cw.handle_delivery(conn, ch, _Method(), _body(), "result.q", runner=boom)

    consumer = next(s for s in memory_tracing.get_finished_spans() if s.kind == trace.SpanKind.CONSUMER)
    assert consumer.status.description == "RuntimeError"
    assert dict(consumer.attributes)["emr.job.result"] == "FAILED"
    dump = json.dumps(
        [[dict(s.attributes), [dict(e.attributes) for e in s.events], s.status.description]
         for s in memory_tracing.get_finished_spans()],
        ensure_ascii=False,
    )
    assert patient_name not in dump
    assert json.loads(cw.observability.JsonLogFormatter().format(caplog.records[0]))["diagnostic"]["error_type"] == "RuntimeError"
    assert patient_name not in caplog.records[0].getMessage()
    assert ch.published[-1]["status"] == "FAILED"
    assert ch.acked == [7]
