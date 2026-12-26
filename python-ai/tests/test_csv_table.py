"""상품 CSV 읽기(scripts.csv_table) 테스트."""
import tempfile
import unittest
from pathlib import Path

from scripts.csv_table import read_table


class ReadTableTest(unittest.TestCase):
    def _read(self, text: str) -> list[dict[str, str]]:
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder, "table.csv")
            path.write_text(text, encoding="utf-8")
            return read_table(path, ("id", "name"))

    def test_reads_only_the_requested_columns(self):
        self.assertEqual(
            self._read('\ufeffname,memo,id\r\n"Ardbeg ""10"", 46%","두\n줄",a\r\n獺祭,,b\r\n\r\n'),
            [{"id": "a", "name": 'Ardbeg "10", 46%'}, {"id": "b", "name": "獺祭"}],
        )

    def test_stops_when_the_file_is_ambiguous(self):
        for reason, text in {
            "빈 파일": "",
            "빠진 열": "id,memo\na,1\n",
            "두 번 나온 열": "id,name,name\na,獺祭,\n",
            "모자란 칸": "id,name\na\n",
            "남는 칸": "id,name\na,獺祭,닷사이\n",
            "닫히지 않은 따옴표": 'id,name\na,"獺祭\nb,久保田\n',
            "따옴표 뒤의 글자": 'id,name\na,"獺祭"23\n',
            "빈 ID": "id,name\n,獺祭\n",
            "앞뒤에 공백이 있는 ID": "id,name\n a,獺祭\n",
            "두 번 나온 ID": "id,name\na,獺祭\na,久保田\n",
        }.items():
            with self.subTest(reason), self.assertRaises(ValueError):
                self._read(text)


if __name__ == "__main__":
    unittest.main()
