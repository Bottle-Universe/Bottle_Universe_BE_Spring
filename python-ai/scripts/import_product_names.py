"""CSV에 적은 한글·영문 이름을 `products`(V10)에 넣는다.

    DATABASE_URL=postgresql://bottle:bottle@localhost:55432/bottle_universe \
    python -m scripts.import_product_names names.csv --dry-run

CSV 열은 `product_id,name,name_ko,name_en,aliases`이고, `aliases`는 ` | `로 나눈다. 원어 이름인 `name`은 바꾸지 않고
엉뚱한 상품에 넣지 않으려는 확인용으로만 쓴다. DB의 이름과 다르면 그 줄은 건너뛰고 알려 준다.
CSV에 있는 상품만 바꾸며, 빈칸은 이름을 지운다는 뜻이다. 같은 파일을 여러 번 넣어도 결과는 같다.
"""
from __future__ import annotations

import argparse
import os
from dataclasses import dataclass, field
from pathlib import Path

import psycopg

from scripts.csv_table import read_table

COLUMNS = ("product_id", "name", "name_ko", "name_en", "aliases")
ALIAS_SEPARATOR = "|"


@dataclass(frozen=True)
class ProductName:
    product_id: str
    name: str
    name_ko: str | None
    name_en: str | None
    aliases: tuple[str, ...] = ()


@dataclass
class ImportResult:
    changed: int = 0
    unchanged: int = 0
    missing: list[ProductName] = field(default_factory=list)
    renamed: list[tuple[ProductName, str]] = field(default_factory=list)


def read_names(path: Path) -> list[ProductName]:
    return [
        ProductName(
            product_id=row["product_id"],
            name=row["name"],
            name_ko=row["name_ko"].strip() or None,
            name_en=row["name_en"].strip() or None,
            aliases=tuple(alias.strip() for alias in row["aliases"].split(ALIAS_SEPARATOR) if alias.strip()),
        )
        for row in read_table(path, COLUMNS)
    ]


def import_names(conn: psycopg.Connection, names: list[ProductName]) -> ImportResult:
    result = ImportResult()
    current = {
        row[0]: row[1:]
        for row in conn.execute(
            # 원어 이름을 확인한 뒤 이름을 넣기 전에 상품이 바뀌지 않게 잠근다.
            "SELECT id, name, name_ko, name_en, name_aliases FROM products WHERE id = ANY(%s) FOR NO KEY UPDATE",
            ([name.product_id for name in names],),
        )
    }
    changes = []
    for name in names:
        if name.product_id not in current:
            result.missing.append(name)
            continue
        db_name, *db_labels = current[name.product_id]
        if db_name != name.name:
            result.renamed.append((name, db_name))
            continue
        aliases = list(name.aliases) or None
        if db_labels == [name.name_ko, name.name_en, aliases]:
            result.unchanged += 1
            continue
        changes.append((name.name_ko, name.name_en, aliases, name.product_id))
    with conn.cursor() as cur:
        cur.executemany(
            "UPDATE products SET name_ko = %s, name_en = %s, name_aliases = %s WHERE id = %s",
            changes,
        )
    result.changed = len(changes)
    return result


def run(database_url: str, path: Path, dry_run: bool = False) -> ImportResult:
    names = read_names(path)
    with psycopg.connect(database_url) as conn:
        result = import_names(conn, names)
        if dry_run:
            conn.rollback()
        elif result.changed:
            # 바뀐 상품이 전체의 일부라 통계가 저절로 갱신되지 않는다. 갱신해야 이름순 인덱스를 쓴다.
            conn.execute("ANALYZE products")
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description="Import Korean and English product names from a CSV file")
    parser.add_argument("csv", type=Path)
    parser.add_argument("--dry-run", action="store_true", help="check the file against the database without writing")
    args = parser.parse_args()
    result = run(os.environ["DATABASE_URL"], args.csv, args.dry_run)
    for name in result.missing:
        print(f"skipped {name.product_id}: no such product ({name.name})")
    for name, db_name in result.renamed:
        print(f"skipped {name.product_id}: the database has {db_name!r}, not {name.name!r}")
    action = "Would change" if args.dry_run else "Changed"
    skipped = len(result.missing) + len(result.renamed)
    print(f"{action} {result.changed} products, {result.unchanged} already up to date, {skipped} skipped")


if __name__ == "__main__":
    main()
