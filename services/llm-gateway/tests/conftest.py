"""llm-gateway 테스트 공용 픽스처."""
from __future__ import annotations

import pytest

from app import observability


@pytest.fixture
def memory_tracing(monkeypatch):
    """스팬을 메모리에 모으는 provider 를 이 테스트 동안만 켠다.

    전역 `trace.set_tracer_provider` 는 부르지 않는다. 프로세스에서 한 번만 설정되고
    그 뒤 호출은 무시되므로, 한 테스트가 켜면 뒤 테스트가 모두 켜진 채로 돈다.
    `observability._state` 에 주입하면 monkeypatch 가 끝에 원래 값(꺼짐)으로 되돌린다.
    """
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
