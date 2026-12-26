-- =============================================================================
-- V12__short_korean_name_search_indexes.sql
-- 두 글자 한글 검색(모엣, 말벡)도 인덱스로 찾게 한다.
--   * trigram 인덱스는 세 글자를 묶어 만들어서, 두 글자로 찾으면 이름을 붙인 상품이나 그 나라의 상품을 모두 읽었다.
--   * 인덱스를 만드는 동안에도 상품을 조회할 수 있고 쓰기만 기다린다.
-- =============================================================================

-- 한글을 자모로 풀면 두 글자도 네 글자가 넘어(말벡 → ㅁㅏㄹㅂㅔㄱ) trigram으로 찾을 수 있다.
-- V11의 ix_products_name_search_trgm은 이제 쓰지 않지만, 이전 서버로 되돌릴 때를 위해 남겨 둔다.
CREATE INDEX ix_products_name_search_jamo_trgm
    ON products USING gin (normalize(name_search, NFD) gin_trgm_ops)
    WHERE is_active = true AND name_search IS NOT NULL;

-- 라벨 이름이나 지역에 한글이 있는 상품만 담는다. 대부분 로마자라 작다.
-- 조건은 DogamSearch의 HANGUL_LABEL과 글자까지 같아야 쓰인다.
CREATE INDEX ix_products_dogam_iso_hangul_label
    ON products (country_iso, id)
    WHERE is_active = true AND (name ~ '[ㄱ-ㅣ가-힣]' OR region ~ '[ㄱ-ㅣ가-힣]');
