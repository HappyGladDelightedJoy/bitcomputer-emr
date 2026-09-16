"""게이트웨이 호출 본문(payload/헤더/URL)과 실패 시 계약을 검증한다.

Task 7 리뷰 IMPORTANT 4: 기존 테스트는 `_invoke_gateway_json` 을 통째로
monkeypatch 해서 실제로 무엇이 보내지는지 검증하지 않았다. 그 결과
`X-LLM-Caller` 헤더 삭제, temperature/max_tokens 재도입(중복 금지 위반),
`raise_for_status()` 삭제, HTTP 502→500 오격, 모델 하드코딩, `rstrip('/')`
누락, `/health` 필드 삭제, 에러 핸들러를 "3건 지어내기"로 통째로 바꾸는 것까지
전부 테스트 스위트를 통과했다. 이 파일은 `httpx.MockTransport` 로 실제 요청을
가로채 (a) 유선 계약과 (b) 실패 계약을 검증한다.

prescription_api 모듈은 로드 시 ARANGO_PASSWORD 를 요구하므로(env_check),
다른 테스트 파일과 동일하게 import 전에 stub 모드로 고정한다.
"""
import json
import logging
import os

os.environ.setdefault("ARANGO_PASSWORD", "test-only-not-used")
os.environ["LLM_PROVIDER"] = "stub"
os.environ.pop("GOOGLE_API_KEY", None)

import httpx  # noqa: E402
import pytest  # noqa: E402

import prescription_api as pa  # noqa: E402

_REAL_HTTPX_CLIENT = httpx.Client


def _install_transport(monkeypatch, handler):
    """httpx.Client 생성을 가로채 MockTransport 를 주입한다.

    prescription_api.py 는 매 호출마다 `httpx.Client(timeout=...)` 를 새로 만들기
    때문에, 실제 네트워크 없이 요청을 가로채려면 이 지점을 대체해야 한다.
    """

    def _factory(*args, **kwargs):
        kwargs["transport"] = httpx.MockTransport(handler)
        return _REAL_HTTPX_CLIENT(*args, **kwargs)

    monkeypatch.setattr(httpx, "Client", _factory)


def _success_response(content_obj) -> httpx.Response:
    return httpx.Response(
        200,
        json={"choices": [{"message": {"content": json.dumps(content_obj, ensure_ascii=False)}}]},
    )


# 아래 _real_request 의 top_rx 는 후보 1건이다. 응답 길이는 조회가 확정한
# slate 길이와 같아야 하므로(설계 §3.2) 모델 답도 1건이다 — 예전처럼 남는
# 두 칸을 "미기재" 로 채우면 파서가 정당하게 거부한다.
_FAKE_PRESCRIPTIONS = {
    "prescriptions": [
        {"rank": 1, "name": "아목시실린캡슐", "prescription_code": "A001", "dosage": "1일 3회", "reason": "발열"},
    ]
}


def _real_request(**overrides):
    defaults = dict(
        patient_id="p-gw-1",
        symptoms="발열",
        history="특이사항 없음",
        top_rx=[{"처방명": "아목시실린캡슐", "처방코드": "A001"}],
        fetch_top_rx_from_arango=False,
        fetch_cohort_rx_from_arango=False,
    )
    defaults.update(overrides)
    return pa.PrescriptionRecommendRequest(**defaults)


# ---------------------------------------------------------------------------
# (a) 유선 계약(wire contract)
# ---------------------------------------------------------------------------


def test_gateway_request_wire_contract(monkeypatch):
    """경로 /v1/chat/completions, X-LLM-Caller 헤더, payload 키가 정확히
    {model, response_format, messages} 뿐이고 temperature/top_p/max_tokens 가
    없는지, model 이 LLM_MODEL 과 일치하는지 확인한다."""
    captured: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["path"] = request.url.path
        captured["headers"] = request.headers
        captured["json"] = json.loads(request.content)
        return _success_response({"choices": "unused"})

    _install_transport(monkeypatch, handler)
    # 끝에 슬래시를 붙여 rstrip('/') 이 실제로 적용되는지도 같이 검증한다.
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1/")

    pa._invoke_gateway_json("system-prompt", "user-prompt", "openai.gpt-5.6-luna")

    assert captured["path"] == "/v1/chat/completions"
    assert captured["headers"].get("x-llm-caller") == "prescription-api"
    assert "authorization" not in captured["headers"]  # N9 (GC-7): 게이트웨이가 자격증명을 갖는다

    payload = captured["json"]
    assert set(payload.keys()) == {"model", "response_format", "messages"}
    assert payload["model"] == "openai.gpt-5.6-luna"
    assert payload["response_format"] == {"type": "json_object"}
    assert payload["messages"] == [
        {"role": "system", "content": "system-prompt"},
        {"role": "user", "content": "user-prompt"},
    ]


def test_gateway_payload_model_follows_llm_model_env_not_hardcoded(monkeypatch):
    """payload 의 model 은 호출자가 넘긴 값(=LLM_MODEL) 을 그대로 실어야 한다.

    하드코딩된 잘못된 모델 문자열로 바뀌는 변이를 잡기 위한 테스트."""
    captured: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["json"] = json.loads(request.content)
        return _success_response({"choices": "unused"})

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    pa._invoke_gateway_json("s", "u", "some-distinctive-model-id")

    assert captured["json"]["model"] == "some-distinctive-model-id"


def test_recommend_real_mode_sends_llm_model_env_as_wire_model(monkeypatch):
    """recommend() 를 통째로 실행했을 때도 게이트웨이로 나가는 model 이
    os.environ['LLM_MODEL'] 과 정확히 일치하는지 확인한다(req.model 무관)."""
    captured: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["json"] = json.loads(request.content)
        return _success_response(_FAKE_PRESCRIPTIONS)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_MODEL", "openai.gpt-5.6-luna")

    resp = pa.recommend(_real_request(model="gemini-2.5-flash"), x_prescription_eval_trace=None)

    assert captured["json"]["model"] == "openai.gpt-5.6-luna"
    assert resp.llmStatus == "real"


# ---------------------------------------------------------------------------
# (b) 실패 계약(failure contract) — IMPORTANT 1 / IMPORTANT 4
# ---------------------------------------------------------------------------


def test_gateway_502_raises_http_exception_502(monkeypatch):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            502,
            json={"error": {"type": "upstream_error", "upstreamStatus": 401, "attempts": 3}},
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 502


@pytest.mark.parametrize(
    "upstream_status,attempts",
    [(401, 1), (400, 1), (429, 3)],
)
def test_gateway_502_detail_carries_upstream_status_and_attempts(monkeypatch, upstream_status, attempts):
    """상류 401/400/429 가 전부 동일 문자열로 뭉개지면 안 된다(IMPORTANT 1).

    게이트웨이는 이미 상류 응답을 걷어내고 upstreamStatus/attempts 만 구조화해
    돌려주므로(GC-7 충족됨), 그 값을 detail 에 그대로 실어 운영자가 로그
    타임스탬프로 대조하지 않아도 되게 한다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            502,
            json={
                "error": {
                    "type": "upstream_error",
                    "upstreamStatus": upstream_status,
                    "attempts": attempts,
                }
            },
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    detail = exc_info.value.detail
    assert f"upstreamStatus={upstream_status}" in detail
    assert f"attempts={attempts}" in detail


def test_gateway_502_different_upstream_statuses_produce_different_details(monkeypatch):
    """리뷰어가 관찰한 핵심 증상: 401/429/타임아웃이 전부
    '게이트웨이 호출 실패: status=502' 로 동일하게 뭉개졌었다."""

    def make_handler(upstream_status, attempts):
        def handler(request: httpx.Request) -> httpx.Response:
            return httpx.Response(
                502,
                json={
                    "error": {
                        "type": "upstream_error",
                        "upstreamStatus": upstream_status,
                        "attempts": attempts,
                    }
                },
            )

        return handler

    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    details = []
    for upstream_status, attempts in [(401, 1), (429, 3)]:
        _install_transport(monkeypatch, make_handler(upstream_status, attempts))
        with pytest.raises(pa.HTTPException) as exc_info:
            pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")
        details.append(exc_info.value.detail)

    assert details[0] != details[1]


def test_gateway_502_logs_upstream_body(monkeypatch, caplog):
    """exc.response.text 가 로그에서 사라지면 안 된다(IMPORTANT 1의 핵심 결함).

    게이트웨이 본문은 이미 상류 응답을 걷어낸 구조화된 값이라 로그에 실어도
    안전하다(GC-7)."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            502,
            json={"error": {"type": "upstream_error", "upstreamStatus": 429, "attempts": 2}},
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with caplog.at_level(logging.ERROR, logger="prescription_api"):
        with pytest.raises(pa.HTTPException):
            pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert "429" in caplog.text
    assert "upstream_error" in caplog.text


def test_recommend_real_mode_propagates_gateway_failure_instead_of_fabricating(monkeypatch):
    """GC-2 핵심: 게이트웨이 장애를 삼키고 지어낸 처방을 llmStatus="real" 로
    내보내면 안 된다. recommend() 전체 경로에서 502가 그대로 올라와야 한다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            502,
            json={"error": {"type": "upstream_error", "upstreamStatus": 500, "attempts": 3}},
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa.recommend(_real_request(), x_prescription_eval_trace=None)

    assert exc_info.value.status_code == 502


def test_gateway_connect_timeout_raises_502_with_reason_preserved(monkeypatch):
    """IMPORTANT 5: ``except httpx.HTTPStatusError`` 만 테스트가 덮고 있어서,
    타임아웃/커넥션 실패/(200이지만 형식이 깨진) 응답이 모두 떨어지는
    ``except Exception`` 분기(그 시점 기준 315~317줄)는 무커버리지였다.

    이 분기의 detail 이 ``f"...: {exc}"`` 형태를 유지하는지(사유가 사라지지
    않는지) 확인한다 — ``{exc}`` 를 지우는 변이를 잡는다."""

    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectTimeout("timed out", request=request)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 502
    assert "timed out" in exc_info.value.detail


def test_recommend_real_mode_propagates_connect_timeout_instead_of_fabricating(monkeypatch):
    """IMPORTANT 5 의 핵심: 게이트웨이 컨테이너 재기동 중 커넥션이 거부되는
    상황이 재현 가능한 시나리오다(리뷰어 확인). ``except Exception`` 분기를
    "지어낸 처방 3건 반환" 으로 바꾼 변이를 이 테스트가 잡아야 한다 — 이
    경로가 무커버리지였을 때는 그 변이로도 37개 전부 통과했다."""

    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused", request=request)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa.recommend(_real_request(), x_prescription_eval_trace=None)

    assert exc_info.value.status_code == 502
    assert "refused" in exc_info.value.detail


def test_gateway_502_non_json_body_falls_back_to_raw_text_in_detail(monkeypatch):
    """IMPORTANT 5: 상류가 502 를 주면서 JSON 이 아닌 본문(HTML 에러 페이지 등)을
    돌려주면, ``error_body`` 파싱이 실패해 ``detail += f" body={body}"`` 폴백으로
    빠져야 한다. 이 폴백 라인을 지우는 변이를 잡는다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(502, text="<html><body>Bad Gateway</body></html>")

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 502
    assert "body=" in exc_info.value.detail
    assert "Bad Gateway" in exc_info.value.detail


# ---------------------------------------------------------------------------
# IMPORTANT 2 — req.model / req.temperature 가 무시될 때 흔적을 남긴다
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "llm_provider,expected_trace_model",
    [
        ("real", "openai.gpt-5.6-luna"),
        ("stub", "stub"),
    ],
)
def test_recommend_traces_ignored_request_model_and_temperature(
    monkeypatch, llm_provider, expected_trace_model
):
    """MINOR 8: ignored_kwargs 는 stub/real 어느 분기로 가든 req.model/req.temperature
    로부터 동일하게 계산된다(583~596줄, 분기 진입 이전). CI/evals 는
    LLM_PROVIDER=stub 로 돌기 때문에, stub 분기의 **ignored_kwargs 가 빠지는 회귀는
    real 분기만 테스트해서는 못 잡는다 — 실제로 stub 분기에서만 지워도 37개
    전부 통과했다(리뷰 확인됨). real 분기에서 지우면 1개 실패(대조군)."""

    def handler(request: httpx.Request) -> httpx.Response:
        return _success_response(_FAKE_PRESCRIPTIONS)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", llm_provider)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_MODEL", "openai.gpt-5.6-luna")

    req = _real_request(model="gemini-2.5-flash", temperature=0.9)

    resp = pa.recommend(req, x_prescription_eval_trace="true")

    llm_generate = next(t for t in resp.toolTrace if t["tool"] == "llm_generate")
    assert llm_generate["model"] == expected_trace_model, "trace 의 model 은 실제로 실행된 분기를 반영해야 한다"
    assert llm_generate.get("ignoredRequestModel") == "gemini-2.5-flash"
    assert llm_generate.get("ignoredTemperature") == 0.9


def test_recommend_does_not_flag_ignored_fields_when_absent(monkeypatch):
    """req.model/temperature 를 아예 안 보내면 ignored* 필드도 없어야 한다(노이즈 방지)."""

    def handler(request: httpx.Request) -> httpx.Response:
        return _success_response(_FAKE_PRESCRIPTIONS)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_MODEL", "openai.gpt-5.6-luna")

    resp = pa.recommend(_real_request(), x_prescription_eval_trace="true")

    llm_generate = next(t for t in resp.toolTrace if t["tool"] == "llm_generate")
    assert "ignoredRequestModel" not in llm_generate
    assert "ignoredTemperature" not in llm_generate


# ---------------------------------------------------------------------------
# /health 계약 — llm_gateway_configured 삭제 변이를 잡는다
# ---------------------------------------------------------------------------


def test_health_reports_llm_gateway_configured(monkeypatch):
    from fastapi.testclient import TestClient

    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    client = TestClient(pa.app)
    body = client.get("/health").json()
    assert "llm_gateway_configured" in body
    assert body["llm_gateway_configured"] is True


def test_health_default_model_matches_wire_model_from_same_env(monkeypatch):
    """최종 리뷰 IMPORTANT 2: prescription_api.py 는 /health(구 DEFAULT_MODEL,
    import 시점) 와 recommend()(호출 시점 os.environ.get) 가 LLM_MODEL 을 각각
    따로 읽고 있어서, /health 가 보고하는 default_model 이 실제로 게이트웨이에
    실리는 model 과 어긋날 수 있었다. _default_llm_model() 로 단일화한다 —
    monkeypatch.setenv 가 "import 이후"에 일어나므로, import 시점 상수를 쓰면
    이 테스트가 실패한다."""
    from fastapi.testclient import TestClient

    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_MODEL", "distinct-model-for-test-xyz")

    client = TestClient(pa.app)
    body = client.get("/health").json()

    assert body["default_model"] == "distinct-model-for-test-xyz"


# ---------------------------------------------------------------------------
# 최종 리뷰 IMPORTANT 2 — certificate_api.py 에만 있고 이 파일에는 이관되지
# 않았던 가드: LLM_GATEWAY_TIMEOUT_SECONDS 파싱 실패 / 200 이지만 형식이 깨진
# 본문
# ---------------------------------------------------------------------------


def test_gateway_uses_llm_gateway_timeout_seconds_env(monkeypatch):
    """timeout 이 하드코딩되지 않고 LLM_GATEWAY_TIMEOUT_SECONDS 를 반영해야 한다.

    LLM_TIMEOUT_SECONDS(게이트웨이 1회 시도당 타임아웃) 와 이름이 겹치면 안
    된다 — 겹치면 운영자가 게이트웨이 타임아웃만 바꿔도 이 호출자의 총
    대기시간이 함께 바뀌어 재시도가 무의미해진다."""
    captured_kwargs: dict = {}

    def handler(request: httpx.Request) -> httpx.Response:
        return _success_response({"prescriptions": []})

    def _factory(*args, **kwargs):
        captured_kwargs.update(kwargs)
        kwargs["transport"] = httpx.MockTransport(handler)
        return _REAL_HTTPX_CLIENT(*args, **kwargs)

    monkeypatch.setattr(httpx, "Client", _factory)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "37")

    pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert captured_kwargs.get("timeout") == 37.0


def test_gateway_invalid_gateway_timeout_env_raises_clean_error_not_500(monkeypatch):
    """LLM_GATEWAY_TIMEOUT_SECONDS 가 숫자가 아니면 try 밖에서 ValueError 가
    그대로 터져 트레이스백이 노출된 500 이 나가면 안 된다 — 깔끔한
    HTTPException(503) 으로 바뀌어야 한다. MockTransport 를 설치해 파싱이
    실패하지 않는 한 handler 가 절대 호출되지 않게 한다(핸들러가 불리면 파싱
    실패가 503 으로 떨어지지 않고 실제 요청 경로까지 흘러갔다는 뜻)."""

    def handler(request: httpx.Request) -> httpx.Response:
        raise AssertionError(
            "LLM_GATEWAY_TIMEOUT_SECONDS 파싱이 실패하면 httpx.Client 자체가 "
            "생성되지 않아야 한다"
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")
    monkeypatch.setenv("LLM_GATEWAY_TIMEOUT_SECONDS", "not-a-number")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 503


@pytest.mark.parametrize(
    "body,description",
    [
        ({"choices": [{"message": {"content": None}}]}, "content-null"),
        ({"choices": [{"message": {"content": ""}}]}, "content-empty-string"),
        ({"choices": [{"message": {"content": "   \n\t"}}]}, "content-whitespace-only"),
        ({"choices": [{"message": {"content": {"text": "x"}}}]}, "content-non-string-dict"),
        ({"choices": [{"message": {"content": 42}}]}, "content-non-string-number"),
        ({"choices": [{"message": {"content": ["a", "b"]}}]}, "content-non-string-list"),
    ],
)
def test_gateway_200_malformed_body_raises_502_not_fabricated(monkeypatch, body, description):
    """HTTP 200 이지만 본문 형식이 깨져 있으면, "None"/빈 문자열/딕셔너리를
    str() 로 뭉갠 값을 진짜 처방 추천 JSON 으로 반환하면 안 된다 — 502 로
    떨어져야 한다. 이 가드가 없으면 downstream 의 parse_prescriptions_llm_response
    가 던지는 예외로 우연히 502 가 나가긴 하지만(GC-2 관점에서 "운 좋게
    fail-closed"), 사유가 "빈 본문을 돌려주었습니다" 대신 JSON 파싱 실패로
    뒤바뀐다 — 운영자가 원인을 오진하게 된다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json=body)

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 502, description
    detail = exc_info.value.detail
    content = body["choices"][0]["message"]["content"]
    # 로그 위생(node Collector 전 정리): content 원문(모델 출력, 환자 이름이 섞일 수 있다)은
    # detail 과 job last_error 에 싣지 않는다. 행을 구분하는 type·length 만 남긴다.
    assert f"type={type(content).__name__}" in detail, description
    if isinstance(content, str):
        assert f"length={len(content)}" in detail, description
    else:
        assert "length=n/a" in detail, description
    if content not in (None, ""):
        assert repr(content) not in detail, description


def test_gateway_200_zero_width_space_only_content_raises_502_not_fabricated(monkeypatch):
    """content 가 U+200B(zero-width space) 하나뿐이면 str.strip() 을 그대로
    통과해 llmStatus="real" 인 "진짜" 처방 추천으로 새어나간다 — blank 판정
    전에 zero-width 문자를 지워서 이 케이스를 502 로 닫는다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"choices": [{"message": {"content": "​"}}]})

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa._invoke_gateway_json("s", "u", "openai.gpt-5.6-luna")

    assert exc_info.value.status_code == 502


def test_recommend_real_mode_content_null_does_not_produce_fake_prescriptions(monkeypatch):
    """게이트웨이가 200 과 함께 content: null 을 돌려주면, recommend() 전체
    경로에서 502 가 그대로 올라와야 한다 — llmStatus="real" 인 지어낸 처방이
    나가면 안 된다(GC-2)."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"choices": [{"message": {"content": None}}]})

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with pytest.raises(pa.HTTPException) as exc_info:
        pa.recommend(_real_request(), x_prescription_eval_trace=None)

    assert exc_info.value.status_code == 502


def test_recommend_parse_failure_does_not_log_model_text(monkeypatch, caplog):
    """모델 원문은 증상·처방 문장을 되풀이한다. 파싱이 실패해도 로그에는 길이만 남는다."""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200, json={"choices": [{"message": {"content": "MODEL-TEXT-SENTINEL 형식 아님"}}]}
        )

    _install_transport(monkeypatch, handler)
    monkeypatch.setenv("LLM_PROVIDER", "real")
    monkeypatch.setenv("LLM_GATEWAY_BASE_URL", "http://llm-gateway:8003/v1")

    with caplog.at_level(logging.ERROR, logger="prescription_api"):
        with pytest.raises(pa.HTTPException) as exc_info:
            pa.recommend(_real_request(), None)

    assert exc_info.value.status_code == 502
    assert "SENTINEL" not in caplog.text
    assert "rawLength=" in caplog.text
