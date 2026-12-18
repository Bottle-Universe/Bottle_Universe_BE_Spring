"""Operational batch job: build/load FlavorEmbedder and backfill `flavor_models` & `product_flavors` (V4).

Run from host (or a writable-mount job container) and then restart `python-ai` so the
mounted `/models/flavor_embedder.pkl` matches the newly activated `flavor_models.version`:

    DATABASE_URL=postgresql://bottle:bottle@localhost:55432/bottle_universe \
    python -m scripts.backfill_product_flavors --version umap-v1 --model-out ./models/flavor_embedder.pkl
    docker compose restart python-ai
"""
from __future__ import annotations

import argparse
import json
import os

import psycopg

from app.embedder import FlavorEmbedder
from app.main import AXES, BASELINES, CATEGORY_ALIASES


def _baseline_vec(category: str | None) -> list[int]:
    key = CATEGORY_ALIASES.get((category or "").strip().lower()) or CATEGORY_ALIASES.get((category or "").strip())
    return BASELINES.get(key or "", [3, 3, 2, 2, 5, 2, 4, 5, 4, 3, 2, 3, 2, 3, 0])


BACKFILL_ADVISORY_LOCK_KEY = 6142825


def run_backfill(database_url: str, version: str, model_out: str, existing_model: str | None = None) -> int:
    if os.path.isdir(model_out):
        raise IsADirectoryError(f"--model-out must be a file path, not a directory: {model_out}")

    avg_cols = ", ".join(f"AVG(fo.{ax}) AS avg_{ax}" for ax in AXES)
    query = f"""
        SELECT fo.product_id, p.category, {avg_cols}
        FROM flavor_observations fo
        JOIN products p ON p.id = fo.product_id
        WHERE p.is_active = true
        GROUP BY fo.product_id, p.category
    """

    rows: list[tuple[str, str, dict[str, float | None], list[float], float]] = []
    # Phase 1: Read-only fetch & close transaction before CPU-intensive UMAP fit (avoids idle-in-transaction)
    with psycopg.connect(database_url) as conn:
        with conn.cursor() as cur:
            cur.execute(query)
            for rec in cur.fetchall():
                pid, category = rec[0], rec[1]
                baseline = _baseline_vec(category)
                scores: dict[str, float | None] = {}
                vec: list[float] = []
                known = 0
                for idx, ax in enumerate(AXES):
                    val = rec[2 + idx]
                    if val is not None:
                        fval = round(float(val), 2)
                        scores[ax] = fval
                        vec.append(fval)
                        known += 1
                    else:
                        scores[ax] = None
                        vec.append(float(baseline[idx]))
                if known > 0:
                    rows.append((pid, category, scores, vec, round(known / len(AXES), 3)))
        conn.commit()

    if len(rows) < 2 and not existing_model:
        raise RuntimeError("At least 2 flavored products are required to fit FlavorEmbedder")

    # Phase 2: Fit/load offline & stage pickle to a temporary file beside model_out
    same_target = bool(
        existing_model
        and os.path.exists(existing_model)
        and os.path.exists(model_out)
        and os.path.samefile(existing_model, model_out)
    )
    if existing_model and os.path.exists(existing_model):
        embedder = FlavorEmbedder.load(existing_model)
    else:
        embedder = FlavorEmbedder(n_components=3, cube=4.0, scaling="isotropic")
        embedder.fit([r[3] for r in rows])

    tmp_path = None if same_target else f"{model_out}.tmp.{os.getpid()}"
    if tmp_path:
        embedder.save(tmp_path)

    coords = embedder.transform([r[3] for r in rows]) if rows else []

    # Phase 3: Serialize DB activation and model-file publication under a session-level advisory lock.
    # Atomic os.replace runs BEFORE conn.commit() so file publication failure rolls back DB activation.
    try:
        with psycopg.connect(database_url) as conn:
            lock_acquired = False
            try:
                with conn.cursor() as cur:
                    cur.execute("SELECT pg_advisory_lock(%s)", (BACKFILL_ADVISORY_LOCK_KEY,))
                    lock_acquired = True
                    cur.execute("UPDATE flavor_models SET is_active = false WHERE is_active = true")
                    cur.execute(
                        """
                        INSERT INTO flavor_models (version, dims, cube, scaling, sample_count, is_active)
                        VALUES (%s, %s, %s, %s, %s, true)
                        ON CONFLICT (version) DO UPDATE
                        SET dims = EXCLUDED.dims, cube = EXCLUDED.cube, scaling = EXCLUDED.scaling,
                            sample_count = EXCLUDED.sample_count, is_active = true
                        """,
                        (version, embedder.n_components, embedder.cube, embedder.scaling, len(rows)),
                    )
                    for (pid, _cat, scores, _vec, cov), xyz in zip(rows, coords):
                        cur.execute(
                            """
                            INSERT INTO product_flavors (product_id, model_version, x, y, z, scores, coverage, updated_at)
                            VALUES (%s, %s, %s, %s, %s, %s::jsonb, %s, NOW())
                            ON CONFLICT (product_id) DO UPDATE
                            SET model_version = EXCLUDED.model_version, x = EXCLUDED.x, y = EXCLUDED.y, z = EXCLUDED.z,
                                scores = EXCLUDED.scores, coverage = EXCLUDED.coverage, updated_at = NOW()
                            """,
                            (pid, version, xyz["x"], xyz["y"], xyz["z"], json.dumps(scores), cov),
                        )
                if tmp_path:
                    os.replace(tmp_path, model_out)
                    tmp_path = None
                conn.commit()
            except Exception:
                conn.rollback()
                raise
            finally:
                if lock_acquired:
                    try:
                        with conn.cursor() as cur:
                            cur.execute("SELECT pg_advisory_unlock(%s)", (BACKFILL_ADVISORY_LOCK_KEY,))
                        conn.commit()
                    except Exception:
                        pass
    finally:
        if tmp_path and os.path.exists(tmp_path):
            os.remove(tmp_path)

    return len(rows)


def main() -> None:
    parser = argparse.ArgumentParser(description="Fit FlavorEmbedder and backfill product_flavors")
    parser.add_argument("--version", required=True)
    parser.add_argument("--model-out", default="./models/flavor_embedder.pkl")
    parser.add_argument("--existing-model", default=None)
    args = parser.parse_args()
    db_url = os.environ["DATABASE_URL"]
    count = run_backfill(db_url, args.version, args.model_out, args.existing_model)
    print(f"Backfilled {count} product_flavors rows under model version {args.version}. Restart python-ai to reload.")


if __name__ == "__main__":
    main()
