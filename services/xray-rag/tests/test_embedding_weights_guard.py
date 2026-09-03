"""가중치가 이미지에 없으면 mock 으로 가리지 않고 즉시 실패해야 한다.

2026-09-03 NAT 없는 EKS 에서 첫 /infer 가 9분 넘게 매달렸다. torchvision 이
가중치를 인터넷에서 받으러 나갔기 때문이다. 그 다운로드를 막고 나면 다음 함정이
factory 의 fallback 이다 - build 가 None 을 돌리면 mock 임베더로 조용히 바뀌어
유사 사례 검색이 틀린 채 200 을 낸다. 이 테스트는 그 두 가지를 함께 지킨다:
네트워크로 나가지 않고, mock 으로 떨어지지도 않는다.
"""
from __future__ import annotations

import os

import pytest

torch = pytest.importorskip("torch")
pytest.importorskip("torchvision")


def test_missing_checkpoint_raises_instead_of_mock(tmp_path, monkeypatch: pytest.MonkeyPatch) -> None:
    # 비어 있는 캐시 디렉터리를 가리킨다. torch.hub.get_dir() 은 호출 시점에 읽는다.
    monkeypatch.setenv("TORCH_HOME", str(tmp_path))
    assert os.path.isdir(str(tmp_path))

    from app.ml.torch_embedding_model import WeightsMissingError, build_torch_embedding_model

    with pytest.raises(WeightsMissingError) as exc:
        build_torch_embedding_model(dim=1024, image_size=256)

    # 메시지에 경로와 고치는 곳이 드러나야 한다. 파드 로그 한 줄로 원인이 보이게.
    msg = str(exc.value)
    assert "densenet121" in msg
    assert "Dockerfile" in msg
    # 네트워크로 나가지 않았다는 증거: partial 다운로드 파일이 생기지 않았다.
    ckpt_dir = tmp_path / "hub" / "checkpoints"
    assert not ckpt_dir.exists() or not any(ckpt_dir.iterdir())
