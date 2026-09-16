"""관측 테스트용 픽스처.

env 는 건드리지 않는다. prescription_api 를 import 하는 테스트 파일들이 각자 import
전에 LLM_PROVIDER·ARANGO_PASSWORD 를 고정하므로, 여기서 바꾸면 수집 순서에 따라
결과가 달라진다.
"""
from __future__ import annotations

import pytest

import observability


@pytest.fixture
def memory_tracing(monkeypatch):
    """스팬을 메모리에 모으는 provider 를 observability 에만 주입한다.

    전역 trace.set_tracer_provider 는 부르지 않는다. 전역 provider 는 프로세스에서 한 번만
    바꿀 수 있어서, 한 테스트가 설정하면 뒤 테스트가 모두 그 provider 를 보게 되고
    "꺼져 있으면 아무것도 하지 않는다" 는 테스트가 거짓으로 통과한다.
    observability.tracer() 가 _state['provider'] 를 우선하므로 주입만으로 충분하다.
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
