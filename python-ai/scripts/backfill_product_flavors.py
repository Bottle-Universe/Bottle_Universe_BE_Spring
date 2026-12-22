"""향미 평가가 있는 상품의 앱 별자리 좌표를 계산해 `flavor_models`와 `product_flavors`(V4)에 채운다.

    DATABASE_URL=postgresql://bottle:bottle@localhost:55432/bottle_universe \
    python -m scripts.backfill_product_flavors --version anchored-v1 --dry-run

좌표는 `app.flavor_layout`의 앱 계열 자리를 따른다. 임의 벡터용 모델 파일은 만들지 않으므로 python-ai를
재시작할 필요가 없다. 같은 술로 묶인 상품(`product_groups`, V9)은 평가를 합쳐 계산하고 평가가 없는 쪽에도
좌표를 채우므로, 묶음을 바꾸면 다시 실행한다. `product_flavors`는 파생 데이터라 실행할 때마다 전체를 한 트랜잭션에서 교체한다.

예전 백필이 만든 `flavor_embedder.pkl`이 남아 있으면 `/flavor/position`이 다른 좌표계의 값을 돌려준다.
그 파일을 지우고 python-ai를 재시작해야 409(`flavor_space_not_built`)로 돌아간다.
"""
from __future__ import annotations

import argparse
import json
import os
from collections import Counter

import psycopg

from app.flavor_layout import APP_CUBE, cluster_for, layout
from app.main import AXES, BASELINES, CATEGORY_ALIASES

BACKFILL_ADVISORY_LOCK_KEY = 6142825


def _product_text(variety: str | None, description: str | None, name: str | None, attributes: dict | None) -> str:
    """앱의 productToCandidate가 계열 판정에 쓰는 문자열과 같은 재료를 잇는다."""
    values = " ".join(str(v) for v in (attributes or {}).values() if v is not None)
    return " ".join(part for part in (variety, description, name, values) if part)


def fetch_rows(conn: psycopg.Connection) -> list[dict]:
    avg_cols = ", ".join(f"AVG(fo.{ax})" for ax in AXES)
    records = conn.execute(
        f"""
        WITH members AS (
            SELECT p.id, COALESCE(g.group_id, p.id) AS group_id
            FROM products p
            LEFT JOIN product_groups g ON g.product_id = p.id
            WHERE p.is_active = true
        ), scored AS (
            SELECT m.group_id, {avg_cols}
            FROM flavor_observations fo
            JOIN members m ON m.id = fo.product_id
            GROUP BY m.group_id
        )
        SELECT p.id, p.category, p.variety, p.description, p.name, p.attributes, scored.*
        FROM scored
        JOIN members m ON m.group_id = scored.group_id
        JOIN products p ON p.id = m.id
        ORDER BY p.id
        """
    ).fetchall()
    rows = []
    for product_id, category, variety, description, name, attributes, group_id, *averages in records:
        canonical = CATEGORY_ALIASES.get((category or "").strip().lower())
        known = sum(value is not None for value in averages)
        if canonical is None or known == 0:
            continue
        scores = {ax: None if v is None else round(float(v), 2) for ax, v in zip(AXES, averages)}
        rows.append({
            "id": product_id,
            "group_id": group_id,
            "cluster": cluster_for(canonical, _product_text(variety, description, name, attributes)),
            "scores": scores,
            "vector": [
                float(base) if scores[ax] is None else scores[ax] for ax, base in zip(AXES, BASELINES[canonical])
            ],
            "coverage": round(known / len(AXES), 3),
        })
    return rows


def place(rows: list[dict], backend: str = "umap") -> list[dict[str, float]]:
    """상품별 좌표. 같은 묶음은 한 점으로 계산해 같은 자리에 둔다.

    앱은 상품마다 자기 설명으로 계열을 정하므로, 묶음 안에서 계열이 갈리면 계열별로 한 점씩 둔다.
    """
    points: dict[tuple[str, str], list[float]] = {}
    for row in rows:
        points.setdefault((row["group_id"], row["cluster"]), row["vector"])
    placed = layout([cluster for _, cluster in points], list(points.values()), backend)
    by_point = dict(zip(points, placed))
    return [by_point[row["group_id"], row["cluster"]] for row in rows]


def run_backfill(database_url: str, version: str, dry_run: bool = False) -> Counter:
    # 계산하는 동안 트랜잭션을 열어 두지 않도록 읽기와 쓰기 연결을 나눈다.
    with psycopg.connect(database_url) as conn:
        conn.read_only = True
        rows = fetch_rows(conn)
    if not rows:
        raise RuntimeError("No active product has flavor observations")
    coordinates = place(rows)
    counts = Counter(r["cluster"] for r in rows)
    if dry_run:
        return counts

    with psycopg.connect(database_url) as conn, conn.cursor() as cur:
        cur.execute("SELECT pg_advisory_xact_lock(%s)", (BACKFILL_ADVISORY_LOCK_KEY,))
        cur.execute("UPDATE flavor_models SET is_active = false WHERE is_active = true")
        cur.execute(
            """
            INSERT INTO flavor_models (version, dims, cube, scaling, sample_count, is_active)
            VALUES (%s, 3, %s, 'anisotropic', %s, true)
            ON CONFLICT (version) DO UPDATE
            SET dims = EXCLUDED.dims, cube = EXCLUDED.cube, scaling = EXCLUDED.scaling,
                sample_count = EXCLUDED.sample_count, is_active = true
            """,
            (version, APP_CUBE, len(rows)),
        )
        cur.execute("DELETE FROM product_flavors")
        cur.executemany(
            """
            INSERT INTO product_flavors (product_id, model_version, x, y, z, scores, coverage)
            VALUES (%s, %s, %s, %s, %s, %s::jsonb, %s)
            """,
            [
                (r["id"], version, c["x"], c["y"], c["z"], json.dumps(r["scores"]), r["coverage"])
                for r, c in zip(rows, coordinates)
            ],
        )
    return counts


def main() -> None:
    parser = argparse.ArgumentParser(description="Backfill product_flavors with app-aligned coordinates")
    parser.add_argument("--version", required=True)
    parser.add_argument("--dry-run", action="store_true", help="compute coordinates without writing to the database")
    args = parser.parse_args()
    counts = run_backfill(os.environ["DATABASE_URL"], args.version, args.dry_run)
    action = "Computed (not written)" if args.dry_run else "Backfilled"
    print(f"{action} {sum(counts.values())} products for {args.version}: {dict(counts.most_common())}")


if __name__ == "__main__":
    main()
