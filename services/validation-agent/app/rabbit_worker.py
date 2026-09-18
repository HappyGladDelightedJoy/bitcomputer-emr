"""RabbitMQ 컨슈머 (F-H7 대책).

pika `BlockingConnection` 은 사용자 콜백이 도는 동안 하트비트 프레임을 보내지
않는다. 예전 구현은 `run_validation_agent` 를 콜백 스레드에서 그대로 돌렸으므로,
작업이 하트비트 주기 두 번(=120초)을 넘기면 브로커가 연결을 닫고, 이어지는
`basic_ack` 가 실패하고, 예외가 바깥 재접속 루프로 빠져나가고, ack 되지 않은
메시지가 재전달되어 **같은 비싼 작업이 무한히 다시 돈다.** `prefetch_count=1`
이므로 뒤에 있는 모든 환자 작업이 그 뒤에서 대기하며 비용만 쌓인다.

로컬 브로커에서 재현했다(heartbeat 를 2초로 축소, 콜백 10초 블로킹):
`basic_ack` 가 `StreamLostError` 로 실패하고, 큐에 메시지가 1건 남고,
재전달 플래그가 `True` 로 돌아왔다. 재현 절차와 로그는
tests/test_rabbit_worker.py 의 모듈 docstring 에 있다.

대책:
- 무거운 작업은 워커 스레드로 넘긴다. 연결 스레드는 `process_data_events` 로
  폴링하며 하트비트를 계속 보낸다. publish/ack 는 폴링이 끝난 뒤 **연결
  스레드에서** 한다 — `BlockingConnection` 은 스레드 안전하지 않다.
- 그와 별개로 `run_validation_agent` 가 전역 예산을 갖는다(app/deadline.py).
  폴링은 연결을 살려 둘 뿐 작업을 멈추지는 못한다.
- 트레이스 컨텍스트는 요청 헤더에서 이어받아 워커 스레드에 붙이고 결과 발행에 다시 싣는다.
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

from . import observability
from .agent import run_validation_agent
from .models import ValidationAgentRequest

logger = logging.getLogger("validation_agent.rabbit")

# 작업이 도는 동안 연결 스레드가 이벤트 루프를 돌리는 간격. 하트비트 주기(60s)
# 보다 충분히 짧아야 한다.
PUMP_INTERVAL_SECONDS = 1.0

JobRunner = Callable[[ValidationAgentRequest], Any]


def start_rabbit_worker_in_background() -> None:
    thread = threading.Thread(target=_consume_forever, name="validation-rabbit-worker", daemon=True)
    thread.start()


def _rabbit_ssl_options() -> "pika.SSLOptions | None":
    """TLS 를 쓸 때만 SSLOptions 를 만든다.

    **AmazonMQ 는 TLS 전용이다.** `amqps://b-....mq.<region>.amazonaws.com:5671`
    하나만 열려 있고 평문 5672 는 없다. 이 옵션이 없으면 붙지 못하는데, 그 실패는
    "브로커가 없다" 와 구별되지 않는 연결 오류로만 보인다.

    기본값은 꺼짐이다. 로컬 compose 의 RabbitMQ 는 평문이고, 켜짐을 기본으로 두면
    로컬이 조용히 깨진다. 켜는 것이 명시적 선택이어야 한다 - 이 저장소의 다른
    토글들과 같은 방향이다.
    """
    if os.environ.get("RABBITMQ_SSL_ENABLED", "").strip().lower() not in ("1", "true", "yes"):
        return None

    # 기본 신뢰 저장소를 쓴다. AmazonMQ 인증서는 공개 CA 가 서명하므로 별도
    # 번들이 필요 없다. 검증을 끄지 않는다 - 끄면 이 연결이 TLS 인 척만 하게 된다.
    context = ssl.create_default_context()
    server_hostname = os.environ.get("RABBITMQ_HOST", "rabbitmq")
    return pika.SSLOptions(context, server_hostname)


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
        # 끄지 않는다(heartbeat=0). 폴링으로 하트비트를 보내게 됐으므로 죽은
        # 연결 탐지를 포기할 이유가 없다 — 끄는 것은 F-H7 의 "가장 단순한"
        # 대책이었지만, 그 대가로 상대가 죽어도 이 컨슈머가 모르게 된다.
        heartbeat=60,
        blocked_connection_timeout=30,
    )


def pump_until_done(
    connection: Any,
    worker: threading.Thread,
    poll_seconds: float = PUMP_INTERVAL_SECONDS,
) -> None:
    """워커가 끝날 때까지 연결 이벤트 루프를 돌린다.

    이 루프가 하트비트 프레임을 내보낸다. 워커가 끝나면 즉시 멈춘다 —
    계속 돌면 다음 메시지를 받지 못한다.
    """
    while worker.is_alive():
        try:
            connection.process_data_events(time_limit=poll_seconds)
        except Exception:  # noqa: BLE001
            # 연결이 이미 끊긴 경우다. 여기서 삼키면 아래 publish/ack 가
            # 실패하고 바깥 재접속 루프가 받는다 — 그 경로는 그대로 둔다.
            raise


def handle_delivery(
    connection: Any,
    channel: Any,
    method: Any,
    body: bytes,
    result_queue: str,
    runner: Optional[JobRunner] = None,
    properties: Any = None,
) -> None:
    """메시지 하나를 처리한다. 이 함수는 연결 스레드에서만 불린다.

    실행 순서가 계약이다: RUNNING publish -> 워커 스레드에서 작업 +
    하트비트 폴링 -> 결과 publish -> ack. ack 를 먼저 하면 결과를 잃고,
    ack 를 워커 스레드에서 하면 프레임이 뒤섞인다.
    """
    run = runner or run_validation_agent
    request_queue = str(getattr(method, "routing_key", "") or os.environ.get(
        "VALIDATION_RABBITMQ_REQUEST_QUEUE", "validation.prescription.request"))
    with observability.consume_job_span("validation", request_queue, method, properties) as span:
        job_id = ""
        try:
            payload: Dict[str, Any] = json.loads(body.decode("utf-8"))
            job_id = str(payload.get("jobId") or "")
        except Exception as exc:  # noqa: BLE001
            # 본문 파싱 실패가 콜백 밖으로 나가면 재접속 -> 재전달 -> 같은 본문이
            # 또 실패하는 무한 루프가 된다. 여기서 정직하게 실패로 보고하고 ack 한다.
            span.set_attributes({"emr.job.stage": "parse", "emr.job.result": "FAILED"})
            observability.mark_error(span, exc)
            observability.diagnostic(logger, "MQ_PAYLOAD_INVALID", level=logging.ERROR,
                                     exception=exc, stage="parse", dependency="mq")
            _publish(channel, result_queue, {
                "jobId": job_id, "status": "FAILED", "error": f"본문 파싱 실패: {exc}",
            })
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
        # 컨텍스트는 스레드마다 따로라 워커 스레드에 소비 스팬을 직접 붙인다. 안 붙이면
        # 파이프라인 단계 이벤트와 httpx 스팬이 이 트레이스 밖으로 떨어진다.
        job_context = observability.current_context()

        def _work() -> None:
            token = observability.attach_context(job_context)
            try:
                request = ValidationAgentRequest(**payload)
                outcome["result"] = run(request).model_dump()
            except Exception as exc:  # noqa: BLE001
                outcome["error"] = exc
            finally:
                observability.detach_context(token)

        worker = threading.Thread(target=_work, name=f"validation-job-{job_id or 'unknown'}", daemon=True)
        started = time.monotonic()
        worker.start()
        pump_until_done(connection, worker)
        elapsed = time.monotonic() - started

        if "error" in outcome:
            exc = outcome["error"]
            span.set_attribute("emr.job.result", "FAILED")
            observability.mark_error(span, exc)
            # 예외 메시지는 로그에 싣지 않는다. pydantic ValidationError 의 input_value 에
            # 증상·처방 원문이 섞인다. 타입과 스택 프레임만 남긴다.
            observability.diagnostic(logger, "JOB_FAILED", level=logging.ERROR, exception=exc,
                                     job_id=job_id, stage="run", dependency="application",
                                     attempt=observability.job_attempt(method, properties), retry_count=0,
                                     elapsed_ms=elapsed * 1000)
            _publish(channel, result_queue, {"jobId": job_id, "status": "FAILED", "error": str(exc)})
        else:
            span.set_attributes({"emr.job.stage": "publish", "emr.job.result": "DONE"})
            observability.diagnostic(logger, "JOB_COMPLETED", job_id=job_id, stage="run",
                                     attempt=observability.job_attempt(method, properties), elapsed_ms=elapsed * 1000)
            _publish(channel, result_queue, {
                "jobId": job_id, "status": "DONE", "result": outcome["result"],
            })
        channel.basic_ack(delivery_tag=method.delivery_tag)


def _consume_forever() -> None:
    request_queue = os.environ.get("VALIDATION_RABBITMQ_REQUEST_QUEUE", "validation.prescription.request")
    result_queue = os.environ.get("VALIDATION_RABBITMQ_RESULT_QUEUE", "validation.prescription.result")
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
                # 트레이싱이 꺼져 있으면 None 이라 메시지 속성이 지금과 같다.
                headers=observability.inject_amqp_headers(),
            ),
        )
