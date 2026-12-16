-- =============================================================================
-- V3__dogam_country_iso_and_trgm_indexes.sql
-- Phase 2 Dogam Query Optimization (ADR-0003):
--   1. Adds nullable country_iso VARCHAR(3) + BEFORE INSERT/UPDATE trigger so
--      both Spring Boot and FastAPI/CSV imports stay automatically in sync.
--   2. Backfills all existing products rows via dogam_country_iso_for(country).
--   3. Creates composite partial indexes with explicit `WHERE is_active = true`
--      and pg_trgm GIN indexes for name/region substring search.
-- =============================================================================

CREATE EXTENSION IF NOT EXISTS pg_trgm;

ALTER TABLE products
    ADD COLUMN IF NOT EXISTS country_iso VARCHAR(3);

CREATE OR REPLACE FUNCTION dogam_country_iso_for(raw_country TEXT)
RETURNS VARCHAR(3)
LANGUAGE sql
IMMUTABLE
AS $$
    SELECT CASE
        WHEN raw_country IS NULL
          OR btrim(raw_country, E' \t\r\n\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000') = '' THEN NULL
        ELSE CASE upper(btrim(raw_country, E' \t\r\n\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000'))
            WHEN '안도라' THEN '020' WHEN 'AD' THEN '020'
            WHEN '아르헨티나' THEN '032' WHEN 'AR' THEN '032'
            WHEN '호주' THEN '036' WHEN 'AU' THEN '036'
            WHEN '오스트리아' THEN '040' WHEN 'AT' THEN '040'
            WHEN '바하마' THEN '044' WHEN 'BS' THEN '044'
            WHEN '아르메니아' THEN '051' WHEN 'AM' THEN '051'
            WHEN '바베이도스' THEN '052' WHEN 'BB' THEN '052'
            WHEN '벨기에' THEN '056' WHEN 'BE' THEN '056'
            WHEN '버뮤다' THEN '060' WHEN 'BM' THEN '060'
            WHEN '보스니아헤르체고비나' THEN '070' WHEN 'BA' THEN '070'
            WHEN '브라질' THEN '076' WHEN 'BR' THEN '076'
            WHEN '불가리아' THEN '100' WHEN 'BG' THEN '100'
            WHEN '캄보디아' THEN '116' WHEN 'KH' THEN '116'
            WHEN '캐나다' THEN '124' WHEN 'CA' THEN '124'
            WHEN '스리랑카' THEN '144' WHEN 'LK' THEN '144'
            WHEN '칠레' THEN '152' WHEN 'CL' THEN '152'
            WHEN '중국' THEN '156' WHEN 'CN' THEN '156'
            WHEN '대만' THEN '158' WHEN 'TW' THEN '158'
            WHEN '콜롬비아' THEN '170' WHEN 'CO' THEN '170'
            WHEN '코스타리카' THEN '188' WHEN 'CR' THEN '188'
            WHEN '크로아티아' THEN '191' WHEN 'HR' THEN '191'
            WHEN '키프로스' THEN '196' WHEN 'CY' THEN '196'
            WHEN '체코' THEN '203' WHEN 'CZ' THEN '203'
            WHEN '덴마크' THEN '208' WHEN 'DK' THEN '208'
            WHEN '도미니카공화국' THEN '214' WHEN 'DO' THEN '214'
            WHEN '에스토니아' THEN '233' WHEN 'EE' THEN '233'
            WHEN '페로 제도' THEN '234' WHEN 'FO' THEN '234'
            WHEN '핀란드' THEN '246' WHEN 'FI' THEN '246'
            WHEN '프랑스' THEN '250' WHEN 'FR' THEN '250'
            WHEN '조지아' THEN '268' WHEN 'GE' THEN '268'
            WHEN '팔레스타인' THEN '275' WHEN 'PS' THEN '275'
            WHEN '독일' THEN '276' WHEN 'DE' THEN '276'
            WHEN '그리스' THEN '300' WHEN 'GR' THEN '300'
            WHEN '과테말라' THEN '320' WHEN 'GT' THEN '320'
            WHEN '홍콩' THEN '344' WHEN 'HK' THEN '344'
            WHEN '헝가리' THEN '348' WHEN 'HU' THEN '348'
            WHEN '아이슬란드' THEN '352' WHEN 'IS' THEN '352'
            WHEN '인도' THEN '356' WHEN 'IN' THEN '356'
            WHEN '인도네시아' THEN '360' WHEN 'ID' THEN '360'
            WHEN '아일랜드' THEN '372' WHEN 'IE' THEN '372'
            WHEN '이스라엘' THEN '376' WHEN 'IL' THEN '376'
            WHEN '이탈리아' THEN '380' WHEN 'IT' THEN '380'
            WHEN '자메이카' THEN '388' WHEN 'JM' THEN '388'
            WHEN '일본' THEN '392' WHEN 'JP' THEN '392'
            WHEN '케냐' THEN '404' WHEN 'KE' THEN '404'
            WHEN '대한민국' THEN '410' WHEN 'KR' THEN '410'
            WHEN '라오스' THEN '418' WHEN 'LA' THEN '418'
            WHEN '레바논' THEN '422' WHEN 'LB' THEN '422'
            WHEN '라트비아' THEN '428' WHEN 'LV' THEN '428'
            WHEN '리투아니아' THEN '440' WHEN 'LT' THEN '440'
            WHEN '룩셈부르크' THEN '442' WHEN 'LU' THEN '442'
            WHEN '몰타' THEN '470' WHEN 'MT' THEN '470'
            WHEN '멕시코' THEN '484' WHEN 'MX' THEN '484'
            WHEN '몰도바' THEN '498' WHEN 'MD' THEN '498'
            WHEN '모로코' THEN '504' WHEN 'MA' THEN '504'
            WHEN '네덜란드' THEN '528' WHEN 'NL' THEN '528'
            WHEN '뉴질랜드' THEN '554' WHEN 'NZ' THEN '554'
            WHEN '노르웨이' THEN '578' WHEN 'NO' THEN '578'
            WHEN '파키스탄' THEN '586' WHEN 'PK' THEN '586'
            WHEN '파나마' THEN '591' WHEN 'PA' THEN '591'
            WHEN '페루' THEN '604' WHEN 'PE' THEN '604'
            WHEN '필리핀' THEN '608' WHEN 'PH' THEN '608'
            WHEN '폴란드' THEN '616' WHEN 'PL' THEN '616'
            WHEN '포르투갈' THEN '620' WHEN 'PT' THEN '620'
            WHEN '푸에르토리코' THEN '630' WHEN 'PR' THEN '630'
            WHEN '루마니아' THEN '642' WHEN 'RO' THEN '642'
            WHEN '러시아' THEN '643' WHEN 'RU' THEN '643'
            WHEN '세르비아' THEN '688' WHEN 'RS' THEN '688'
            WHEN '싱가포르' THEN '702' WHEN 'SG' THEN '702'
            WHEN '슬로바키아' THEN '703' WHEN 'SK' THEN '703'
            WHEN '베트남' THEN '704' WHEN 'VN' THEN '704'
            WHEN '슬로베니아' THEN '705' WHEN 'SI' THEN '705'
            WHEN '남아프리카공화국' THEN '710' WHEN 'ZA' THEN '710'
            WHEN '짐바브웨' THEN '716' WHEN 'ZW' THEN '716'
            WHEN '스페인' THEN '724' WHEN 'ES' THEN '724'
            WHEN '스웨덴' THEN '752' WHEN 'SE' THEN '752'
            WHEN '스위스' THEN '756' WHEN 'CH' THEN '756'
            WHEN '태국' THEN '764' WHEN 'TH' THEN '764'
            WHEN '트리니다드 토바고' THEN '780' WHEN 'TT' THEN '780'
            WHEN '튀르키예' THEN '792' WHEN 'TR' THEN '792'
            WHEN '우크라이나' THEN '804' WHEN 'UA' THEN '804'
            WHEN '북마케도니아' THEN '807' WHEN 'MK' THEN '807'
            WHEN '이집트' THEN '818' WHEN 'EG' THEN '818'
            WHEN '영국' THEN '826' WHEN 'GB' THEN '826'
            WHEN '스코틀랜드' THEN '826' WHEN '잉글랜드' THEN '826'
            WHEN '웨일스' THEN '826' WHEN '북아일랜드' THEN '826'
            WHEN '미국' THEN '840' WHEN 'US' THEN '840'
            WHEN '미국령 버진아일랜드' THEN '850' WHEN 'VI' THEN '850'
            WHEN '우루과이' THEN '858' WHEN 'UY' THEN '858'
            WHEN '우즈베키스탄' THEN '860' WHEN 'UZ' THEN '860'
            WHEN '베네수엘라' THEN '862' WHEN 'VE' THEN '862'
            ELSE NULL
        END
    END
$$;

CREATE OR REPLACE FUNCTION sync_product_country_iso()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.country_iso := dogam_country_iso_for(NEW.country);
    RETURN NEW;
END
$$;

DROP TRIGGER IF EXISTS products_country_iso_sync ON products;
CREATE TRIGGER products_country_iso_sync
    BEFORE INSERT OR UPDATE OF country ON products
    FOR EACH ROW EXECUTE FUNCTION sync_product_country_iso();

UPDATE products
SET country_iso = dogam_country_iso_for(country)
WHERE country_iso IS NULL AND country <> '';

-- Composite partial indexes matching `WHERE is_active = true AND country_iso = :iso`
CREATE INDEX ix_products_dogam_iso_name
    ON products (country_iso, name, id)
    WHERE is_active = true AND country_iso IS NOT NULL;

CREATE INDEX ix_products_dogam_iso_cat_name
    ON products (country_iso, category, name, id)
    WHERE is_active = true AND country_iso IS NOT NULL;

-- Trigram GIN indexes for case-insensitive substring search (`q`) on name / region
CREATE INDEX ix_products_dogam_name_trgm
    ON products USING gin (name gin_trgm_ops)
    WHERE is_active = true;

CREATE INDEX ix_products_dogam_region_trgm
    ON products USING gin (region gin_trgm_ops)
    WHERE is_active = true;
