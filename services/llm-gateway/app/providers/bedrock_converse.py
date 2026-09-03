"""Amazon Bedrock 네이티브 Converse 제공자.

**왜 별도 제공자인가.** 같은 Bedrock 이라도 표면이 둘이다:

    bedrock.py          /openai/v1/chat/completions   OpenAI 호환 · Bearer 키
    bedrock_converse.py /model/{id}/converse          네이티브 · SigV4

OpenAI 호환 경로는 **OpenAI 모델만** 서빙한다. Claude·Nova 를 쓰려면 이쪽이다.
둘을 한 클래스에 넣지 않는 이유는 인증도 요청 모양도 응답 모양도 전부 다르기
때문이다 - 합치면 분기가 클래스를 잠식한다.

**SigV4 라서 좋아지는 것.** 정적 API 키가 사라진다. EKS 에서 IRSA 를 붙이면
자격증명을 파드에 넣을 필요가 없고 12시간 만료 갱신 문제도 없다. 시크릿이
하나 줄어든다.

**HTTP 는 여기서 보내지 않는다.** boto3 클라이언트를 쓰면 편하지만 그러면
`UpstreamRequest` 가 비어 계측이 무엇을 보냈는지 모르게 된다. botocore 로
서명만 하고 전송은 upstream.py 에 남긴다 - 재시도·타임아웃·계측이 제공자와
무관하게 한 곳에 있다는 성질을 지킨다.

**GC-7.** 서명 헤더에는 자격증명이 들어간다. `UpstreamRequest.headers` 는
repr=False 이며 로그·에러·계측에 실리지 않는다.
"""
from __future__ import annotations

import json
from typing import Any, Dict, List, Optional, Tuple

from app.config import Settings
from app.providers.base import (
    Provider,
    ProviderConfigError,
    RawUsage,
    UpstreamRequest,
)
from app.providers.model_traits import put_nested, traits_for

AUTH_MODE = "sigv4"
_SERVICE = "bedrock"


def _endpoint(region: str, model_id: str) -> str:
    # 모델 ID 를 경로 세그먼트로 인코딩한다.
    #
    # 교차 리전 프로파일 ID 에는 콜론이 있다(apac.amazon.nova-pro-v1:0). URL
    # 경로에서 그 콜론은 %3A 로 인코딩돼야 하고, **SigV4 canonical path 도
    # 인코딩된 형태로 서명해야 한다.** raw 콜론으로 서명하면 AWS 가 계산한
    # 서명과 어긋나 403 이 난다:
    #
    #   The request signature we calculated does not match ...
    #   The Canonical String ... should have been .../nova-pro-v1%3A0/converse
    #
    # quote(safe="") 가 콜론을 %3A 로 바꾼다. 점(.)은 unreserved 라 그대로다.
    from urllib.parse import quote

    encoded = quote(model_id, safe="")
    return (
        f"https://bedrock-runtime.{region}.amazonaws.com"
        f"/model/{encoded}/converse"
    )


def _split_messages(
    messages: List[Dict[str, Any]]
) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
    """OpenAI messages 를 Converse 의 (system, messages) 로 가른다.

    Converse 는 시스템 프롬프트를 messages 밖 최상위 `system` 배열로 받는다.
    OpenAI 는 messages 안의 role=system 이다. 그대로 보내면 Converse 가
    role 검증에서 거부한다.

    content 가 이미 리스트(멀티모달)면 그대로 두고, 문자열이면 감싼다.
    """
    system: List[Dict[str, Any]] = []
    out: List[Dict[str, Any]] = []
    for m in messages:
        role = m.get("role")
        content = m.get("content")
        blocks = content if isinstance(content, list) else [{"text": str(content or "")}]
        if role == "system":
            system.extend(blocks)
        else:
            # Converse 는 user / assistant 만 받는다. 그 밖은 user 로 접는다.
            out.append({
                "role": "assistant" if role == "assistant" else "user",
                "content": blocks,
            })
    return system, out


class BedrockConverseProvider(Provider):
    name = "bedrock-converse"

    def __init__(self, settings: Settings, *, configured_name: str) -> None:
        super().__init__(configured_name=configured_name)
        bedrock = settings.bedrock
        if not bedrock.region:
            raise ProviderConfigError(
                "LLM_BEDROCK_REGION 이 비어 있다. Converse 는 리전을 URL 과 "
                "서명 양쪽에 쓰므로 기본값으로 때울 수 없다."
            )
        self._region = bedrock.region
        self._model = bedrock.model
        self._traits, self._known = traits_for(self._model)
        self._url = _endpoint(self._region, self._model)

    # ---------- 파라미터 ----------

    def normalize_params(self, payload: Dict[str, Any]) -> Tuple[Dict[str, Any], List[str]]:
        """OpenAI 파라미터를 Converse 계약으로 옮긴다.

        입력은 변형하지 않는다. 드롭·변환은 전부 기록한다(GC-2).
        """
        result = dict(payload)
        notes: List[str] = []
        t = self._traits

        if not self._known:
            notes.append(f"unknown_model_traits:{self._model}")

        # max_tokens / max_completion_tokens -> inferenceConfig.maxTokens
        want = result.pop("max_completion_tokens", None)
        if want is None:
            want = result.pop("max_tokens", None)
        else:
            result.pop("max_tokens", None)
        if want is None:
            want = t.max_output_tokens
            notes.append(f"injected:maxTokens={want}")
        else:
            try:
                want = int(want)
            except (TypeError, ValueError):
                want = t.max_output_tokens
                notes.append(f"invalid_max_tokens->default:{want}")
            if want > t.max_output_tokens:
                notes.append(f"clamped:maxTokens {want}->{t.max_output_tokens}")
                want = t.max_output_tokens
        result["__max_tokens"] = want

        # temperature 와 top_p 동시 사용
        if (
            not t.allows_temperature_with_top_p
            and "temperature" in result
            and "top_p" in result
        ):
            result.pop("top_p")
            notes.append(f"dropped:top_p({t.family} 는 둘 중 하나만 권장)")

        # top_k 는 계열마다 실리는 자리가 다르다
        if "top_k" in result:
            if t.top_k_path is None:
                result.pop("top_k")
                notes.append(f"dropped:top_k({t.family} 미지원)")
            else:
                notes.append(f"moved:top_k->additionalModelRequestFields.{'.'.join(t.top_k_path)}")

        # Converse 가 모르는 OpenAI 전용 필드
        for key in ("reasoning_effort", "frequency_penalty", "presence_penalty", "n"):
            if key in result:
                result.pop(key)
                notes.append(f"dropped:{key}(Converse 미지원)")

        incoming = result.get("model")
        if incoming != self._model:
            result["model"] = self._model
            notes.append(f"mapped:model={incoming}->{self._model}")

        return result, notes

    # ---------- 요청 ----------

    def build_request(self, payload: Dict[str, Any]) -> UpstreamRequest:
        params = dict(payload)
        system, messages = _split_messages(params.get("messages") or [])

        inference: Dict[str, Any] = {"maxTokens": params.pop("__max_tokens", self._traits.max_output_tokens)}
        for src, dst in (("temperature", "temperature"), ("top_p", "topP"), ("stop", "stopSequences")):
            if src in params and params[src] is not None:
                inference[dst] = params[src]

        body: Dict[str, Any] = {"messages": messages, "inferenceConfig": inference}
        if system:
            body["system"] = system

        top_k = params.get("top_k")
        if top_k is not None and self._traits.top_k_path:
            extra: Dict[str, Any] = {}
            put_nested(extra, self._traits.top_k_path, top_k)
            body["additionalModelRequestFields"] = extra

        raw = json.dumps(body).encode("utf-8")
        headers = self._sign(raw)

        return UpstreamRequest(
            provider=self.name,
            provider_configured=self.configured_name,
            url=self._url,
            headers=headers,
            body=body,
            auth_mode=AUTH_MODE,
            # 본문이 아니라 URL 경로에 실린다. 그래서 명시적으로 채운다.
            model=self._model,
            # 서명이 payload 해시에 걸린다. upstream 이 body 를 다시 직렬화하면
            # 구분자 공백 차이로 바이트가 달라져 서명이 어긋난다(403). 서명한
            # 바로 그 바이트를 실어 보내 재직렬화를 막는다.
            body_bytes=raw,
        )

    def _sign(self, raw_body: bytes) -> Dict[str, str]:
        """SigV4 서명 헤더를 만든다.

        botocore 만 쓴다. boto3 클라이언트를 만들지 않는 이유는 이 파일
        머리말 참조 - 전송은 upstream.py 의 몫이다.

        자격증명은 기본 체인에서 온다: EKS 라면 IRSA, 로컬이라면 환경변수나
        ~/.aws. 정적 키를 설정으로 받지 않는 것이 이 경로의 요점이다.
        """
        try:
            from botocore.auth import SigV4Auth
            from botocore.awsrequest import AWSRequest
            from botocore.session import Session
        except ImportError as exc:  # pragma: no cover - 의존성 누락
            raise ProviderConfigError(
                "botocore 가 없다. Converse 경로는 SigV4 서명이 필요하다."
            ) from exc

        creds = Session().get_credentials()
        if creds is None:
            raise ProviderConfigError(
                "AWS 자격증명을 찾지 못했다. EKS 라면 IRSA(ServiceAccount 주석)를 "
                "확인한다. 키를 설정으로 받지 않는 것이 이 경로의 설계다."
            )
        req = AWSRequest(
            method="POST",
            url=self._url,
            data=raw_body,
            headers={"Content-Type": "application/json"},
        )
        SigV4Auth(creds.get_frozen_credentials(), _SERVICE, self._region).add_auth(req)
        return dict(req.headers)

    # ---------- 응답 ----------

    def parse_response(self, body: Dict[str, Any]) -> Dict[str, Any]:
        """Converse 응답을 OpenAI chat completion 모양으로 옮긴다.

        **추론 블록을 건너뛴다.** gpt-oss 와 확장 사고를 켠 Claude 는
        `content[0]` 이 `reasoningContent` 다. 첫 블록만 읽으면 본문이
        비어 나온다 - 2026-09-02 에 실제로 겪었다. text 를 가진 블록만 모은다.
        """
        message = (body.get("output") or {}).get("message") or {}
        blocks = message.get("content") or []
        text = "".join(b["text"] for b in blocks if isinstance(b, dict) and "text" in b)

        finish = {
            "end_turn": "stop",
            "stop_sequence": "stop",
            "max_tokens": "length",
            "tool_use": "tool_calls",
        }.get(body.get("stopReason", ""), "stop")

        return {
            "id": body.get("$metadata", {}).get("requestId", ""),
            "object": "chat.completion",
            "model": self._model,
            "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": text},
                "finish_reason": finish,
            }],
            "usage": {
                "prompt_tokens": (body.get("usage") or {}).get("inputTokens"),
                "completion_tokens": (body.get("usage") or {}).get("outputTokens"),
                "total_tokens": (body.get("usage") or {}).get("totalTokens"),
            },
        }

    def read_usage(self, body: Dict[str, Any]) -> RawUsage:
        """토큰 수를 꺼낸다.

        **파싱된 본문을 받는다.** main.py 가 `parse_response` 를 먼저 부르고
        그 결과를 여기 넘긴다(main.py:185-190). 기존 두 제공자는
        parse_response 가 항등이라 원본과 파싱본이 같아 이 순서가 드러나지
        않았는데, Converse 는 실제로 번역하므로 여기서 갈린다.

        그래서 Converse 이름(inputTokens)이 아니라 parse_response 가 옮겨 놓은
        OpenAI 이름(prompt_tokens)을 읽는다. 원본 이름으로 읽으면 조용히
        None 이 되어 **요청은 성공하는데 토큰 수만 0 으로 기록된다** - 계측이
        틀렸다는 사실이 아무 데도 드러나지 않는 형태의 결함이다.

        만약을 위해 두 이름을 모두 본다. 호출 순서가 바뀌어도 계측이 죽지 않는다.
        """
        usage = body.get("usage") or {}
        return RawUsage(
            input_raw=usage.get("prompt_tokens", usage.get("inputTokens")),
            output_raw=usage.get("completion_tokens", usage.get("outputTokens")),
        )
