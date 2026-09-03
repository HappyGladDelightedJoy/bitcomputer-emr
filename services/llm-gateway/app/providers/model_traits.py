"""모델별 특성표.

같은 Bedrock Converse API 를 쓰더라도 **모델마다 받는 것과 내는 것이 다르다.**
그 차이를 코드 곳곳의 `if "nova" in model` 로 흩뿌리지 않고 여기 한 곳에 모은다.
모델을 바꾸는 것은 환경변수 한 줄이어야 하고, 그때 바뀌는 것은 이 표의 한 행이다.

**왜 접두 매칭인가.** 같은 계열은 같은 규약을 쓰고, 버전이 올라가도 계열 접두는
유지된다(`anthropic.claude-*`, `amazon.nova-*`). 교차 리전 프로파일은 앞에
`global.` / `apac.` / `us.` 가 붙으므로 그것을 먼저 벗겨낸 뒤 본다.

**모르는 모델은 막지 않는다.** 기본 특성으로 태우되 그 사실을 note 에 남긴다.
새 모델이 나왔다고 게이트웨이가 멈추면 안 되고, 조용히 틀린 파라미터를 보내는
것도 안 된다 - 둘 사이의 답이 "태우되 기록한다" 다(GC-2).
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Dict, Optional, Tuple

# 교차 리전 추론 프로파일 접두. 모델 계열을 판정하기 전에 벗긴다.
_PROFILE_PREFIXES = ("global.", "apac.", "us.", "eu.", "in.", "apne1.")


@dataclass(frozen=True)
class ModelTraits:
    """한 모델 계열이 Converse 에서 어떻게 동작하는가."""

    family: str

    # top_k 를 어디에 싣는가.
    #
    # Converse 의 `inferenceConfig` 에는 topK 가 없다. 모델별 추가 필드
    # (`additionalModelRequestFields`)로 가는데 그 안의 경로가 계열마다 다르다:
    #   Anthropic  {"top_k": N}
    #   Nova       {"inferenceConfig": {"topK": N}}
    # None 이면 이 계열은 top_k 를 받지 않는다 - 드롭하고 기록한다.
    top_k_path: Optional[Tuple[str, ...]] = None

    # 응답 content 블록에 추론(reasoningContent)이 섞여 나오는가.
    #
    # gpt-oss 계열이 그렇다. `content[0]` 이 텍스트가 아니라 추론이라
    # 첫 블록만 읽으면 None 이 나온다 - 실제로 겪었다(2026-09-02).
    # True 면 파서가 text 를 가진 블록만 모은다.
    emits_reasoning: bool = False

    # 출력 토큰 상한. 호출자가 더 큰 값을 보내면 여기로 깎고 기록한다.
    max_output_tokens: int = 4096

    # temperature 와 top_p 를 함께 보내도 되는가.
    #
    # Anthropic 은 둘 중 하나만 쓰기를 권한다. 함께 보내면 거부하지는 않지만
    # 결과가 예측하기 어려워진다. 우리는 top_p 를 드롭하고 기록한다.
    allows_temperature_with_top_p: bool = True


_DEFAULT = ModelTraits(family="unknown")

# 계열별 규약. 키는 프로파일 접두를 벗긴 모델 ID 의 접두다.
_TABLE: Dict[str, ModelTraits] = {
    # Claude. 추론 블록은 확장 사고를 켰을 때만 나오는데, 켜지 않아도
    # 파서가 text 블록만 모으는 것이 안전하므로 True 로 둔다.
    "anthropic.claude": ModelTraits(
        family="anthropic",
        top_k_path=("top_k",),
        emits_reasoning=True,
        max_output_tokens=8192,
        allows_temperature_with_top_p=False,
    ),
    # Nova. topK 가 additionalModelRequestFields 안의 inferenceConfig 로 간다 -
    # 최상위 inferenceConfig 와 이름이 같아 헷갈리기 쉽다.
    "amazon.nova": ModelTraits(
        family="nova",
        top_k_path=("inferenceConfig", "topK"),
        emits_reasoning=False,
        max_output_tokens=5120,
    ),
    # OpenAI 오픈웨이트. 추론을 항상 앞에 낸다.
    #
    # max_output_tokens 를 크게 잡는 이유: 추론 토큰이 이 한도를 같이 먹는다.
    # 작게 주면 추론만 하다 stopReason=max_tokens 로 끝나고 최종 텍스트가
    # 아예 없다. 실제로 32 토큰으로 시험했을 때 그렇게 끝났다(2026-09-02).
    "openai.gpt-oss": ModelTraits(
        family="openai-oss",
        top_k_path=None,
        emits_reasoning=True,
        max_output_tokens=8192,
    ),
}


def strip_profile_prefix(model_id: str) -> str:
    """교차 리전 프로파일 접두를 벗긴다. `global.amazon.nova-pro` -> `amazon.nova-pro`."""
    for p in _PROFILE_PREFIXES:
        if model_id.startswith(p):
            return model_id[len(p):]
    return model_id


def traits_for(model_id: str) -> Tuple[ModelTraits, bool]:
    """모델 ID 로 특성을 찾는다.

    Returns:
        (특성, 표에서 찾았는지 여부). 못 찾으면 기본 특성과 False - 호출자가
        그 사실을 note 로 남긴다.
    """
    bare = strip_profile_prefix(model_id)
    for prefix, traits in _TABLE.items():
        if bare.startswith(prefix):
            return traits, True
    return _DEFAULT, False


def put_nested(target: Dict[str, Any], path: Tuple[str, ...], value: Any) -> None:
    """중첩 경로에 값을 넣는다. 중간 dict 가 없으면 만든다."""
    node = target
    for key in path[:-1]:
        node = node.setdefault(key, {})
    node[path[-1]] = value
