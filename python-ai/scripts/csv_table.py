"""상품 CSV를 읽는다. 조금이라도 모호하면 DB를 바꾸기 전에 멈춘다."""
from __future__ import annotations

import csv
from collections.abc import Sequence
from pathlib import Path


def read_table(path: Path, columns: Sequence[str]) -> list[dict[str, str]]:
    """`columns`만 골라 읽는다. 첫 열은 상품 ID이고 두 번 나오면 안 된다.

    따옴표가 닫히지 않았거나 칸 수가 다른 줄은 값이 옆 칸으로 밀린 것이다. 그대로 넣으면 다른 이름을 덮어쓴다.
    """
    with path.open(encoding="utf-8-sig", newline="") as file:
        reader = csv.reader(file, strict=True)
        try:
            header = next(reader, [])
            wrong = [column for column in columns if header.count(column) != 1]
            if wrong:
                raise ValueError(f"columns must appear exactly once: {', '.join(wrong)}")
            rows = []
            for cells in reader:
                if not cells:
                    continue
                if len(cells) != len(header):
                    raise ValueError(f"line {reader.line_num}: {len(cells)} cells instead of {len(header)}")
                row = dict(zip(header, cells))
                rows.append({column: row[column] for column in columns})
        except csv.Error as error:
            raise ValueError(f"line {reader.line_num}: {error}") from error
    seen: set[str] = set()
    for row in rows:
        product_id = row[columns[0]]
        if not product_id or product_id != product_id.strip() or product_id in seen:
            raise ValueError(f"empty, padded or duplicate {columns[0]}: {product_id!r}")
        seen.add(product_id)
    return rows
