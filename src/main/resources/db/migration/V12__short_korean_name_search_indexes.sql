-- =============================================================================
-- V12__short_korean_name_search_indexes.sql
-- 한글 한두 글자(모, 말벡)로 찾아도 그 나라의 상품을 모두 읽지 않게 한다.
--   * trigram 인덱스는 세 글자를 묶어 만들어서 그보다 짧은 검색어에는 쓸 수 없다.
--   * 인덱스를 만드는 동안에도 상품을 조회할 수 있고 쓰기만 기다린다.
-- =============================================================================

-- 배포 스크립트는 새 서버가 켜지기를 120초만 기다린다. 다른 작업이 상품을 쓰고 있거나 너무 오래 걸리면
-- 그 전에 실패해, 만들다 만 인덱스 작업을 남기지 않고 이전 서버로 돌아가게 한다.
SET LOCAL lock_timeout = '10s';
SET LOCAL statement_timeout = '45s';

-- 한글을 자모로 풀면 두 글자도 네 글자가 넘어(말벡 → ㅁㅏㄹㅂㅔㄱ) trigram으로 찾을 수 있다.
-- 세 글자부터는 지금처럼 V11의 ix_products_name_search_trgm에서 찾는다.
CREATE INDEX ix_products_name_search_jamo_trgm
    ON products USING gin (normalize(name_search, NFD) gin_trgm_ops)
    WHERE is_active = true AND name_search IS NOT NULL;

-- 이름 인덱스만으로는 찾지 못하는 상품: 라벨이나 지역에 한글이 있거나, 이름에 짝 없는 자모가 있거나, 이름이 한쪽 언어에만 있다.
-- 2026-12-26에 약 4천 건이다. 조건은 DogamSearch의 LEFTOVERS와 글자까지 같아야 쓰인다.
CREATE INDEX ix_products_dogam_iso_hangul_leftovers
    ON products (country_iso, id)
    WHERE is_active = true
      AND (name ~ '[ㄱ-ㅣ가-힣]' OR region ~ '[ㄱ-ㅣ가-힣]'
           OR name_search ~ '[\u1100-\u11FF]'
           OR (name_search IS NOT NULL AND (name_ko IS NULL OR name_en IS NULL)));
