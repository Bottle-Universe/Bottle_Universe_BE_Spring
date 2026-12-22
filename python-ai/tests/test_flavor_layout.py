"""앱 별자리 좌표 배치(app.flavor_layout) 테스트. CI 경량 환경에 umap이 없어 PCA로 확인한다."""
import math
import random
import unittest

from app.flavor_layout import ANCHOR_SCALE, APP_CUBE, CLUSTER_ANCHORS, cluster_for, layout


def _vectors(count: int, seed: int = 1) -> list[list[float]]:
    rng = random.Random(seed)
    return [[rng.uniform(0, 10) for _ in range(15)] for _ in range(count)]


def _nearest_cluster(point: dict[str, float]) -> str:
    def distance(cluster: str) -> float:
        return math.dist(
            (point["x"], point["y"], point["z"]), [v * ANCHOR_SCALE for v in CLUSTER_ANCHORS[cluster][0]]
        )

    return min(CLUSTER_ANCHORS, key=distance)


class ClusterForTest(unittest.TestCase):
    def test_follows_app_keyword_order_and_defaults(self):
        cases = [
            ("whisky", "Peated malt finished in sherry casks", "peat"),
            ("whisky", "Oloroso SHERRY butt", "sherry"),
            ("whisky", "Notes of ginger and cream", "light"),
            ("wine", "Brut Rosé Pinot Noir", "spark"),
            ("wine", "Cabernet Sauvignon", "red"),
            ("wine", "Riesling", "white"),
            ("beer", "Imperial Stout", "stout"),
            ("beer", "", "lager"),
            ("sake", "Junmai Daiginjo", "ginjo"),
        ]
        for category, text, expected in cases:
            with self.subTest(category=category, text=text):
                self.assertEqual(cluster_for(category, text), expected)


class LayoutTest(unittest.TestCase):
    def test_every_cluster_stays_at_its_app_position_and_inside_bounds(self):
        clusters = [name for name in ("sherry", "light", "bourbon", "red", "white", "ginjo", "stout") for _ in range(30)]
        points = layout(clusters, _vectors(len(clusters)), backend="pca")
        self.assertTrue(all(abs(v) <= APP_CUBE for p in points for v in p.values()))
        matched = sum(_nearest_cluster(p) == c for p, c in zip(points, clusters))
        self.assertGreaterEqual(matched / len(clusters), 0.9)

    def test_out_of_range_anchor_still_spreads_on_every_axis(self):
        points = layout(["peat"] * 60, _vectors(60), backend="pca")
        for axis in ("x", "y", "z"):
            values = [p[axis] for p in points]
            self.assertLessEqual(max(values), APP_CUBE)
            self.assertGreater(max(values) - min(values), 0.5)
            self.assertLess(sum(v == APP_CUBE for v in values), 5)

    def test_similar_flavors_are_closer_than_different_ones(self):
        low, high = [1.0] * 15, [9.0] * 15
        vectors = [[v + d * 0.1 for v in base] for base in (low, high) for d in range(10)]
        points = [tuple(p.values()) for p in layout(["sherry"] * 20, vectors, backend="pca")]
        self.assertLess(math.dist(points[0], points[9]), math.dist(points[0], points[10]))

    def test_keeps_input_order_and_is_repeatable(self):
        clusters, vectors = ["red", "sherry"] * 20, _vectors(40)
        points = layout(clusters, vectors, backend="pca")
        self.assertEqual(points, layout(clusters, vectors, backend="pca"))
        self.assertTrue(all(_nearest_cluster(p) == c for p, c in zip(points, clusters)))

    def test_single_member_sits_on_the_anchor(self):
        self.assertEqual(layout(["light"], _vectors(1)), [{"x": 2.0, "y": -0.375, "z": -2.125}])

    def test_tiny_clusters_do_not_break_the_layout(self):
        for count in (2, 3):
            with self.subTest(count=count):
                points = layout(["ginjo"] * count, _vectors(count))
                self.assertEqual(len({tuple(p.values()) for p in points}), count)
                self.assertTrue(all(_nearest_cluster(p) == "ginjo" for p in points))

    def test_identical_vectors_share_the_anchor(self):
        self.assertEqual(layout(["light"] * 2, [[5.0] * 15] * 2), [{"x": 2.0, "y": -0.375, "z": -2.125}] * 2)

    def test_rejects_mismatched_lengths(self):
        with self.assertRaises(ValueError):
            layout(["light"], [])


if __name__ == "__main__":
    unittest.main()
