-- =============================================================================
-- V14__recommend_index_with_variety.sql
-- 추천 스냅샷이 와인의 종류를 알 수 있게, V13의 인덱스에 품종(variety)을 더한다.
--   * 새 인덱스는 예전 인덱스의 열을 모두 담아, 이전 서버로 되돌려도 조회가 느려지지 않는다.
-- =============================================================================

-- V13과 같은 까닭이다. 배포 스크립트가 기다리는 120초 안에 끝나지 않으면 실패해 이전 서버로 돌아가게 한다.
SET LOCAL lock_timeout = '10s';
SET LOCAL statement_timeout = '45s';

-- ReviewRepository.findActiveFlavorProfiles가 쓴다. 만드는 동안 상품을 조회할 수 있고 쓰기만 기다린다.
CREATE INDEX ix_products_active_recommend
    ON products (id) INCLUDE (category, brand, variety)
    WHERE is_active = true;

-- 지울 때는 조회도 막히므로 맨 뒤에 잠깐만 한다.
DROP INDEX ix_products_active_category_brand;
