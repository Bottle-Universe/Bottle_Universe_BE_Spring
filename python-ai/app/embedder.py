"""15-dimensional flavor vector -> 3D Flavor Universe coordinates (port of Bottle_Universe_BE).

Supports loading both native `app.embedder.FlavorEmbedder` pickles and legacy
`bottleuniverse.flavor.embedder.FlavorEmbedder` pickles via a safe custom Unpickler.
"""
from __future__ import annotations

import os
import pickle
from typing import Any, Sequence


class FlavorEmbedder:
    """15D flavor vector <-> 3D coordinate projection with isotropic/anisotropic cube scaling."""

    def __init__(
        self,
        n_components: int = 3,
        cube: float = 4.0,
        scaling: str = "isotropic",
        n_neighbors: int = 15,
        min_dist: float = 0.1,
        seed: int = 42,
        backend: str = "auto",
    ):
        self.n_components = n_components
        self.cube = float(cube)
        self.scaling = scaling
        self.n_neighbors = n_neighbors
        self.min_dist = min_dist
        self.seed = seed
        self.backend = backend
        self._reducer: Any = None
        self._used_backend: str | None = None
        self._scale_center: Any = None
        self._scale_factor: Any = None

    @property
    def is_fitted(self) -> bool:
        return self._reducer is not None and self._scale_center is not None

    @property
    def info(self) -> dict[str, Any]:
        return {
            "fitted": self.is_fitted,
            "backend": self._used_backend,
            "scaling": self.scaling,
            "cube": self.cube,
            "n_components": self.n_components,
        }

    def fit(self, matrix: Sequence[Sequence[float]]) -> "FlavorEmbedder":
        import numpy as np

        X = np.asarray(matrix, dtype=float)
        if X.ndim != 2 or X.shape[0] < 2:
            raise ValueError("fit requires a 2D matrix with at least 2 rows")
        self._reducer, self._used_backend = self._make_reducer(X.shape[0], X.shape[1])
        emb = self._reducer.fit_transform(X)
        self._fit_scale(emb)
        return self

    def transform(self, vectors: Sequence[Sequence[float]] | Sequence[float]) -> list[dict[str, float]]:
        import numpy as np

        if not self.is_fitted:
            raise RuntimeError("embedder is not fitted")
        X = np.asarray(vectors, dtype=float)
        if X.ndim == 1:
            X = X[None, :]
        emb = self._reducer.transform(X)
        scaled = self._apply_scale(emb)
        return [self._to_xyz(row) for row in scaled]

    def transform_one(self, vector: Sequence[float]) -> dict[str, float]:
        return self.transform([vector])[0]

    def _make_reducer(self, n_samples: int, n_features: int):
        if self.backend in ("auto", "umap"):
            try:
                import umap  # type: ignore

                nn = max(2, min(self.n_neighbors, n_samples - 1))
                reducer = umap.UMAP(
                    n_components=self.n_components,
                    n_neighbors=nn,
                    min_dist=self.min_dist,
                    init="random",
                    random_state=self.seed,
                )
                return reducer, "umap"
            except Exception:
                if self.backend == "umap":
                    raise
        from sklearn.decomposition import PCA

        k = max(1, min(self.n_components, n_samples, n_features))
        return PCA(n_components=k, random_state=self.seed), "pca"

    def _fit_scale(self, emb) -> None:
        import numpy as np

        emb = np.asarray(emb, dtype=float)
        lo = emb.min(axis=0)
        hi = emb.max(axis=0)
        self._scale_center = (lo + hi) / 2.0
        if self.scaling == "isotropic":
            span = float(np.abs(emb - self._scale_center).max())
            self._scale_factor = (self.cube / span) if span > 1e-9 else 0.0
        elif self.scaling == "anisotropic":
            half = (hi - lo) / 2.0
            half[half < 1e-9] = 1.0
            self._scale_factor = self.cube / half
        else:
            raise ValueError(f"unknown scaling: {self.scaling}")

    def _apply_scale(self, emb):
        import numpy as np

        emb = np.asarray(emb, dtype=float)
        scaled = (emb - self._scale_center) * self._scale_factor
        # PCA on fewer samples than n_components yields fewer axes; the scale was fitted on those axes only.
        if scaled.shape[1] < self.n_components:
            pad = np.zeros((scaled.shape[0], self.n_components - scaled.shape[1]))
            scaled = np.hstack([scaled, pad])
        return np.clip(scaled, -self.cube, self.cube)

    def _to_xyz(self, row) -> dict[str, float]:
        keys = ("x", "y", "z")
        return {keys[i]: round(float(row[i]), 3) for i in range(min(3, len(row)))}

    def save(self, path: str) -> None:
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        with open(path, "wb") as f:
            pickle.dump(self, f)

    @classmethod
    def load(cls, path: str) -> "FlavorEmbedder":
        class _CompatUnpickler(pickle.Unpickler):
            def find_class(self, module: str, name: str):
                if module == "bottleuniverse.flavor.embedder" and name == "FlavorEmbedder":
                    return FlavorEmbedder
                return super().find_class(module, name)

        with open(path, "rb") as f:
            obj = _CompatUnpickler(f).load()
        if not isinstance(obj, cls):
            raise TypeError("Loaded pickle is not a FlavorEmbedder instance")
        return obj
