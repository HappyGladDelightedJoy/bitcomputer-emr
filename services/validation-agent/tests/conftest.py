"""스위트를 오프라인으로 고정한다.

루프 제거 전에는 도구 선택 결정 대역(`_llm_tool_decision`)이 어떤 도구가
불릴지 통제했기 때문에, 대역을 깔지 않은 테스트는 우연히 처방 RAG 를 건드리지
않았다. 지금은 파이프라인이 고정 순서라 **모든** 실행이 Prescription Finder 를
거친다 — 대역이 없으면 스위트가 실제 요청을 보내고, CI 가 외부 네트워크에
종속된다.

그래서 외부 도구에 기본 대역을 깐다. 이 대역은 "네트워크가 없다" 를 정직하게
표현한다(후보 0건). 실제 관측값이 필요한 테스트는 자기 대역을 그 위에
덮어쓴다 — monkeypatch 는 나중 것이 이긴다.
"""
from __future__ import annotations

import pytest

import app.agent as agent
from app import observability


class _OfflinePrescriptionFinder:
    def invoke(self, payload=None):
        return {
            "status": "FAILED",
            "evidence": ["처방 RAG 호출 실패: 오프라인 테스트 기본 대역"],
            "candidatePrescriptions": [],
            "recommendationLlmStatus": "fallback",
            "recommendationVerification": None,
        }


@pytest.fixture(autouse=True)
def offline_external_tools(monkeypatch):
    monkeypatch.setattr(agent, "prescription_finder", _OfflinePrescriptionFinder())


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

