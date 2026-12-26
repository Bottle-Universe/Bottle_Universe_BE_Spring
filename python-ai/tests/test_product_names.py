"""한글·영문 이름 넣기(scripts.import_product_names) 테스트."""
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

from scripts.import_product_names import ProductName, import_names, read_names

HEADER = "product_id,name,name_ko,name_en,aliases\n"


class ReadNamesTest(unittest.TestCase):
    def _read(self, text: str) -> list[ProductName]:
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "names.csv")
            path.write_text(text, encoding="utf-8")
            return read_names(path)

    def test_reads_excel_csv_with_aliases_and_blanks(self):
        names = self._read("\ufeff" + HEADER + "sake_1,獺祭,닷사이,Dassai,다사이 | だっさい\nsake_2,ん,,N,\n")
        self.assertEqual(names, [
            ProductName("sake_1", "獺祭", "닷사이", "Dassai", ("다사이", "だっさい")),
            ProductName("sake_2", "ん", None, "N", ()),
        ])


class ImportNamesTest(unittest.TestCase):
    def test_changes_only_products_whose_original_name_matches(self):
        conn = mock.MagicMock()
        conn.execute.return_value = [
            ("sake_1", "獺祭", None, None, None),
            ("sake_2", "久保田", "쿠보타", "Kubota", ["구보타"]),
            ("sake_3", "다른 술", None, None, None),
        ]
        result = import_names(conn, [
            ProductName("sake_1", "獺祭", "닷사이", "Dassai", ("다사이",)),
            ProductName("sake_2", "久保田", "쿠보타", "Kubota", ("구보타",)),
            ProductName("sake_3", "八海山", "핫카이산", "Hakkaisan"),
            ProductName("sake_4", "없는 술", "이름", "Name"),
        ])
        changes = conn.cursor.return_value.__enter__.return_value.executemany.call_args.args[1]
        self.assertEqual(changes, [("닷사이", "Dassai", ["다사이"], "sake_1")])
        self.assertEqual((result.changed, result.unchanged), (1, 1))
        self.assertEqual([name.product_id for name in result.missing], ["sake_4"])
        self.assertEqual([(name.product_id, db_name) for name, db_name in result.renamed], [("sake_3", "다른 술")])


if __name__ == "__main__":
    unittest.main()
