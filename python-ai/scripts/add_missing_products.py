"""통합 데이터셋 CSV에서 DB에 없는 상품만 골라 `products`에 넣는다.

    DATABASE_URL=postgresql://bottle:bottle@localhost:55432/bottle_universe \
    python -m scripts.add_missing_products products.csv --dry-run

CSV 열은 카탈로그를 처음 만든 통합 데이터셋과 같다(`COLUMNS`). 이미 있는 상품은 바꾸지 않으므로 같은 파일을 여러 번
넣어도 된다. 속성과 검색 단어는 처음 카탈로그를 넣은 FastAPI 서버와 같은 규칙으로 만든다. 단어 규칙은 라벨에서 읽은
글자와 맞춰 보는 Spring `TextNormalizer`와도 같아야 한다.

넣은 뒤에는 `scripts.link_duplicate_products`로 같은 술을 묶고 `scripts.import_product_names`로 이름을 넣는다.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
from dataclasses import dataclass, field
from pathlib import Path

import psycopg

from scripts.csv_table import read_table

COLUMNS = (
    "id", "이름", "카테고리", "주종", "주종_원문", "원산지_국가", "원산지_지역", "도수", "설명", "리뷰", "출처",
)
CATEGORIES = ("위스키", "와인", "맥주", "사케")

_AGE = re.compile(r"(\d{1,2})\s*(?:year old|years old|year|yr|yo|y\.o\.|년)", re.I)
_YEAR = re.compile(r"\b(18\d{2}|19\d{2}|20\d{2})\b")
_CASKS = (
    "sherry", "bourbon", "port", "oloroso", "pedro ximenez", "px", "madeira", "rum", "virgin oak", "first fill",
    "double wood", "doublewood", "triple wood", "cognac", "marsala", "sauternes",
)
_SAKE_GRADES = (
    "純米大吟醸", "純米吟醸", "特別純米", "純米", "大吟醸", "吟醸", "特別本醸造", "本醸造",
    "준마이다이긴조", "다이긴조", "긴조", "준마이",
)
_WORD_ALIASES = {
    "맥캘란": "macallan", "글렌피딕": "glenfiddich", "라프로익": "laphroaig", "발베니": "balvenie",
    "글렌리벳": "glenlivet", "글렌리벴": "glenlivet", "라가불린": "lagavulin", "아드벡": "ardbeg",
    "하이랜드파크": "highland park", "셰리": "sherry", "버번": "bourbon", "피트": "peat", "glenfidich": "glenfiddich",
}
_NOISE_WORDS = frozenset(
    "single malt scotch whisky whiskey the of aged years year old yo distillery reserve limited edition cask "
    "strength bottled highland speyside".split()
)


@dataclass
class AddResult:
    added: list[dict] = field(default_factory=list)
    existing: int = 0
    unsupported: int = 0


def words(text: str) -> list[str]:
    """검색에 쓰는 단어. Spring `TextNormalizer.tokens`와 같다."""
    cleaned = re.sub(r"[^\w\s]", " ", text.lower())
    aliased = " ".join(_WORD_ALIASES.get(word, word) for word in cleaned.split())
    return [word for word in aliased.split() if word not in _NOISE_WORDS]


def attributes_of(category: str, name: str, description: str, variety: str, region: str) -> dict:
    """이름과 설명에서 생산자·숙성 연수·빈티지처럼 따로 적히지 않은 속성을 읽는다."""
    head = re.split(r"[,(]", name)[0]
    if category == "와인":
        head = _YEAR.split(head)[0]
    attributes: dict = {"producer": name.strip() if category == "사케" else re.split(r"\s+\d", head)[0].strip()}
    year = _YEAR.search(name)
    text = f"{name} {description}"
    if category == "위스키":
        age = _AGE.search(name) or _AGE.search(description)
        if age:
            attributes["age"] = int(age[1])
        if year:
            attributes["vintage"] = int(year[1])
        cask = next((cask for cask in _CASKS if cask in text.lower()), None)
        if cask:
            attributes["cask"] = cask
    elif category == "와인":
        if year:
            attributes["vintage"] = int(year[1])
        if variety:
            attributes["varietal"] = variety
        in_name = re.search(r"\(([^)]+)\)", name)
        attributes["region"] = in_name[1].strip() if in_name else region
    elif category == "맥주" and variety:
        attributes["style"] = variety
    elif category == "사케":
        grade = next((grade for grade in _SAKE_GRADES if grade in text), None)
        if grade:
            attributes["grade"] = grade
    return attributes


def to_product(row: dict[str, str]) -> dict:
    """CSV 한 줄을 `products` 한 줄로 바꾼다."""
    name, category, variety, region = row["이름"].strip(), row["카테고리"], row["주종"], row["원산지_지역"]
    description = row["설명"] or row["리뷰"]
    attributes = attributes_of(category, name, row["설명"], variety, region)
    attributes["abv"] = float(row["도수"]) if row["도수"] else None
    brand = attributes["producer"]

    def joined(*keys: str) -> str:
        return " ".join(str(attributes.get(key) or "") for key in keys)

    doc_tokens = words(
        f"{name} {brand} {joined('producer', 'cask', 'varietal', 'style', 'grade')} {variety} {region} {description}"
    )
    search_tokens = sorted({*doc_tokens, *words(f"{name} {brand} {joined('producer', 'age', 'vintage')}")})
    return {
        "id": row["id"],
        "name": name,
        "brand": brand,
        "category": category,
        "variety": variety,
        "style_orig": row["주종_원문"],
        "abv": attributes["abv"],
        "country": row["원산지_국가"],
        "region": region,
        "description": description,
        "attributes": attributes,
        "source": row["출처"],
        "doc_tokens": doc_tokens,
        "search_tokens": search_tokens,
        "search_text": " ".join(search_tokens),
    }


def add_products(conn: psycopg.Connection, rows: list[dict[str, str]]) -> AddResult:
    """DB에 없는 상품과 그 출처(원본 CSV 줄)를 넣는다."""
    result = AddResult()
    existing = {id_ for id_, in conn.execute("SELECT id FROM products WHERE id = ANY(%s)", ([r["id"] for r in rows],))}
    sources = []
    for row in rows:
        if row["id"] in existing:
            result.existing += 1
        elif row["카테고리"] not in CATEGORIES:
            result.unsupported += 1
        else:
            result.added.append(to_product(row))
            sources.append(row)
    with conn.cursor() as cur:
        cur.executemany(
            """
            INSERT INTO products (id, name, brand, category, variety, style_orig, abv, country, region, description,
                                  attributes, source, doc_tokens, search_tokens, search_text)
            VALUES (%(id)s, %(name)s, %(brand)s, %(category)s, %(variety)s, %(style_orig)s, %(abv)s, %(country)s,
                    %(region)s, %(description)s, %(attributes)s::jsonb, %(source)s, %(doc_tokens)s, %(search_tokens)s,
                    %(search_text)s)
            """,
            [{**product, "attributes": json.dumps(product["attributes"], ensure_ascii=False)}
             for product in result.added],
        )
        cur.executemany(
            """
            INSERT INTO product_sources (product_id, source_name, source_key, content_hash, attributes)
            VALUES (%s, %s, %s, %s, %s::jsonb)
            """,
            [(row["id"], row["출처"], row["id"], _content_hash(row), json.dumps(row, ensure_ascii=False))
             for row in sources],
        )
    return result


def _content_hash(row: dict[str, str]) -> str:
    canonical = json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode()).hexdigest()


def run(database_url: str, path: Path, dry_run: bool = False) -> AddResult:
    rows = read_table(path, COLUMNS)
    with psycopg.connect(database_url) as conn:
        result = add_products(conn, rows)
        if dry_run:
            conn.rollback()
        elif result.added:
            # 라벨 인식은 단어가 나오는 상품 수로 단어의 무게를 정한다.
            conn.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY product_term_stats")
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description="Add products that are missing from the catalog")
    parser.add_argument("csv", type=Path)
    parser.add_argument("--dry-run", action="store_true", help="check the file against the database without writing")
    args = parser.parse_args()
    result = run(os.environ["DATABASE_URL"], args.csv, args.dry_run)
    if args.dry_run:
        for product in result.added:
            print(f"{product['id']} {product['name']} [{product['abv'] or '?'}]")
    action = "Would add" if args.dry_run else "Added"
    print(f"{action} {len(result.added)} products, {result.existing} already in the catalog, "
          f"{result.unsupported} skipped (unsupported category)")


if __name__ == "__main__":
    main()
