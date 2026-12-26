-- =============================================================================
-- V10__product_display_names.sql
-- 앱 언어에 맞춰 보여 줄 한글·영문 이름을 추가한다.
--   * 라벨 원문인 `name`은 그대로 둔다. 라벨 인식과 중복 상품 묶기가 `name`을 비교하기 때문이다.
--   * 이름을 아직 붙이지 않은 상품은 NULL이고, 앱은 그대로 `name`을 보여 준다.
--   * 채우기: python-ai `scripts.import_product_names`
--   * 상품 전체를 읽는 제약 검증과 인덱스 생성은 V11로 나눴다. 여기서 하면 끝날 때까지 상품 조회가 모두 멈춘다.
-- =============================================================================

-- 서버 기본 정렬(en_US)은 한글을 글자 수 순으로 늘어놓는다. "C"로 정렬해야 가나다순이 된다.
-- 이름은 목록 커서에도 들어가므로 앞뒤 공백을 막고 길이를 제한해, 커서가 요청 제한(2,048자)을 넘지 않게 한다.
ALTER TABLE products
    ADD COLUMN name_ko TEXT COLLATE "C",
    ADD COLUMN name_en TEXT,
    ADD COLUMN name_aliases TEXT[],
    ADD COLUMN name_search TEXT,
    ADD CONSTRAINT ck_products_display_names CHECK (
        name_ko = btrim(name_ko) AND length(name_ko) BETWEEN 1 AND 200
        AND name_en = btrim(name_en) AND length(name_en) BETWEEN 1 AND 200
    ) NOT VALID;

COMMENT ON COLUMN products.name_ko IS '앱이 한국어일 때 보여 줄 이름. 예: 닷사이';
COMMENT ON COLUMN products.name_en IS '앱이 영어일 때 보여 줄 이름. 예: Dassai';
COMMENT ON COLUMN products.name_aliases IS '화면에는 나오지 않고 검색에만 쓰는 다른 표기. 예: 구보타(쿠보타)';
COMMENT ON COLUMN products.name_search IS '위 이름들을 검색용으로 다듬어 공백으로 이은 값. 트리거가 채운다.';

-- 이름과 검색어를 같은 모양으로 다듬는다.
--   * 띄어쓰기·문장부호·대소문자·전각/반각·악센트(é=e) 차이를 없앤다. LIKE 특수문자(% _ \)도 문장부호라 함께 사라진다.
--     [:punct:]는 DB의 언어 설정마다 뜻이 달라, 지울 범위를 앱의 squash()와 똑같이 직접 적는다.
--   * 소리가 같아 섞어 쓰는 한글을 한 가지로 모은다. 예: 맥캘란=맥켈란, 셰리=쉐리, 피니시=피니쉬, 부티크=부띠끄
CREATE FUNCTION product_name_key(raw TEXT)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE STRICT
PARALLEL SAFE
AS $$
DECLARE
    same_sounds CONSTANT TEXT[] := ARRAY[
        ['쉐', '세'], ['쉬', '시'],
        ['쟈', '자'], ['져', '저'], ['죠', '조'], ['쥬', '주'],
        ['챠', '차'], ['쳐', '처'], ['쵸', '초'], ['츄', '추']];
    sound TEXT[];
    -- 한글은 자모로, 악센트 붙은 글자는 글자와 악센트로 풀린다.
    key TEXT := normalize(raw, NFKD);
BEGIN
    key := regexp_replace(key, '[\u0300-\u036F]', '', 'g');
    key := translate(key, normalize('ㄲㄸㅃㅆㅉㅐㅒㅖ', NFKD), normalize('ㅋㅌㅍㅅㅊㅔㅔㅔ', NFKD));
    FOREACH sound SLICE 1 IN ARRAY same_sounds LOOP
        key := replace(key, normalize(sound[1], NFD), normalize(sound[2], NFD));
    END LOOP;
    -- 가나의 탁점이 문장부호로 지워지지 않게, 다시 합친 다음 문장부호를 지운다.
    RETURN regexp_replace(
        lower(normalize(key, NFKC) COLLATE "default"),
        '[\u0001-\u002F\u003A-\u0040\u005B-\u0060\u007B-\u00BF\u00D7\u00F7\u2000-\u2BFF'
            || '\u3000-\u3004\u3008-\u3020\u3030\u30A0\u30FB\uFEFF]',
        '', 'g');
END
$$;

CREATE FUNCTION sync_product_name_search()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.name_search := (
        SELECT string_agg(DISTINCT key, ' ')
        FROM unnest(ARRAY[NEW.name_ko, NEW.name_en] || NEW.name_aliases) AS label,
             product_name_key(label) AS key
        WHERE key <> ''
    );
    RETURN NEW;
END
$$;

CREATE TRIGGER products_name_search_sync
    BEFORE INSERT OR UPDATE OF name_ko, name_en, name_aliases ON products
    FOR EACH ROW EXECUTE FUNCTION sync_product_name_search();
