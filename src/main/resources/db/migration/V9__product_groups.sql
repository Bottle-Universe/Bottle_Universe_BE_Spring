-- =============================================================================
-- V9__product_groups.sql
-- 출처만 다른 같은 술을 묶어 향미 평가를 함께 쓰게 한다.
--   * 상품 행과 ID는 그대로 두므로, 행을 지우면 연결 전 동작으로 돌아간다.
--   * 묶음의 모든 상품(대표 포함)이 한 행씩 가진다. 묶이지 않은 상품은 행이 없다.
--   * 채우기: python-ai `scripts.link_duplicate_products`
-- =============================================================================

CREATE TABLE product_groups (
    product_id TEXT PRIMARY KEY REFERENCES products(id) ON DELETE CASCADE,
    group_id TEXT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON COLUMN product_groups.group_id IS '묶음을 대표하는 상품 ID. 추천 결과에는 이 상품만 나온다.';

CREATE INDEX ix_product_groups_group ON product_groups (group_id);
