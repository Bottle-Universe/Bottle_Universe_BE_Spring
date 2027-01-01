-- =============================================================================
-- V13__text_free_external_scores_and_recommend_indexes.sql
-- 1. 추천 스냅샷이 넓은 상품 표를 읽지 않고 인덱스만 읽게 한다.
-- 2. 외부 사용자 리뷰의 점수를 원문 없이 저장할 수 있게 한다.
--   * 지금까지 external_review 점수는 원문이 든 external_reviews 행이 있어야만 넣을 수 있었다.
--   * 이제 원문 대신 출처의 리뷰 식별자(source_key)만으로도 넣을 수 있다. 둘 중 하나만 있어야 한다.
--   * 기존 행은 모두 새 규칙에도 맞고, 이전 서버도 새 행을 source_type으로만 세므로 그대로 읽는다.
-- =============================================================================

-- V12와 같은 까닭이다. 배포 스크립트가 기다리는 120초 안에 끝나지 않으면 실패해 이전 서버로 돌아가게 한다.
SET LOCAL lock_timeout = '10s';
SET LOCAL statement_timeout = '45s';

-- 아래 두 인덱스는 ReviewRepository.findActiveFlavorProfiles가 쓴다. 만드는 동안 상품을 조회할 수 있고 쓰기만 기다린다.
CREATE INDEX ix_products_active_category_brand
    ON products (id) INCLUDE (category, brand)
    WHERE is_active = true;

-- 사진이나 한국어 이름이 있는 상품. 조건은 조회문과 같아야 쓰인다.
CREATE INDEX ix_products_active_showable
    ON products (id)
    WHERE is_active = true AND (image_url IS NOT NULL OR name_ko IS NOT NULL);

-- 같은 리뷰를 두 번 넣지 못하게 한다.
CREATE UNIQUE INDEX uq_flavor_observations_external_key
    ON flavor_observations (source_key)
    WHERE source_type = 'external_review' AND source_key IS NOT NULL;

-- 제약을 바꾸는 동안에는 점수를 조회할 수도 없다. 잠금이 끝까지 이어지므로 오래 걸리는 인덱스를 다 만든 뒤에 한다.
ALTER TABLE flavor_observations
    DROP CONSTRAINT ck_flavor_observations_owner,
    DROP CONSTRAINT ck_flavor_observations_external,
    ADD CONSTRAINT ck_flavor_observations_owner CHECK (
        (source_type IN ('short_review','long_review_llm')) = (review_id IS NOT NULL) AND
        (source_type <> 'product_ai' OR source_key IS NOT NULL) AND
        (source_key IS NULL OR source_type IN ('product_ai','external_review'))
    ),
    ADD CONSTRAINT ck_flavor_observations_external CHECK (
        (source_type <> 'external_review' OR num_nonnulls(external_review_id, source_key) = 1) AND
        (external_review_id IS NULL OR source_type IN ('external_review','product_ai'))
    );
