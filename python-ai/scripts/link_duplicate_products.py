"""출처만 다른 같은 위스키를 찾아 `product_groups`(V9)에 묶는다.

    DATABASE_URL=postgresql://bottle:bottle@localhost:55432/bottle_universe \
    python -m scripts.link_duplicate_products --dry-run

묶인 상품은 향미 평가를 함께 쓴다. 실행할 때마다 전체를 한 트랜잭션에서 다시 만들며, 실행한 뒤에는
`scripts.backfill_product_flavors`로 좌표도 다시 계산한다. 되돌리려면 `product_groups`를 비우고 백필한다.

잘못 묶으면 다른 술의 점수가 섞이므로 이름과 도수가 맞거나 사람이 확인한 것(`CONFIRMED_PAIRS`)만 묶는다.
와인·맥주·사케는 묶어도 점수가 생기는 상품이 거의 없고, 맥주는 양조장만 다른 동명 제품이 많아 다루지 않는다.
"""
from __future__ import annotations

import argparse
import os
import re
import unicodedata
from collections import defaultdict
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from typing import Iterable

import psycopg

LINK_ADVISORY_LOCK_KEY = 6142826
CATEGORY = "위스키"

# 출처마다 붙이거나 빼는 말. 숫자와 나머지 단어는 하나라도 다르면 다른 술로 본다.
_IGNORED_WORDS = frozenset(
    "a an and at bottled bottling cask casks distilled edition from in no number of old release released the "
    "vintage whiskey whisky year years yo yr yrs".split()
)

# 단어가 조금 달라 규칙으로는 못 묶지만, 사람이 목록을 보고 같은 술로 확인한 상품 (2026-12-22)
CONFIRMED_PAIRS: tuple[tuple[str, str], ...] = (
    ("jpwhisky_040", "jpwhisky_009"),  # Nikka Whisky From The Barrel Gift Pack = Nikka Whisky From The Barrel
    ("whisky_wp_0327", "whisky_0261"),  # Mackinlay's Shackleton Rare Old Highland Malt Whisky = Mackinlay’s Rare Old Highland whisky
    ("whisky_wp_0233", "whisky_0475"),  # Glenmorangie Ealanta = Glenmorangie Ealanta Private Edition
    ("whisky_0779", "whisky_0982"),  # Chivas Regal 25 year old = Chivas, 25 year old
    ("whisky_wp_0316", "whisky_1093"),  # Longrow Red 11 Fresh Port Cask = Longrow Red 11 year old Port Cask
    ("whisky_wp_0258", "whisky_1295"),  # Jura Superstition = Isle of Jura Superstition
    ("whisky_1915", "whisky_1342"),  # Lord Elcho 15 year old = Wemyss Lord Elcho 15 year old
    ("whisky_wd_0459", "whisky_1360"),  # The Famous Grouse Smoky Black = The Black Grouse
    ("whisky_wp_0204", "whisky_1481"),  # Glenfarclas 105 Cask Strength = Glenfarclas 105
    ("whisky_wp_0259", "whisky_1733"),  # Isle of Skye 8 Ian Macleod = Isle of Skye, 8 year old
    ("whisky_wp_0034", "whisky_2088"),  # Ardmore Traditional Cask Peated = Ardmore Traditional Cask
    ("whisky_2049", "whisky_2122"),  # Inchmurrin Madeira Finish = Inchmurrin Madeira Wood Finish
    ("whisky_wp_0301", "whisky_wd_0012"),  # Laphroaig 25 Cask Strength 2008 = Laphroaig 25 year old (2008 Edition)
    ("whisky_wp_0228", "whisky_wd_0080"),  # Glenlivet 25 = Glenlivet XXV 25 year old
    ("whisky_0872", "whisky_wd_0132"),  # Laphroaig Original Cask Strength, 10 year old = Laphroaig Original Cask 10 year old
    ("whisky_wd_0519", "whisky_wd_0132"),  # Laphroaig Original Cask Strength 10 year old = Laphroaig Original Cask 10 year old
    ("whisky_wp_0287", "whisky_wd_0170"),  # Kirkland Signature 20 Speyside Sherry Cask Finish = Kirkland 20 year old Sherry Cask Finish Speyside
    ("whisky_wp_0322", "whisky_wd_0230"),  # Macallan 18 Sherry = The Macallan 18 year old Sherry Oak
    ("whisky_0534", "whisky_wd_0327"),  # Douglas Laing Big Peat = Big Peat
    ("whisky_0536", "whisky_wd_0334"),  # Rare Cask Reserves Blended Reserve 26 year old = William Grant Rare Cask Reserves Blended Reserve 26 year old
    ("whisky_0631", "whisky_wd_0434"),  # The Dalmore 1973 aged 38 years = The Dalmore 1973 38 year old
    ("whisky_0758", "whisky_wd_0443"),  # Bruichladdich Port Charlotte PC12 = Port Charlotte PC12
    ("whisky_1186", "whisky_wd_0650"),  # Bruichladdich Port Charlotte Scottish Barley = Port Charlotte Scottish Barley
    ("whisky_wp_0320", "whisky_wd_0695"),  # Macallan 12 Sherry = Macallan 12 year old Sherry Oak
    ("whisky_1200", "whisky_wd_0732"),  # The Arran Malt, Single Bourbon Cask, (Cask#1801), 1996 Vintage = Arran Single Bourbon Cask (Cask 1801) 1996 Vintage
    ("whisky_1201", "whisky_wd_0733"),  # The Arran Malt, Pomerol Wine Cask Finish (Limited Edition) = Arran Pomerol Wine Cask Finish (Limited Edition)
    ("whisky_1423", "whisky_wd_0782"),  # The Arran Malt, Single Sherry Cask, (Cask#69), 1998 Vintage = Arran Single Sherry Cask (Cask 69) 1998 Vintage
    ("whisky_1510", "whisky_wd_0792"),  # Lagavulin 12 year old Special Release 2012 = Lagavulin 12 year old (Diageo Special Releases 2012)
    ("whisky_2168", "whisky_wd_0837"),  # MacQueen’s 3 year old = MacQueens of Scotland 3 year old
    ("whisky_2218", "whisky_wd_0934"),  # The Arran Malt, 12 year old = Arran 12 year old
    ("whisky_2233", "whisky_wd_0935"),  # Robert Burns Single Malt = Arran Robert Burns Single Malt
    ("whisky_2242", "whisky_wp_0419"),  # Tomintoul, 'With a peaty tang' = Tomintoul Peaty Tang
    ("whisky_wd_0811", "whisky_wp_0419"),  # Tomintoul With A Peaty Tang = Tomintoul Peaty Tang
    ("whisky_wd_0937", "whisky_wp_0419"),  # Tomintoul 'With a peaty tang' = Tomintoul Peaty Tang
    ("whisky_wp_0439", "whisky_wp_0438"),  # Woodford Reserve Distiller's Select = Woodford Reserve
    # 빠져 있던 위스키를 넣고 확인한 상품 (2026-12-26)
    ("whisky_0017", "whisky_0177"),  # Chivas, 18 year old = Chivas Regal 18 year old
    ("whisky_0027", "whisky_wd_0009"),  # Glenfarclas 1968 Vintage, 43% ABV = Glenfarclas 1968 Vintage
    ("whisky_0071", "whisky_wp_0308"),  # Laphroaig Triple Wood = Laphroaig Triplewood
    ("whisky_0107", "whisky_wd_0070"),  # Dalmore 1973 Vintage Gonzalez Byass Sherry Cask Finish, 42% ABV = The Dalmore 1973 Vintage Gonzalez Byass Sherry Cask Finish
    ("whisky_0137", "whisky_wd_0082"),  # Port Ellen, 30 year old (2009 Release), 57.7%, = Port Ellen, 30 year old (2009 Release)
    ("whisky_0206", "whisky_1269"),  # Glenglassaugh 37 year old = Glenglassaugh Aged 37 Years
    ("whisky_0208", "whisky_wd_0158"),  # Glengoyne 30 year old = Glengoyne 30 year old (2017 Edition)
)


@dataclass(frozen=True)
class Product:
    id: str
    name: str
    abv: Decimal | None
    observations: int = 0
    created_at: datetime = datetime.min


def name_key(name: str) -> tuple[str, ...]:
    """표기 차이(대소문자·악센트·문장부호·어순·"year old")를 없앤 이름."""
    text = unicodedata.normalize("NFKD", name.lower().replace("ø", "o").replace("æ", "ae"))
    text = "".join(c for c in text if not unicodedata.combining(c))
    text = re.sub(r"['’‘`]", "", text)
    text = re.sub(r"(\d+)\s*(?:yo|yrs?)\b", r"\1 ", text)
    return tuple(sorted(w for w in re.findall(r"[^\W_]+", text) if w not in _IGNORED_WORDS))


def _same_name_groups(products: list[Product]) -> list[list[Product]]:
    """이름과 도수가 같은 상품끼리 묶는다. 혼자인 상품도 한 묶음으로 돌려준다."""
    by_name: dict[tuple[str, ...], list[Product]] = defaultdict(list)
    for product in products:
        by_name[name_key(product.name) or (product.id,)].append(product)

    groups = []
    for same_name in by_name.values():
        by_abv: dict[Decimal | None, list[Product]] = defaultdict(list)
        for product in same_name:
            by_abv[product.abv].append(product)
        # 도수를 모르는 상품은 도수가 한 가지뿐일 때만 어느 술인지 정할 수 있다.
        if len(by_abv.keys() - {None}) <= 1:
            groups.append(same_name)
        else:
            unknown = by_abv.pop(None, [])
            groups += [*by_abv.values(), *([product] for product in unknown)]
    return groups


def group_products(
    products: Iterable[Product], confirmed_pairs: Iterable[tuple[str, str]] = CONFIRMED_PAIRS
) -> list[list[Product]]:
    """같은 술끼리 묶는다. 각 묶음의 첫 상품이 대표이고, 혼자인 상품은 빠진다.

    향미 평가 수가 같으면 먼저 등록한 상품이 대표다. 나중에 넣은 상품이 이미 쓰던 ID를 대신하지 않게 한다.
    """
    group_of = {product.id: group for group in _same_name_groups(list(products)) for product in group}
    for left, right in confirmed_pairs:
        # 비활성화되거나 삭제된 상품은 건너뛴다.
        if left not in group_of or right not in group_of or group_of[left] is group_of[right]:
            continue
        absorbed = group_of[right]
        group_of[left].extend(absorbed)
        for product in absorbed:
            group_of[product.id] = group_of[left]

    unique = {id(group): group for group in group_of.values() if len(group) > 1}
    ranked = [
        sorted(group, key=lambda p: (-p.observations, p.created_at, p.abv is None, p.id)) for group in unique.values()
    ]
    return sorted(ranked, key=lambda group: group[0].id)


def fetch_products(conn: psycopg.Connection) -> list[Product]:
    rows = conn.execute(
        """
        SELECT p.id, p.name, p.abv,
               (SELECT COUNT(*) FROM flavor_observations fo WHERE fo.product_id = p.id), p.created_at
        FROM products p
        WHERE p.is_active = true AND p.category = %s
        """,
        (CATEGORY,),
    ).fetchall()
    return [Product(*row) for row in rows]


def run(database_url: str, dry_run: bool = False) -> list[list[Product]]:
    with psycopg.connect(database_url) as conn:
        conn.read_only = dry_run
        if not dry_run:
            conn.execute("SELECT pg_advisory_xact_lock(%s)", (LINK_ADVISORY_LOCK_KEY,))
        groups = group_products(fetch_products(conn))
        if not dry_run:
            conn.execute("DELETE FROM product_groups")
            with conn.cursor() as cur:
                cur.executemany(
                    "INSERT INTO product_groups (product_id, group_id) VALUES (%s, %s)",
                    [(member.id, members[0].id) for members in groups for member in members],
                )
    return groups


def main() -> None:
    parser = argparse.ArgumentParser(description="Link duplicate whisky products so they share flavor data")
    parser.add_argument("--dry-run", action="store_true", help="print the groups without writing to the database")
    args = parser.parse_args()
    groups = run(os.environ["DATABASE_URL"], args.dry_run)
    if args.dry_run:
        for members in groups:
            print(" || ".join(f"{p.id} {p.name} [{p.abv or '?'}] obs={p.observations}" for p in members))
    gained = sum(p.observations == 0 for members in groups if members[0].observations for p in members)
    action = "Found (not written)" if args.dry_run else "Linked"
    print(f"{action} {len(groups)} groups, {sum(map(len, groups))} products; {gained} products gain flavor data")


if __name__ == "__main__":
    main()
