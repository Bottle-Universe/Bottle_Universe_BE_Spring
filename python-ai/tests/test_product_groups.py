"""같은 술 묶기(scripts.link_duplicate_products)와 묶음 좌표(scripts.backfill_product_flavors) 테스트."""
import sys
import unittest
from datetime import datetime
from decimal import Decimal
from unittest import mock

# CI 경량 환경에는 psycopg가 없다. 여기서는 DB를 쓰지 않는 함수만 확인한다.
try:
    import psycopg  # noqa: F401
except ImportError:
    sys.modules["psycopg"] = mock.MagicMock()

from scripts.backfill_product_flavors import place
from scripts.link_duplicate_products import Product, group_products, name_key


def _product(product_id: str, name: str, abv: str | None = None, observations: int = 0) -> Product:
    return Product(product_id, name, Decimal(abv) if abv else None, observations)


def _ids(products: list[Product]) -> list[list[str]]:
    return [[p.id for p in members] for members in group_products(products)]


class NameKeyTest(unittest.TestCase):
    def test_same_whisky_written_differently(self):
        cases = [
            ("Springbank, 18 year old", "Springbank 18"),
            ("The Glenlivet 12 Year Old", "Glenlivet 12yo"),
            ("Lagavulin 18 year old Fèis Ìle 2016 bottling", "Lagavulin 18 year old Feis Ile (2016 Release)"),
            ("Balvenie Tun 1509 (Batch 3)", "The Balvenie Tun 1509 (Batch #3)"),
            ("Murray McDavid (distilled at Macallan), 1990 vintage, 16 year old",
             "Murray McDavid 16 year old 1990 vintage (distilled at Macallan)"),
        ]
        for left, right in cases:
            with self.subTest(left=left):
                self.assertEqual(name_key(left), name_key(right))

    def test_different_whisky_with_similar_names(self):
        cases = [
            ("Macallan 12 year old", "Macallan 18 year old"),
            ("Balvenie Tun 1509 (Batch 3)", "Balvenie Tun 1509 (Batch 4)"),
            ("Highland Park 1990 (Cask #10146)", "Highland Park 1990 (Cask #10140)"),
            ("Johnnie Walker Black Label", "Johnnie Walker Black Label Islay Origin"),
        ]
        for left, right in cases:
            with self.subTest(left=left):
                self.assertNotEqual(name_key(left), name_key(right))


class GroupProductsTest(unittest.TestCase):
    def test_product_with_most_observations_represents_the_group(self):
        products = [
            _product("a", "Springbank, 18 year old", "46"), _product("b", "Springbank 18", observations=2),
            _product("c", "Springbank 10"),
        ]
        self.assertEqual(_ids(products), [["b", "a"]])

    def test_later_product_does_not_take_over_the_group(self):
        old = Product("whisky_wd_0070", "The Dalmore 1973 Vintage", None, created_at=datetime(2026, 11, 1))
        new = Product("whisky_0107", "Dalmore 1973 Vintage", Decimal(42), created_at=datetime(2026, 12, 26))
        self.assertEqual(_ids([new, old]), [["whisky_wd_0070", "whisky_0107"]])

    def test_different_abv_is_a_different_whisky(self):
        products = [
            _product("a", "GlenDronach 12 year old", "46", 1), _product("b", "GlenDronach, 12 year old", "46.00"),
            _product("c", "Glendronach 12 year old", "40"), _product("d", "Glendronach 12"),
        ]
        self.assertEqual(_ids(products), [["a", "b"]])

    def test_confirmed_pairs_join_whole_groups_and_skip_missing_products(self):
        products = [
            _product("a", "Glenfarclas 105", "60", 1), _product("b", "Glenfarclas, 105", "60"),
            _product("c", "Glenfarclas 105 Cask Strength"), _product("d", "Glenfarclas 15"),
        ]
        pairs = [("c", "a"), ("c", "b"), ("d", "missing")]
        self.assertEqual([[p.id for p in g] for g in group_products(products, pairs)], [["a", "b", "c"]])


class PlaceTest(unittest.TestCase):
    def test_group_shares_one_point_per_cluster(self):
        def row(group_id: str, cluster: str, value: float) -> dict:
            return {"group_id": group_id, "cluster": cluster, "vector": [value] * 14 + [value / 2]}

        rows = [row("a", "light", 1), row("a", "light", 1), row("a", "peat", 1), row("b", "light", 9), row("c", "light", 5)]
        points = place(rows, backend="pca")
        self.assertEqual(points[0], points[1])
        self.assertNotEqual(points[0], points[2])
        self.assertNotEqual(points[0], points[3])
        # 묶음에 상품이 몇 개든 다른 상품의 자리는 달라지지 않는다.
        self.assertEqual(points[3:], place(rows[1:], backend="pca")[2:])


if __name__ == "__main__":
    unittest.main()
