"""빠진 상품 넣기(scripts.add_missing_products) 테스트."""
import csv
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

# CI 경량 환경에는 psycopg가 없다. 여기서는 DB 연결을 흉내 내어 확인한다.
try:
    import psycopg  # noqa: F401
except ImportError:
    sys.modules["psycopg"] = mock.MagicMock()

from scripts.add_missing_products import COLUMNS, add_products, run, to_product, words


def row(**values: str) -> dict[str, str]:
    return {**dict.fromkeys(COLUMNS, ""), **values}


class ToProductTest(unittest.TestCase):
    """처음 카탈로그를 넣은 서버가 실제 상품에 만들어 둔 값과 견준다. (긴 설명은 줄였다)"""

    def test_whisky(self):
        product = to_product(row(
            이름="Mackillop's Choice (distilled at Glen Ord), 21 year old, 1983 vintage", 카테고리="위스키",
            주종="싱글몰트 스카치", 주종_원문="Single Malt Scotch", 도수="43", 설명="the sherry cask aging is obvious",
        ))
        self.assertEqual(product["attributes"], {
            "producer": "Mackillop's Choice", "age": 21, "vintage": 1983, "cask": "sherry", "abv": 43.0,
        })
        self.assertEqual(product["brand"], "Mackillop's Choice")
        self.assertEqual(product["style_orig"], "Single Malt Scotch")
        self.assertEqual(product["search_tokens"], [
            "1983", "21", "aging", "at", "choice", "distilled", "glen", "is", "mackillop", "obvious", "ord", "s",
            "sherry", "vintage", "스카치", "싱글몰트",
        ])

    def test_wine(self):
        product = to_product(row(
            이름="Craggy Range 2007 Kidnappers Vineyard Chardonnay (Hawke's Bay)", 카테고리="와인", 주종="샤르도네",
            원산지_지역="Hawke's Bay", 도수="13.5", 설명="Imported by Kobrand.",
        ))
        self.assertEqual(product["attributes"], {
            "producer": "Craggy Range", "vintage": 2007, "varietal": "샤르도네", "region": "Hawke's Bay", "abv": 13.5,
        })
        self.assertEqual(product["search_text"], "2007 bay by chardonnay craggy hawke imported kidnappers kobrand "
                                                 "range s vineyard 샤르도네")

    def test_beer_and_sake(self):
        beer = to_product(row(이름="2", 카테고리="맥주", 주종="아메리칸 IPA", 원산지_지역="PA", 도수="7", 리뷰="Two (Hazy IPA)"))
        self.assertEqual(beer["attributes"], {"producer": "2", "style": "아메리칸 IPA", "abv": 7.0})
        self.assertEqual(beer["description"], "Two (Hazy IPA)")
        self.assertEqual(beer["doc_tokens"], "2 2 2 아메리칸 ipa 아메리칸 ipa pa two hazy ipa".split())

        sake = to_product(row(이름="獺祭", 카테고리="사케"))
        self.assertEqual(sake["attributes"], {"producer": "獺祭", "abv": None})

    def test_words_match_the_label_search(self):
        self.assertEqual(words("The 맥캘란 12 Year Old, Sherry Oak"), ["macallan", "12", "sherry", "oak"])


class AddProductsTest(unittest.TestCase):
    ROWS = [
        row(id="whisky_1", 이름="Ardbeg 10", 카테고리="위스키", 출처="reviews"),
        row(id="whisky_2", 이름="Ardbeg Uigeadail", 카테고리="위스키", 출처="reviews"),
        row(id="rum_1", 이름="Havana Club", 카테고리="증류주"),
    ]

    def test_adds_only_missing_products_of_supported_categories(self):
        conn = mock.MagicMock()
        conn.execute.return_value = [("whisky_1",)]
        result = add_products(conn, self.ROWS)
        self.assertEqual([product["id"] for product in result.added], ["whisky_2"])
        self.assertEqual((result.existing, result.unsupported), (1, 1))
        products, sources = (
            call.args[1] for call in conn.cursor.return_value.__enter__.return_value.executemany.call_args_list
        )
        self.assertEqual([product["name"] for product in products], ["Ardbeg Uigeadail"])
        self.assertEqual([source[:3] for source in sources], [("whisky_2", "reviews", "whisky_2")])

    def test_refreshes_word_counts_only_when_products_were_added(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "products.csv")
            with path.open("w", encoding="utf-8-sig", newline="") as file:
                writer = csv.DictWriter(file, COLUMNS)
                writer.writeheader()
                writer.writerows(self.ROWS)
            for existing, dry_run, refreshed in (
                ([], False, True),
                ([], True, False),
                ([("whisky_1",), ("whisky_2",)], False, False),
            ):
                with self.subTest(existing=existing, dry_run=dry_run), \
                        mock.patch("scripts.add_missing_products.psycopg.connect") as connect:
                    conn = connect.return_value.__enter__.return_value
                    conn.execute.return_value = existing
                    run("postgresql://test", path, dry_run)
                    statements = " ".join(call.args[0] for call in conn.execute.call_args_list)
                    self.assertEqual("REFRESH MATERIALIZED VIEW" in statements, refreshed)
                    self.assertEqual(conn.rollback.called, dry_run)


if __name__ == "__main__":
    unittest.main()
