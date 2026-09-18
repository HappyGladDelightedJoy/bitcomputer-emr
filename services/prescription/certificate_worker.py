"""진단서 생성 RabbitMQ 워커.

Spring 이 certificate.document.request 에 {jobId, historyId, request} 를 싣고,
이 워커가 request 를 CertificateGenerateRequest 로 만들어 run_certificate_generation
을 돌린 뒤 certificate.document.result 에 RUNNING / DONE / FAILED 를 돌려준다.

구조는 services/validation-agent/app/rabbit_worker.py 와 같다. pika
BlockingConnection 은 콜백이 도는 동안 하트비트를 보내지 않으므로, 작업은
워커 스레드에서 돌리고 연결 스레드는 process_data_events 로 펌프한다.
publish/ack 는 연결 스레드에서만 한다. 예산(CERTIFICATE_JOB_BUDGET_SECONDS)은
브로커 close 문턱(2 x heartbeat = 120s) 미만이어야 한다.

이 모듈은 prescription-api 와 같은 이미지에 들어간다. CERTIFICATE_RABBITMQ_ENABLED
가 true 인 컨테이너(certificate-api)만 워커를 띄운다.

트레이스 컨텍스트는 요청 헤더에서 이어받아 워커 스레드에 붙이고 결과 발행에 다시
싣는다(observability.py). 꺼져 있으면 결과 메시지의 headers 는 지금처럼 None 이다.
"""
from __future__ import annotations

import json
import logging
import os
import ssl
import threading
import time
from typing import Any, Callable, Dict, Optional

import pika

import observability
from certificate_api import CertificateGenerateRequest, run_certificate_generation

logger = logging.getLogger("certificate_api.rabbit")

PUMP_INTERVAL_SECONDS = 1.0
DEFAULT_BUDGET_SECONDS = 110.0

JobRunner = Callable[[Dict[str, Any]], Dict[str, Any]]


def worker_enabled() -> bool:
    return os.environ.get("CERTIFICATE_RABBITMQ_ENABLED", "").strip().lower() in ("1", "true", "yes")


def budget_from_env() -> float:
    raw = os.environ.get("CERTIFICATE_JOB_BUDGET_SECONDS")
    try:
        return float(raw) if raw is not None and raw.strip() else DEFAULT_BUDGET_SECONDS
    except ValueError:
        return DEFAULT_BUDGET_SECONDS


def start_certificate_worker_in_background() -> None:
    thread = threading.Thread(target=_consume_forever, name="certificate-rabbit-worker", daemon=True)
    thread.start()


def _rabbit_ssl_options() -> "pika.SSLOptions | None":
    # AmazonMQ 는 TLS 5671 만 연다. 기본은 꺼짐(로컬 compose 는 평문).
    if os.environ.get("RABBITMQ_SSL_ENABLED", "").strip().lower() not in ("1", "true", "yes"):
        return None
    context = ssl.create_default_context()
    return pika.SSLOptions(context, os.environ.get("RABBITMQ_HOST", "rabbitmq"))


def _rabbit_params() -> pika.ConnectionParameters:
    credentials = pika.PlainCredentials(
        os.environ.get("RABBITMQ_USERNAME", "guest"),
        os.environ.get("RABBITMQ_PASSWORD", "guest"),
    )
    return pika.ConnectionParameters(
        host=os.environ.get("RABBITMQ_HOST", "rabbitmq"),
        port=int(os.environ.get("RABBITMQ_PORT", "5672")),
        credentials=credentials,
        ssl_options=_rabbit_ssl_options(),
        heartbeat=60,
        blocked_connection_timeout=30,
    )


def pump_until_done(connection: Any, worker: threading.Thread, poll_seconds: float = PUMP_INTERVAL_SECONDS) -> None:
    while worker.is_alive():
        # process_data_events 가 던지는 예외를 여기서 삼키지 않는다. 연결이 이미
        # 끊긴 경우 여기서 삼키면 아래 publish/ack 가 실패하고, 그 실패는 바깥
        # 재접속 루프(_consume_forever)가 받아 재연결을 시도한다 - 그 경로는
        # 그대로 둔다(validation-agent 의 rabbit_worker.pump_until_done 과 동일한 규칙).
        connection.process_data_events(time_limit=poll_seconds)


def _default_runner(payload: Dict[str, Any]) -> Dict[str, Any]:
    request = CertificateGenerateRequest(**(payload.get("request") or {}))
    return run_certificate_generation(request, budget_seconds=budget_from_env()).model_dump()


def handle_delivery(
    connection: Any,
    channel: Any,
    method: Any,
    body: bytes,
    result_queue: str,
    runner: Optional[JobRunner] = None,
    properties: Any = None,
) -> None:
    """메시지 하나. 연결 스레드에서만 불린다.
    순서가 계약이다: RUNNING publish -> 워커 스레드 + 펌프 -> 결과 publish -> ack.
    """
    run = runner or _default_runner
    request_queue = str(getattr(method, "routing_key", "") or os.environ.get(
        "CERTIFICATE_RABBITMQ_REQUEST_QUEUE", "certificate.document.request"))
    with observability.consume_job_span("certificate", request_queue, method, properties) as span:
        job_id = ""
        try:
            payload: Dict[str, Any] = json.loads(body.decode("utf-8"))
            job_id = str(payload.get("jobId") or "")
        except Exception as exc:  # noqa: BLE001
            span.set_attributes({"emr.job.stage": "parse", "emr.job.result": "FAILED"})
            observability.mark_error(span, exc)
            observability.diagnostic(logger, "MQ_PAYLOAD_INVALID", level=logging.ERROR,
                                     exception=exc, stage="parse", dependency="mq")
            _publish(channel, result_queue, {"jobId": job_id, "status": "FAILED", "error": f"본문 파싱 실패: {exc}"})
            channel.basic_ack(delivery_tag=method.delivery_tag)
            return

        if job_id:
            span.set_attribute("emr.job.id", job_id)
        span.set_attribute("emr.job.stage", "run")
        _publish(channel, result_queue, {
            "jobId": job_id,
            "status": "RUNNING",
            # 브로커가 다시 보낸 요청이면 True. Spring 이 emr.async_job.redelivered 로 센다.
            "redelivered": bool(getattr(method, "redelivered", False)),
        })

        outcome: Dict[str, Any] = {}
        # 새 스레드는 컨텍스트를 물려받지 않는다. 소비 스팬을 직접 붙여야 게이트웨이
        # 호출과 진단서 스팬이 같은 트레이스에 남는다.
        job_context = observability.current_context()

        def _work() -> None:
            token = observability.attach_context(job_context)
            try:
                outcome["result"] = run(payload)
            except Exception as exc:  # noqa: BLE001
                outcome["error"] = exc
            finally:
                observability.detach_context(token)

        worker = threading.Thread(target=_work, name=f"certificate-job-{job_id or 'unknown'}", daemon=True)
        started = time.monotonic()
        worker.start()
        pump_until_done(connection, worker)
        elapsed = time.monotonic() - started

        if "error" in outcome:
            exc = outcome["error"]
            span.set_attribute("emr.job.result", "FAILED")
            observability.mark_error(span, exc)
            # 예외 메시지는 로그에 싣지 않는다. pydantic 오류의 input_value 나 게이트웨이
            # 오류 content 에 환자 이름이 섞인다. 발행하는 error 는 Spring 계약이라 그대로 둔다.
            observability.diagnostic(logger, "JOB_FAILED", level=logging.ERROR, exception=exc,
                                     job_id=job_id, stage="run", dependency="application",
                                     attempt=observability.job_attempt(method, properties), retry_count=0,
                                     elapsed_ms=elapsed * 1000)
            _publish(channel, result_queue, {"jobId": job_id, "status": "FAILED", "error": str(exc)})
        else:
            span.set_attributes({"emr.job.stage": "publish", "emr.job.result": "DONE"})
            observability.diagnostic(logger, "JOB_COMPLETED", job_id=job_id, stage="run",
                                     attempt=observability.job_attempt(method, properties), elapsed_ms=elapsed * 1000)
            _publish(channel, result_queue, {"jobId": job_id, "status": "DONE", "result": outcome["result"]})
        channel.basic_ack(delivery_tag=method.delivery_tag)


def _consume_forever() -> None:
    request_queue = os.environ.get("CERTIFICATE_RABBITMQ_REQUEST_QUEUE", "certificate.document.request")
    result_queue = os.environ.get("CERTIFICATE_RABBITMQ_RESULT_QUEUE", "certificate.document.result")
    while True:
        try:
            connection = pika.BlockingConnection(_rabbit_params())
            channel = connection.channel()
            channel.queue_declare(queue=request_queue, durable=True)
            channel.queue_declare(queue=result_queue, durable=True)
            channel.basic_qos(prefetch_count=1)

            def callback(ch, method, properties, body: bytes) -> None:
                handle_delivery(connection, ch, method, body, result_queue, properties=properties)

            channel.basic_consume(queue=request_queue, on_message_callback=callback)
            observability.diagnostic(logger, "JOB_STARTED", stage="connect", dependency="mq")
            channel.start_consuming()
        except Exception as exc:  # noqa: BLE001
            observability.diagnostic(logger, "MQ_CONNECTION_RETRY", level=logging.WARNING,
                                     exception=exc, stage="connect", dependency="mq", retry_delay_ms=5000)
            time.sleep(5)


def _publish(channel: Any, queue: str, message: Dict[str, Any]) -> None:
    with observability.publish_span(queue, str(message.get("status") or "")):
        channel.basic_publish(
            exchange="",
            routing_key=queue,
            body=json.dumps(message, ensure_ascii=False).encode("utf-8"),
            properties=pika.BasicProperties(
                content_type="application/json",
                delivery_mode=2,
                headers=observability.inject_amqp_headers(),
            ),
        )
