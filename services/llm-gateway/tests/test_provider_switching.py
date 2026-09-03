"""환경변수만으로 네 경로를 전환할 수 있는가.

이 게이트웨이의 목적 하나가 **호출 서비스를 고치지 않고 상류를 바꾸는 것**이다.
그 성질이 실제로 성립하는지 여기서 지킨다. 지금 지원하는 조합은 넷이다:

    openai                     api.openai.com          직접
    bedrock-converse + Haiku   bedrock-runtime         SigV4
    bedrock-converse + Nova Pro
    bedrock-converse + Nova 2 Lite

`LLM_UPSTREAM_PROVIDER` 와 `LLM_BEDROCK_MODEL` 두 값 말고는 아무것도 바뀌지
않아야 한다. 운영에서는 이 둘이 Parameter Store 에서 온다.

**네트워크를 타지 않는다.** 서명·요청 조립까지만 보고 전송은 하지 않는다.
자격증명이 없는 CI 에서도 돌아야 하므로 SigV4 서명 자리는 가짜로 바꾼다.
"""
from __future__ import annotations

import os
from typing import Dict, Iterator

import pytest

from app.config import load_settings
from app.providers import build_provider
from app.providers.model_traits import traits_for

HAIKU = "global.anthropic.claude-haiku-4-5-20251001-v1:0"
NOVA_PRO = "apac.amazon.nova-pro-v1:0"
NOVA_LITE = "global.amazon.nova-2-lite-v1:0"

BEDROCK_MODELS = [HAIKU, NOVA_PRO, NOVA_LITE]

# 호출 서비스가 보내는 것. **어느 경로로 가든 이 입력은 같다.**
CALLER_PAYLOAD: Dict[str, object] = {
    "model": "gpt-5.6-luna",
    "messages": [
        {"role": "system", "content": "You are terse."},
        {"role": "user", "content": "Reply with exactly: OK"},
    ],
    "max_tokens": 64,
    "temperature": 0.2,
    "top_p": 0.9,
    "top_k": 20,
}

_ENV_KEYS = (
    "LLM_UPSTREAM_PROVIDER",
    "LLM_BEDROCK_MODEL",
    "LLM_BEDROCK_REGION",
    "LLM_BEDROCK_API_KEY",
    "LLM_API_KEY",
    "LLM_MODEL",
)


@pytest.fixture(autouse=True)
def clean_env(monkeypatch: pytest.MonkeyPatch) -> Iterator[None]:
    for k in _ENV_KEYS:
        monkeypatch.delenv(k, raising=False)
    yield


@pytest.fixture
def fake_sigv4(monkeypatch: pytest.MonkeyPatch) -> None:
    """SigV4 서명을 가짜로 바꾼다.

    자격증명 없는 CI 에서도 요청 조립을 검사할 수 있어야 한다. 서명 자체의
    정확성은 여기서 보지 않는다 - botocore 의 몫이다.
    """
    from app.providers import bedrock_converse as mod

    monkeypatch.setattr(
        mod.BedrockConverseProvider,
        "_sign",
        lambda self, raw: {"Authorization": "AWS4-HMAC-SHA256 fake", "Content-Type": "application/json"},
    )


def _bedrock(monkeypatch: pytest.MonkeyPatch, model: str):
    monkeypatch.setenv("LLM_UPSTREAM_PROVIDER", "bedrock-converse")
    monkeypatch.setenv("LLM_BEDROCK_REGION", "ap-northeast-2")
    monkeypatch.setenv("LLM_BEDROCK_MODEL", model)
    return build_provider(load_settings())


# ---------- 경로 선택 ----------


def test_openai_path_selected_by_env(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("LLM_UPSTREAM_PROVIDER", "openai")
    monkeypatch.setenv("LLM_API_KEY", "sk-test")
    p = build_provider(load_settings())
    assert p.name == "openai"
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    assert "api.openai.com" in req.url
    assert req.auth_mode.startswith("bearer")


@pytest.mark.parametrize("model", BEDROCK_MODELS)
def test_bedrock_converse_selected_by_env(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None, model: str
) -> None:
    p = _bedrock(monkeypatch, model)
    assert p.name == "bedrock-converse"
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    assert req.auth_mode == "sigv4"
    # 콜론은 %3A 로 인코딩돼야 한다. raw 콜론으로 서명하면 SigV4 canonical
    # path 가 어긋나 Bedrock 이 403 을 낸다(2026-09-03 실측).
    from urllib.parse import quote
    assert f"/model/{quote(model, safe='')}/converse" in req.url
    if ":" in model:
        assert "%3A" in req.url and f"/model/{model}/converse" not in req.url


# ---------- 서명한 바이트를 그대로 보낸다 ----------


def test_bedrock_carries_signed_bytes_not_dict(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """SigV4 는 payload 해시를 서명한다. 전송이 본문을 다시 직렬화하면 구분자
    공백 차이로 바이트가 달라져 403 이 난다(2026-09-03 Nova 실측).

    그래서 제공자는 서명한 그 바이트를 body_bytes 로 실어야 하고, 그것은
    httpx 의 compact 직렬화와 실제로 달라야 한다 - 같다면 이 버그를 못 잡는다.
    """
    import json as _json

    p = _bedrock(monkeypatch, NOVA_PRO)
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    assert req.body_bytes == _json.dumps(req.body).encode("utf-8")
    # httpx(json=)가 만들 compact 바이트. 이것과 같으면 서명이 어긋난 적이 없다는
    # 뜻이 아니라, 이 테스트가 회귀를 못 본다는 뜻이다.
    compact = _json.dumps(req.body, separators=(",", ":")).encode("utf-8")
    assert req.body_bytes != compact


def test_openai_leaves_body_bytes_none(monkeypatch: pytest.MonkeyPatch) -> None:
    """본문을 서명하지 않는 제공자는 upstream 이 직렬화하도록 None 으로 둔다."""
    monkeypatch.setenv("LLM_UPSTREAM_PROVIDER", "openai")
    monkeypatch.setenv("LLM_API_KEY", "sk-test")
    p = build_provider(load_settings())
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    assert req.body_bytes is None


# ---------- 실행 사실이 설정이 아니라 요청에서 나온다 ----------


@pytest.mark.parametrize("model", BEDROCK_MODELS)
def test_sent_model_comes_from_request_not_config(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None, model: str
) -> None:
    """Converse 는 모델을 URL 에 싣는다. 본문에서 읽으면 조용히 틀린다.

    이 검사가 없으면 Nova 를 부르고도 계측에 `gpt-5.6-luna` 로 남는 상태가
    회귀해도 아무도 모른다 - 요청은 성공하기 때문이다.
    """
    p = _bedrock(monkeypatch, model)
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    assert req.model == model
    assert "model" not in req.body  # Converse 본문에는 없다


# ---------- 모델별 속성 차이 ----------


def test_anthropic_drops_top_p_when_temperature_present(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    p = _bedrock(monkeypatch, HAIKU)
    params, notes = p.normalize_params(dict(CALLER_PAYLOAD))
    req = p.build_request(params)
    assert "topP" not in req.body["inferenceConfig"]
    assert any("dropped:top_p" in n for n in notes)


def test_nova_keeps_both_temperature_and_top_p(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    p = _bedrock(monkeypatch, NOVA_PRO)
    req = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0])
    cfg = req.body["inferenceConfig"]
    assert cfg["temperature"] == 0.2 and cfg["topP"] == 0.9


def test_top_k_goes_to_family_specific_path(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """Converse 의 inferenceConfig 에는 topK 가 없다. 계열마다 자리가 다르다."""
    haiku = _bedrock(monkeypatch, HAIKU)
    body = haiku.build_request(haiku.normalize_params(dict(CALLER_PAYLOAD))[0]).body
    assert body["additionalModelRequestFields"] == {"top_k": 20}

    nova = _bedrock(monkeypatch, NOVA_PRO)
    body = nova.build_request(nova.normalize_params(dict(CALLER_PAYLOAD))[0]).body
    assert body["additionalModelRequestFields"] == {"inferenceConfig": {"topK": 20}}


def test_max_tokens_clamped_per_model(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    p = _bedrock(monkeypatch, NOVA_PRO)
    payload = dict(CALLER_PAYLOAD, max_tokens=999_999)
    params, notes = p.normalize_params(payload)
    req = p.build_request(params)
    cap = traits_for(NOVA_PRO)[0].max_output_tokens
    assert req.body["inferenceConfig"]["maxTokens"] == cap
    assert any("clamped:maxTokens" in n for n in notes)


def test_openai_only_fields_dropped(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    p = _bedrock(monkeypatch, HAIKU)
    payload = dict(CALLER_PAYLOAD, reasoning_effort="low", presence_penalty=0.1)
    _, notes = p.normalize_params(payload)
    assert any("dropped:reasoning_effort" in n for n in notes)
    assert any("dropped:presence_penalty" in n for n in notes)


# ---------- 요청 번역 ----------


def test_system_message_moves_out_of_messages(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """Converse 는 system 을 messages 밖으로 받는다. 안에 두면 거부한다."""
    p = _bedrock(monkeypatch, HAIKU)
    body = p.build_request(p.normalize_params(dict(CALLER_PAYLOAD))[0]).body
    assert body["system"] == [{"text": "You are terse."}]
    assert [m["role"] for m in body["messages"]] == ["user"]
    assert body["messages"][0]["content"] == [{"text": "Reply with exactly: OK"}]


# ---------- 응답 번역 ----------


def test_reasoning_blocks_are_skipped(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """`content[0]` 이 추론이면 첫 블록만 읽는 구현은 빈 본문을 낸다.

    2026-09-02 에 gpt-oss 로 실제로 겪었다.
    """
    p = _bedrock(monkeypatch, HAIKU)
    raw = {
        "output": {"message": {"role": "assistant", "content": [
            {"reasoningContent": {"reasoningText": {"text": "생각 중"}}},
            {"text": "OK"},
        ]}},
        "stopReason": "end_turn",
        "usage": {"inputTokens": 11, "outputTokens": 2, "totalTokens": 13},
    }
    out = p.parse_response(raw)
    assert out["choices"][0]["message"]["content"] == "OK"
    assert out["choices"][0]["finish_reason"] == "stop"


def test_usage_read_from_parsed_body(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """main.py 는 parse_response 결과를 read_usage 에 넘긴다(main.py:185-190).

    Converse 이름으로 읽으면 조용히 0 이 기록된다.
    """
    p = _bedrock(monkeypatch, NOVA_PRO)
    raw = {
        "output": {"message": {"content": [{"text": "OK"}]}},
        "stopReason": "end_turn",
        "usage": {"inputTokens": 7, "outputTokens": 3, "totalTokens": 10},
    }
    usage = p.read_usage(p.parse_response(raw))
    assert (usage.input_raw, usage.output_raw) == (7, 3)


def test_max_tokens_stop_reason_maps_to_length(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    p = _bedrock(monkeypatch, NOVA_LITE)
    out = p.parse_response({
        "output": {"message": {"content": [{"text": "잘림"}]}},
        "stopReason": "max_tokens",
        "usage": {},
    })
    assert out["choices"][0]["finish_reason"] == "length"


# ---------- 설정 실패는 다른 제공자로 떨어지지 않는다 ----------


def test_missing_region_is_unresolved_not_fallback(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """리전이 없다고 OpenAI 로 붙으면 요금이 다른 회사로 나간다."""
    from app.providers import resolve_provider

    monkeypatch.setenv("LLM_UPSTREAM_PROVIDER", "bedrock-converse")
    monkeypatch.setenv("LLM_BEDROCK_MODEL", NOVA_PRO)
    p = resolve_provider(load_settings())
    assert p.name == "unresolved"
    assert p.configured_name == "bedrock-converse"


def test_unknown_model_is_allowed_but_recorded(
    monkeypatch: pytest.MonkeyPatch, fake_sigv4: None
) -> None:
    """새 모델이 나왔다고 게이트웨이가 멈추면 안 된다. 대신 기록에 남긴다."""
    p = _bedrock(monkeypatch, "global.someone.brand-new-v1:0")
    _, notes = p.normalize_params(dict(CALLER_PAYLOAD))
    assert any("unknown_model_traits" in n for n in notes)
