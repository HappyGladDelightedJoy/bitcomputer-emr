"""상류 호출과 재시도.

상류가 어디이고 어떻게 인증하는지는 **모른다.** 그것은 제공자가 조립한
UpstreamRequest 안에 이미 들어 있고, 이 모듈은 그것을 그대로 보낼 뿐이다.
그래서 제공자를 늘려도 여기는 바뀌지 않는다.

도메인 판단도 하지 않는다. 일시적 실패를 재시도하고, 끝내 실패하면
타입이 있는 에러를 올린다. 저하시킬지 실패시킬지는 서비스가 정한다(spec §6.1).
"""
from __future__ import annotations

from typing import Any, Awaitable, Callable, Dict, Tuple

import httpx

from app.providers.base import UpstreamRequest

# 재시도해서 결과가 달라질 수 있는 상태코드만 넣는다.
# 4xx(429 제외)는 요청 자체가 잘못된 것이라 재시도해도 같다.
RETRYABLE_STATUS = frozenset({429, 500, 502, 503, 504})

# 제공자 본문/메시지 대신 공개된 오류 타입만 보존한다. 임의의 error.code도 보내지 않는다.
SAFE_PROVIDER_ERRORS = frozenset({
    "AccessDeniedException", "InternalServerException", "ModelErrorException",
    "ModelNotReadyException", "ModelTimeoutException", "ResourceNotFoundException",
    "ServiceQuotaExceededException", "ServiceUnavailableException", "ThrottlingException",
    "ValidationException",
})


def provider_error_code(response: httpx.Response) -> str | None:
    candidate = response.headers.get("x-amzn-errortype", "").split(":", 1)[0]
    if candidate in SAFE_PROVIDER_ERRORS:
        return candidate
    try:
        body = response.json()
    except ValueError:
        return None
    if isinstance(body, dict):
        candidate = body.get("__type") or body.get("code")
        if isinstance(candidate, str):
            candidate = candidate.rsplit("#", 1)[-1]
            return candidate if candidate in SAFE_PROVIDER_ERRORS else None
    return None

SleepFn = Callable[[float], Awaitable[None]]


class UpstreamError(Exception):
    """상류 호출이 최종 실패했다."""

    def __init__(self, *, status: int | None, detail: str, attempts: int,
                 reason_code: str = "UPSTREAM_FAILED", provider_code: str | None = None) -> None:
        super().__init__(detail)
        self.status = status
        self.detail = detail
        self.attempts = attempts
        self.reason_code = reason_code
        self.provider_code = provider_code if provider_code in SAFE_PROVIDER_ERRORS else None


def _backoff_seconds(attempt: int) -> float:
    """1회차 0.5s, 2회차 1.0s, 3회차 2.0s."""
    return 0.5 * (2 ** (attempt - 1))


async def call_upstream(
    client: httpx.AsyncClient,
    *,
    request: UpstreamRequest,
    max_retries: int,
    sleep: SleepFn,
) -> Tuple[Dict[str, Any], int]:
    """상류를 호출한다.

    Returns:
        (응답 JSON, 총 시도 횟수)

    Raises:
        UpstreamError: 재시도 상한까지 실패했거나 재시도 대상이 아닌 실패.
    """
    # request.headers 는 자격증명을 담는다. 에러 메시지에 절대 싣지 않는다(GC-7).
    attempts = 0
    last_status: int | None = None
    last_detail = ""
    last_reason = "UPSTREAM_FAILED"
    last_provider_code = None

    while True:
        attempts += 1
        try:
            # 서명이 본문 바이트에 걸린 제공자(SigV4)는 서명한 바이트를 그대로
            # 실어 온다. `json=` 로 다시 직렬화하면 구분자 공백이 달라져 서명이
            # 어긋난다(2026-09-03 Bedrock 403). 그 바이트를 손대지 않고 보낸다.
            # Content-Type 은 서명 헤더에 이미 있으므로 httpx 가 덧붙이지 않는다.
            if request.body_bytes is not None:
                response = await client.post(
                    request.url, headers=dict(request.headers), content=request.body_bytes
                )
            else:
                response = await client.post(
                    request.url, headers=dict(request.headers), json=request.body
                )
        except httpx.HTTPError as exc:
            last_status = None
            last_provider_code = None
            last_detail = f"connection error: {type(exc).__name__}"
            last_reason = "UPSTREAM_TIMEOUT" if isinstance(exc, httpx.TimeoutException) else "UPSTREAM_CONNECTION_FAILED"
        else:
            if response.status_code < 400:
                try:
                    return response.json(), attempts
                except ValueError as exc:
                    # 2xx 인데 본문이 JSON 이 아니다. 재시도해도 같을 가능성이 높고,
                    # 무엇보다 여기서 그냥 터뜨리면 JSONDecodeError 가 타입 없이
                    # 호출자에게 올라가 UpstreamError 만 잡는 쪽이 놓친다.
                    # 계약("실패는 UpstreamError")을 지키기 위해 감싼다.
                    raise UpstreamError(
                        status=response.status_code,
                        detail=(
                            f"upstream returned {response.status_code} "
                            f"with non-JSON body: {type(exc).__name__}"
                        ),
                        attempts=attempts,
                    ) from exc
            last_status = response.status_code
            last_provider_code = provider_error_code(response)
            last_detail = f"upstream returned {response.status_code}: {response.text[:300]}"
            last_reason = ("UPSTREAM_RATE_LIMITED" if last_status == 429 else
                           "UPSTREAM_AUTH_FAILED" if last_status in (401, 403) else "UPSTREAM_FAILED")
            if response.status_code not in RETRYABLE_STATUS:
                raise UpstreamError(status=last_status, detail=last_detail, attempts=attempts,
                                    reason_code=last_reason, provider_code=last_provider_code)

        if attempts > max_retries:
            raise UpstreamError(status=last_status, detail=last_detail, attempts=attempts,
                                reason_code=last_reason, provider_code=last_provider_code)
        await sleep(_backoff_seconds(attempts))
