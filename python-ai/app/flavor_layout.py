"""앱 별자리(Flavor Universe) 좌표계에 맞춘 상품 3D 배치.

앱은 계열마다 정해 둔 중심에 병을 놓고, 서버 좌표가 있으면 그 좌표를 우선한다. 전체 상품을 UMAP 하나로
투영하면 축 방향이 임의라 앱의 계열 자리와 맞지 않는다. 그래서 계열 중심은 앱 값을 그대로 쓰고,
같은 계열 안에서의 위치만 15축 향미로 정한다.

`CLUSTER_ANCHORS`와 `cluster_for`는 Bottle_Universe_FE의 `src/data/bottles.ts`(CL)와
`src/data/adapter.ts`(clusterFor)에서 옮긴 값이다. 앱 쪽을 바꾸면 여기도 함께 바꾸고 다시 백필한다.
"""
from __future__ import annotations

from typing import Sequence

from app.embedder import FlavorEmbedder

APP_CUBE = 4.4  # UniverseEngine.flavPos가 좌표를 자르는 한계
ANCHOR_SCALE = 1.25  # 앱이 계열 중심에 곱하는 배율
OFFSET_RADIUS = 1.2  # 계열 중심에서 벗어나는 최대 거리(계열별 크기를 곱하기 전)
MIN_AXIS_ROOM = 0.6  # 중심이 한계 밖에 있는 계열(피트)도 이만큼은 펼쳐지게 한다
MIN_UMAP_SAMPLES = 40  # 이보다 작은 계열은 UMAP 이웃 그래프가 불안정해 PCA를 쓴다

# 계열: (중심, 크기)
CLUSTER_ANCHORS: dict[str, tuple[tuple[float, float, float], float]] = {
    "sherry": ((2.3, 0.5, 0.3), 1.0),
    "peat": ((4.3, -1.1, -1.4), 0.9),
    "light": ((1.6, -0.3, -1.7), 1.0),
    "bourbon": ((2.6, -1.7, 1.7), 0.8),
    "rum": ((3.2, 0.2, 2.0), 0.8),
    "belgian": ((0.9, 1.7, 1.1), 0.8),
    "hoppy": ((-0.9, 2.6, 2.2), 0.7),
    "stout": ((2.2, -0.4, 2.9), 0.7),
    "lager": ((0.2, 1.0, 0.4), 0.7),
    "ginjo": ((-3.7, 0.9, -0.9), 0.8),
    "junmai": ((-2.9, -0.7, 0.2), 0.6),
    "white": ((-2.4, 1.9, -1.9), 0.7),
    "red": ((0.6, -2.4, -0.5), 0.8),
    "spark": ((-1.9, 2.7, -1.6), 0.6),
}

# 주종: (순서대로 검사할 (계열, 키워드), 해당 없을 때의 계열)
# 앱의 위스키 규칙에는 진·데킬라·보드카·리큐르·브랜디도 있지만 "gin"이 "ginger"에, "cream"이 맛 묘사에
# 걸려 위스키를 다른 술 자리로 보내므로 옮기지 않았다.
_CLUSTER_RULES: dict[str, tuple[tuple[tuple[str, tuple[str, ...]], ...], str]] = {
    "whisky": (
        (
            ("peat", ("peat", "smok", "iodine", "maritime", "medicinal")),
            ("sherry", ("sherry", "raisin", "dried fruit", "fig", "dark fruit")),
            ("bourbon", ("bourbon", "rye", "corn", "charred")),
            ("rum", ("rum", "molasses", "tropical")),
        ),
        "light",
    ),
    "beer": (
        (
            ("stout", ("stout", "porter", "roast", "coffee")),
            ("hoppy", ("ipa", "hop", "pale ale")),
            ("belgian", ("belgian", "tripel", "dubbel", "quad", "saison", "abbey", "wit", "lambic", "sour")),
        ),
        "lager",
    ),
    "wine": (
        (
            ("spark", ("sparkling", "champagne", "prosecco", "brut", "moscato", "cava")),
            ("red", (
                "cabernet", "merlot", "syrah", "shiraz", "pinot noir", "malbec", "nebbiolo", "tempranillo",
                "zinfandel", "sangiovese", "red blend", "grenache", " red",
            )),
        ),
        "white",
    ),
    "sake": ((("ginjo", ("daiginjo", "ginjo")),), "junmai"),
}


def cluster_for(category: str, text: str) -> str:
    """앱의 clusterFor와 같은 순서로 키워드를 찾아 계열을 정한다. category는 영문 표준값."""
    rules, default = _CLUSTER_RULES[category]
    lowered = text.lower()
    return next((name for name, words in rules if any(w in lowered for w in words)), default)


def _local_offsets(vectors: list[Sequence[float]], backend: str) -> list[tuple[float, float, float]]:
    """한 계열의 향미 벡터를 반지름 1인 구 안의 3D 위치로 바꾼다."""
    import numpy as np

    if len(vectors) < 2:
        return [(0.0, 0.0, 0.0)] * len(vectors)
    chosen = backend if len(vectors) >= MIN_UMAP_SAMPLES else "pca"
    embedder = FlavorEmbedder(n_components=3, cube=1.0, scaling="isotropic", backend=chosen).fit(vectors)
    points = np.array([[p["x"], p["y"], p["z"]] for p in embedder.transform(vectors)])
    norms = np.linalg.norm(points, axis=1, keepdims=True)
    return [tuple(row) for row in points / np.maximum(norms, 1.0)]


def layout(clusters: Sequence[str], vectors: Sequence[Sequence[float]], backend: str = "umap") -> list[dict[str, float]]:
    """상품별 (계열, 15축 벡터)를 앱 좌표로 바꾼다. 입력 순서를 유지한다."""
    if len(clusters) != len(vectors):
        raise ValueError("clusters and vectors must have the same length")
    members: dict[str, list[int]] = {}
    for index, cluster in enumerate(clusters):
        members.setdefault(cluster, []).append(index)

    result: list[dict[str, float]] = [{} for _ in clusters]
    limit = APP_CUBE - MIN_AXIS_ROOM
    for cluster, indexes in members.items():
        anchor, size = CLUSTER_ANCHORS[cluster]
        center = [max(-limit, min(limit, value * ANCHOR_SCALE)) for value in anchor]
        radius = [min(OFFSET_RADIUS * size, APP_CUBE - abs(value)) for value in center]
        offsets = _local_offsets([vectors[i] for i in indexes], backend)
        for index, offset in zip(indexes, offsets):
            result[index] = {
                axis: round(float(center[k] + radius[k] * offset[k]), 3) for k, axis in enumerate(("x", "y", "z"))
            }
    return result
