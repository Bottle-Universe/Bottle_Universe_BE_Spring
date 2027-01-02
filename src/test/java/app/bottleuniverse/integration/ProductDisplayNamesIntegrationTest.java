package app.bottleuniverse.integration;

import app.bottleuniverse.auth.entity.User;
import app.bottleuniverse.auth.repository.UserRepository;
import app.bottleuniverse.auth.security.JwtTokenProvider;
import app.bottleuniverse.catalog.ProductNameSearch;
import app.bottleuniverse.dogam.DogamRepository;
import app.bottleuniverse.dogam.DogamRepository.NameLanguage;
import app.bottleuniverse.recommend.TasteSpaceCacheService;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 앱 언어에 맞춘 한글·영문 이름(V10·V11): 목록 순서, 검색, 직접 이름 찾기, 상품이 나오는 모든 응답. */
@TestPropertySource(properties = {
        "app.ai.python-service.base-url=http://127.0.0.1:19999",
        "app.ai.python-service.internal-token=test-token"
})
@SuppressWarnings("unchecked")
class ProductDisplayNamesIntegrationTest extends PostgresRedisTestcontainersBase {

    private static final String JAPAN = "/v1/dogam/countries/392/products?limit=50";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private TasteSpaceCacheService tasteSpaceCacheService;

    @Autowired
    private DogamRepository dogamRepository;

    private String userId;
    private HttpHeaders auth;

    @BeforeEach
    void setUp() {
        for (String table : List.of("product_groups", "flavor_observations", "external_reviews", "product_reviews",
                "scan_histories", "user_products", "products", "users")) {
            jdbcClient.sql("DELETE FROM " + table).update();
        }
        Cache countries = cacheManager.getCache("dogamSummary");
        if (countries != null) {
            countries.clear();
        }
        tasteSpaceCacheService.evictAll();

        User user = User.createSocialUser("names@example.com", "이름유저", "이름유저", null);
        userRepository.save(user);
        userId = user.getId();
        auth = new HttpHeaders();
        auth.setBearerAuth(jwtTokenProvider.issueAccessToken(userId).token());

        insertSake("sake_dassai", "獺祭", "닷사이", "Dassai", "다사이", "だっさい");
        insertSake("sake_kubota", "久保田", "쿠보타", "Kubota", "구보타");
        insertSake("sake_kudoki", "くどき上手", "쿠도키죠즈", "Kudoki Jozu", "구도키조즈");
        insertSake("sake_kagaya", "加賀鳶", "가가토비", "Kagatobi");
        insertSake("sake_one", "寶", "보", "Takara");
        insertProduct("beer_23", "23", "맥주");
        insertProduct("whisky_yama", "Yamazaki 12", "위스키");
        insertProduct("whisky_hibiki", "Hibiki 17", "위스키");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
    }

    private void insertProduct(String id, String name, String category) {
        String[] tokens = name.toLowerCase().split(" ");
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, search_text, doc_tokens, search_tokens)
                VALUES (:id, :name, :category, '일본', 'gold', :text, :tokens, :tokens)
                """)
                .param("id", id)
                .param("name", name)
                .param("category", category)
                .param("text", name.toLowerCase())
                .param("tokens", tokens)
                .update();
    }

    private void insertSake(String id, String name, String nameKo, String nameEn, String... aliases) {
        insertNamed(id, name, "사케", nameKo, nameEn, aliases);
    }

    private void insertWhisky(String id, String nameKo, String nameEn, String... aliases) {
        insertNamed(id, "Label " + id, "위스키", nameKo, nameEn, aliases);
    }

    private void setAbv(String id, Double abv) {
        jdbcClient.sql("UPDATE products SET abv = :abv WHERE id = :id").param("id", id).param("abv", abv).update();
    }

    private void insertNamed(String id, String name, String category, String nameKo, String nameEn, String... aliases) {
        insertProduct(id, name, category);
        jdbcClient.sql("UPDATE products SET name_ko = :ko, name_en = :en, name_aliases = :aliases WHERE id = :id")
                .param("id", id)
                .param("ko", nameKo)
                .param("en", nameEn)
                .param("aliases", aliases)
                .update();
    }

    @Test
    void koreanListPutsNamedProductsFirstInDictionaryOrder() {
        // DB 기본 정렬은 한글을 글자 수 순(보, 닷사이, 쿠보타…)으로 늘어놓는다.
        assertThat(names(JAPAN + "&lang=ko", "name_ko")).containsExactly(
                "가가토비", "닷사이", "보", "쿠도키죠즈", "쿠보타", null, null, null);
        assertThat(names(JAPAN + "&lang=ko", "name")).endsWith("23", "Hibiki 17", "Yamazaki 12");
    }

    @Test
    void englishListMixesNamedAndOriginalNames() {
        assertThat(ids(JAPAN + "&lang=en")).containsExactly(
                "beer_23", "sake_dassai", "whisky_hibiki", "sake_kagaya", "sake_kubota", "sake_kudoki", "sake_one",
                "whisky_yama");
    }

    @Test
    void everyPageSizeWalksTheWholeListOnceInTheSameOrder() {
        insertSake("sake_long", "長", "가".repeat(200), "Long ".repeat(40).strip());
        for (String lang : List.of("ko", "en")) {
            List<String> whole = ids(JAPAN + "&lang=" + lang);
            for (int limit : List.of(1, 3, 5)) {
                List<String> walked = new ArrayList<>();
                String cursor = null;
                do {
                    Map<String, Object> page = get("/v1/dogam/countries/392/products?limit=" + limit + "&lang=" + lang
                            + (cursor == null ? "" : "&cursor=" + cursor));
                    items(page).forEach(item -> walked.add((String) product(item).get("id")));
                    cursor = (String) page.get("next_cursor");
                } while (cursor != null);
                assertThat(walked).as("lang=%s limit=%d", lang, limit).isEqualTo(whole);
            }
        }
    }

    @Test
    void listWithoutLanguageKeepsTheOriginalOrderAndCursor() {
        List<String> original = jdbcClient.sql("SELECT id FROM products ORDER BY name, id").query(String.class).list();
        assertThat(ids(JAPAN)).isEqualTo(original);

        String cursor = (String) get("/v1/dogam/countries/392/products?limit=2").get("next_cursor");
        assertThat(ids(JAPAN + "&cursor=" + cursor)).isEqualTo(original.subList(2, original.size()));
    }

    @Test
    void cursorFromAnotherLanguageAndUnknownLanguageAreRejected() {
        String korean = (String) get("/v1/dogam/countries/392/products?limit=2&lang=ko").get("next_cursor");
        String original = (String) get("/v1/dogam/countries/392/products?limit=2").get("next_cursor");
        for (String query : List.of("&lang=en&cursor=" + korean, "&cursor=" + korean, "&lang=ko&cursor=" + original)) {
            ResponseEntity<Map> response = restTemplate.getForEntity(JAPAN + query, Map.class);
            assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
            assertThat((Map<String, Object>) response.getBody().get("error")).containsEntry("code", "invalid_cursor");
        }

        ResponseEntity<Map> unknown = restTemplate.getForEntity(JAPAN + "&lang=ja", Map.class);
        assertThat(unknown.getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void searchFindsKoreanEnglishAndOtherSpellingsIgnoringSpaces() {
        for (String query : List.of("닷사이", "다사이", "DASSAI", "獺祭", "だっさい")) {
            assertThat(ids(JAPAN + "&lang=ko&q=" + query)).as(query).containsExactly("sake_dassai");
        }
        for (String query : List.of("쿠도키 죠즈", "구도키조즈", "kudokijozu", "Kudoki-Jozu")) {
            assertThat(ids(JAPAN + "&lang=en&q=" + query)).as(query).containsExactly("sake_kudoki");
        }
        assertThat(ids(JAPAN + "&q=쿠보타")).as("언어 없는 이전 앱").containsExactly("sake_kubota");
        for (String query : List.of("%", "_", "!!", "닷사이%")) {
            assertThat(ids("/v1/dogam/countries/392/products?q={q}", query))
                    .as(query)
                    .isEqualTo("닷사이%".equals(query) ? List.of("sake_dassai") : List.of());
        }
    }

    @Test
    void oneOrTwoKoreanLettersFindNamesLabelsAndRegions() {
        insertProduct("beer_cass", "카스 프레시", "맥주");
        insertWhisky("wine_barolo", "바롤로", "Barolo");
        insertWhisky("wine_barossa", "바로사 쉬라즈", "Barossa Shiraz");
        jdbcClient.sql("UPDATE products SET region = '야마구치현' WHERE id IN ('sake_dassai', 'whisky_yama')").update();
        insertWhisky("whisky_ko_only", "하쿠슈", null);

        Map<String, List<String>> expected = Map.of(
                "보", List.of("sake_kubota", "sake_one"),
                "보타", List.of("sake_kubota"),
                "구보", List.of("sake_kubota"),
                "야마", List.of("sake_dassai", "whisky_yama"),
                "카스", List.of("beer_cass"),
                "바로", List.of("wine_barossa"),
                "하쿠", List.of("whisky_ko_only"),
                "없다", List.of(),
                "ㅂ", List.of(),
                "보ㅌ", List.of());
        for (String lang : List.of("&lang=ko", "&lang=en", "")) {
            expected.forEach((query, found) -> assertThat(ids(JAPAN + lang + "&q=" + query))
                    .as("%s%s", query, lang).containsExactlyInAnyOrderElementsOf(found));
        }

        insertWhisky("whisky_alias_only", null, "Latin Sample", "에이비씨", "샘플 ㅁ");
        for (String lang : List.of("&lang=ko", "&lang=en", "")) {
            assertThat(ids(JAPAN + lang + "&q=하")).as(lang).containsExactly("whisky_ko_only");
            assertThat(ids(JAPAN + lang + "&q=에")).as(lang).containsExactly("whisky_alias_only");
            assertThat(ids(JAPAN + lang + "&q=ㅁ")).as(lang).containsExactly("whisky_alias_only");
        }
    }

    /** 짧은 검색은 여러 인덱스에서 나눠 찾는다. 빠뜨리는 상품이 없는지, 상품을 모두 견주는 조회와 비교한다. */
    @Test
    void shortSearchFindsTheSameProductsAsReadingThemAll() {
        insertProduct("label_korean", "카스 프레시", "맥주");
        insertProduct("label_jamo", "ㅎㅎ 에일", "맥주");
        insertProduct("label_decomposed", Normalizer.normalize("말벡", Normalizer.Form.NFD), "와인");
        insertWhisky("ko_only", "하쿠슈", null);
        insertWhisky("en_only", null, "Latin Sample", "에이비씨");
        insertWhisky("alias_only", null, null, "별칭뿐");
        insertNamed("jamo", "Jamo Ale", "맥주", "ㅋㅋ 에일", "Jamo Ale", "샘플 ㅁ");
        // 자모로 풀면 뒤의 부호가 앞 글자의 부호보다 앞으로 간다.
        insertNamed("marks", "Marks", "와인", "마크 5년", "Marks", "\u0623\u064E", "ガ\u1CD4");
        insertNamed("barolo", "Barolo", "와인", "바롤로", "Barolo");
        insertNamed("barossa", "Barossa", "와인", "바로사 쉬라즈", "Barossa Shiraz");
        jdbcClient.sql("UPDATE products SET region = '야마구치현' WHERE id IN ('sake_dassai', 'barolo')").update();

        Set<String> queries = new LinkedHashSet<>(List.of("바로 쉬라즈", "바로 라", "가 토", "마크 5", "ㅋㅋ 에일", "샘플 ㅁ",
                "별칭 ㅃ", "a a A a. s", "모엣 a a a a", "ガ 마크", "12 ya", "5년 ma"));
        jdbcClient.sql("""
                SELECT DISTINCT regexp_split_to_table(concat_ws(' ', name, region, name_ko, name_en,
                                                                array_to_string(name_aliases, ' ')), ' ')
                FROM products
                """).query(String.class).list().forEach(word -> addShortQueries(word, queries));

        for (String query : queries) {
            String pattern = "%" + query + "%";
            String[] words = ProductNameSearch.words(query).toArray(String[]::new);
            List<String> expected = jdbcClient.sql("""
                    SELECT id FROM products p
                    WHERE is_active = true AND country_iso = '392'
                      AND (name ILIKE :pattern OR region ILIKE :pattern
                           OR (SELECT bool_and(strpos(p.name_search, product_name_key(word)) > 0)
                               FROM unnest(:words::text[]) AS word))
                    """).param("pattern", pattern).param("words", words).query(String.class).list();
            for (NameLanguage language : NameLanguage.values()) {
                assertThat(dogamRepository.findCountryProductsByName(
                        "392", null, pattern, null, false, language, null, 100))
                        .as("%s %s", query, language).extracting(DogamRepository.DogamProductRow::id)
                        .containsExactlyInAnyOrderElementsOf(expected);
            }
            assertThat(dogamRepository.findCountryProducts("392", null, pattern, null, false, null, null, 100))
                    .as("%s 언어 없음", query).extracting(DogamRepository.DogamProductRow::id)
                    .containsExactlyInAnyOrderElementsOf(expected);
        }
        assertThat(queries).as("찾아본 검색어").hasSizeGreaterThan(200).contains("ㅁ", "바", "바롤", "롤ㄹ", "ガ", "\u0623");
    }

    /** {@code word}에 나오는 한두 글자를 모두 더한다. 한글은 다 치기 전의 모양(ㅂ, 바ㄹ)도 더한다. */
    private static void addShortQueries(String word, Set<String> queries) {
        String[] letters = word.codePoints().mapToObj(Character::toString).toArray(String[]::new);
        for (int i = 0; i < letters.length; i++) {
            queries.add(letters[i]);
            String before = i > 0 ? letters[i - 1] : "";
            queries.add(before + letters[i]);
            if (letters[i].matches("[가-힣]")) {
                String consonant = String.valueOf("ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ".charAt((letters[i].charAt(0) - '가') / 588));
                queries.add(consonant);
                queries.add(before + consonant);
            }
        }
        queries.removeIf(query -> query.codePoints().noneMatch(Character::isLetterOrDigit));
    }

    @Test
    void shortKoreanSearchCanBePagedAndCombinedWithFilters() {
        for (int i = 1; i <= 7; i++) {
            insertSake("sake_page_" + i, "山" + i, "야마 " + i, "Yama " + i);
        }
        for (int i = 1; i <= 3; i++) {
            insertSake("sake_ko_" + i, "山ko" + i, "야마 한글 " + i, null);
            insertSake("sake_en_" + i, "山en" + i, null, "Yama English " + i, "야마 별칭 " + i);
        }
        jdbcClient.sql("UPDATE products SET region = '야마구치현' WHERE id IN ('sake_dassai', 'whisky_yama')").update();
        for (String query : List.of("야", "야마")) {
            for (String lang : List.of("&lang=ko", "&lang=en", "")) {
                String url = "/v1/dogam/countries/392/products?q=" + query + lang;
                List<String> whole = ids(url + "&limit=50");
                assertThat(whole).as(url).hasSize(15).contains("sake_dassai", "whisky_yama", "sake_ko_3", "sake_en_3");
                List<String> walked = new ArrayList<>();
                String cursor = null;
                do {
                    Map<String, Object> page = get(url + "&limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
                    items(page).forEach(item -> walked.add((String) product(item).get("id")));
                    cursor = (String) page.get("next_cursor");
                } while (cursor != null);
                assertThat(walked).as(url).isEqualTo(whole);
                assertThat(ids(url + "&limit=50&category=위스키")).as(url).containsExactly("whisky_yama");
            }
        }

        restTemplate.exchange("/v1/users/me/products/tasted:batch", HttpMethod.POST, new HttpEntity<>(
                Map.of("items", List.of(Map.of("product_id", "sake_page_3"), Map.of("product_id", "sake_kubota"))), auth), Map.class);
        assertThat(names("/v1/dogam/countries/392/products?limit=50&lang=ko&tasted_only=true&q=야마", "id"))
                .containsExactly("sake_page_3");
    }

    /** 앱 {@code tests/collection/names.test.mjs}의 같은 표와 함께 바꾼다. 다르면 앱과 서버의 검색 결과가 갈린다. */
    @Test
    void namesAreTidiedTheSameWayAsInTheApp() {
        Map.ofEntries(
                Map.entry("맥켈란 쉐리 피니쉬", "멕켈란세리피니시"),
                Map.entry("Moët & Chandon", "moetchandon"),
                Map.entry("１８年 ＡＢＣ　Ⅳ", "18年abciv"),
                Map.entry("トラヂ・だっさい", "トラヂだっさい"),
                Map.entry("佐々木 〆張鶴 〇", "佐々木〆張鶴〇"),
                Map.entry("A≈B a〈b a©b 7×70 21▪12", "ababab7702112"),
                Map.entry("Anniversar\u200by\u00a0\u2003\ufeffStout", "anniversarystout"),
                Map.entry("100% _\\ ‘Home’ – “Smoked”", "100homesmoked")
        ).forEach((name, key) -> assertThat(jdbcClient.sql("SELECT product_name_key(:name)").param("name", name)
                .query(String.class).single()).as(name).isEqualTo(key));
    }

    @Test
    void renamingAndClearingKeepSearchUpToDate() {
        jdbcClient.sql("UPDATE products SET name_ko = '구보타', name_aliases = NULL WHERE id = 'sake_kubota'").update();
        assertThat(ids(JAPAN + "&q=구보타")).containsExactly("sake_kubota");
        assertThat(ids(JAPAN + "&q=쿠보타")).isEmpty();

        jdbcClient.sql("UPDATE products SET name_ko = NULL, name_en = NULL WHERE id = 'sake_kubota'").update();
        assertThat(ids(JAPAN + "&q=Kubota")).isEmpty();
        assertThat(ids(JAPAN + "&q=久保田")).containsExactly("sake_kubota");

        for (String name : List.of(" ", " 구보타", "가".repeat(201))) {
            assertThatThrownBy(() -> jdbcClient.sql("UPDATE products SET name_ko = :name WHERE id = 'sake_kubota'")
                    .param("name", name).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    @Test
    void typedSearchFindsDisplayNamesAndLetsTheUserChooseWhenUnsure() {
        for (String query : List.of("닷사이", "Dassai", "다 사이")) {
            Map<String, Object> result = lookup(Map.of("producer", query));
            assertThat(result).as(query).containsEntry("status", "HIT");
            assertThat((Map<String, Object>) result.get("product"))
                    .containsEntry("id", "sake_dassai").containsEntry("name", "獺祭")
                    .containsEntry("name_ko", "닷사이").containsEntry("name_en", "Dassai");
        }

        // 원어 이름이 "23"인 맥주보다 입력을 더 많이 설명하는 닷사이가 앞에 온다.
        assertThat(candidateIds(lookup(Map.of("producer", "닷사이 23")))).startsWith("sake_dassai");
        assertThat(candidateIds(lookup(Map.of("producer", "Kubota Junmai Daiginjo")))).containsExactly("sake_kubota");
        insertSake("sake_kamo", "鴨", "카모", "Kamo");
        assertThat(candidateIds(lookup(Map.of("producer", "카모 23")))).as("두 글자 이름").startsWith("sake_kamo");

        insertSake("sake_kubota_other", "窪田", "쿠보타", "Kubota");
        assertThat(candidateIds(lookup(Map.of("producer", "쿠보타"))))
                .containsExactly("sake_kubota", "sake_kubota_other");
    }

    @Test
    void longNamesAreFoundByWordsInEitherSpelling() {
        insertWhisky("mac_double", "맥캘란 12년 더블 캐스크", "Macallan 12 Year Old Double Cask");
        insertWhisky("mac_sherry", "맥캘란 18년 셰리 오크", "Macallan 18 Year Old Sherry Oak");
        insertWhisky("mac_1841", "맥캘란 1841 레플리카", "Macallan 1841 Replica");
        insertWhisky("cu_bocan", "쿠 보칸", "Cù Bòcan");

        Map.of("맥캘란 더블 캐스크", "mac_double",
                "더블캐스크 맥켈란", "mac_double",
                "맥켈란 쉐리", "mac_sherry",
                "macallan 오크", "mac_sherry",
                "cu bocan", "cu_bocan"
        ).forEach((query, id) -> {
            assertThat(ids(JAPAN + "&lang=ko&q=" + query)).as("목록 " + query).containsExactly(id);
            assertThat(foundIds(lookup(Map.of("producer", query)))).as("이름 찾기 " + query).containsExactly(id);
        });

        // 목록은 "맥캘란 18"까지만 친 순간에도 1841을 보여 주지만, 다 치고 찾을 때는 18년만 찾는다.
        assertThat(ids(JAPAN + "&lang=ko&q=맥캘란 18")).containsExactly("mac_1841", "mac_sherry");
        assertThat(foundIds(lookup(Map.of("producer", "맥캘란 18")))).containsExactly("mac_sherry");
        assertThat(ids(JAPAN + "&lang=ko&q=맥캘란 없는말")).isEmpty();
    }

    @Test
    void typedSearchIsCertainOnlyWhenOneProductMatches() {
        insertWhisky("jw_double_black", "조니워커 더블 블랙", "Johnnie Walker Double Black");
        insertWhisky("jw_black", "조니워커 블랙 라벨 12년", "Johnnie Walker Black Label 12 Year Old");
        assertThat(foundIds(lookup(Map.of("producer", "조니워커 블랙"))))
                .as("입력이 그대로 이어진 이름 먼저").containsExactly("jw_black", "jw_double_black");

        insertSake("sake_taketsuru", "竹鶴", "타케츠루", "Taketsuru");
        assertThat(lookup(Map.of("producer", "타케츠루"))).containsEntry("status", "HIT");
        insertWhisky("nikka_taketsuru", "닛카 타케츠루 17년", "Nikka Taketsuru 17 Year Old");
        assertThat(candidateIds(lookup(Map.of("producer", "타케츠루"))))
                .as("같은 이름의 사케와 위스키").containsExactly("sake_taketsuru", "nikka_taketsuru");
    }

    @Test
    void originalNameIsCertainOnlyWhenNoOtherNameFits() {
        insertNamed("jw_ghost", "Johnnie Walker Blue Ghost", "위스키",
                "조니워커 블루 라벨 고스트 앤 레어", "Johnnie Walker Blue Label Ghost and Rare");
        insertNamed("jw_blue", "Johnnie Walker Blue Label", "위스키", "조니워커 블루 라벨", "Johnnie Walker Blue Label");
        insertNamed("mac_12", "Macallan 12 year old", "위스키", "맥캘란 12년", "Macallan 12 Year Old");
        insertNamed("mac_12_oak", "Macallan 12 year old Oak", "위스키", "맥캘란 12년 오크", "Macallan 12 Year Old Oak");
        insertNamed("cutty", "Cutty Sark", "위스키", "커티 삭", "Cutty Sark");
        insertNamed("cutty_strong", "Cutty Sark Cask Strength", "위스키",
                "커티 삭 캐스크 스트렝스", "Cutty Sark Cask Strength");
        insertNamed("storm_a", "Talisker Storm", "위스키", "탈리스커 스톰 45.8%", "Talisker Storm 45.8%");
        insertNamed("storm_b", "Talisker Storm", "위스키", "탈리스커 스톰 45.8%", "Talisker Storm 45.8%");
        jdbcClient.sql("INSERT INTO product_groups (product_id, group_id) SELECT id, 'storm_b' FROM products "
                + "WHERE id LIKE 'storm_%'").update();
        insertProduct("beer_king", "The King", "맥주");
        insertWhisky("king_street", "그레이트 킹 스트리트", "Great King Street");
        insertWhisky("king_man", "킹스맨", "Kingsman");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        assertThat(candidateIds(lookup(Map.of("producer", "johnnie walker blue"))))
                .as("이름 일부만 적으면 고르게 한다").containsExactly("jw_blue", "jw_ghost");
        Map.of("Johnnie Walker Blue Label", "jw_blue",
                "macallan 12", "mac_12",
                "cutty sark cask strength", "cutty_strong",
                "talisker storm", "storm_a",
                "king", "beer_king"
        ).forEach((query, id) -> {
            Map<String, Object> result = lookup(Map.of("producer", query));
            assertThat(result).as(query).containsEntry("status", "HIT");
            assertThat(product(result)).as(query).containsEntry("id", id);
        });
    }

    @Test
    void wholeOriginalNameIsNotCertainWhenAnotherProductHasTheSameName() {
        insertNamed("dalmore_40", "Dalmore 50 year old", "위스키", "달모어 50년", "Dalmore 50 Year Old");
        insertNamed("dalmore_52", "The Dalmore, 50 year old", "위스키", "달모어 50년", "Dalmore 50 Year Old");
        insertNamed("dalmore_oak", "Dalmore 50 year old Oak", "위스키", "달모어 50년 오크", "Dalmore 50 Year Old Oak");
        setAbv("dalmore_40", 40.0);
        setAbv("dalmore_52", 52.8);
        insertProduct("beer_sakura", "Sakura", "맥주");
        insertSake("sake_sakura", "櫻", "사쿠라", "Sakura");
        insertProduct("beer_hakuro", "Hakuro Ale", "맥주");
        insertSake("sake_hakuro", "白露", "하쿠로", "Hakuro");
        insertProduct("beer_atlas", "Atlas Reserve", "맥주");
        insertProduct("wine_atlas", "Atlas Reserve", "와인");
        for (String id : List.of("zeta_1", "zeta_2", "zeta_3")) {
            insertNamed(id, "Zeta", "위스키", "제타", "Zeta");
            setAbv(id, 40.0);
        }
        insertNamed("zeta_strong", "ゼータ", "위스키", "제타", "Zeta");
        setAbv("zeta_strong", 52.0);
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        assertThat(candidateIds(lookup(Map.of("producer", "Dalmore 50")))).as("그대로 적은 이름이 먼저")
                .containsExactly("dalmore_40", "dalmore_52");
        assertThat(candidateIds(lookup(Map.of("producer", "sakura")))).containsExactly("beer_sakura", "sake_sakura");
        assertThat(candidateIds(lookup(Map.of("producer", "hakuro")))).as("이름 전체가 맞는 쪽이 먼저")
                .containsExactly("sake_hakuro", "beer_hakuro");
        assertThat(product(lookup(Map.of("producer", "Hakuro Ale")))).containsEntry("id", "beer_hakuro");
        assertThat(candidateIds(lookup(Map.of("producer", "atlas reserve")))).as("이름을 붙이지 않은 상품끼리")
                .containsExactly("beer_atlas", "wine_atlas");
        assertThat(candidateIds(lookup(Map.of("producer", "zeta")))).as("같은 이름이 여럿이면 도수마다 하나씩")
                .containsExactly("zeta_1", "zeta_strong");
        setAbv("zeta_1", null);
        assertThat(candidateIds(lookup(Map.of("producer", "zeta")))).as("먼저 찾은 상품의 도수를 몰라도 나머지끼리 다르다")
                .containsExactly("zeta_1", "zeta_2", "zeta_strong");
        assertThat(lookup(Map.of("producer", "Dalmore 50 year old oak"))).containsEntry("status", "HIT");

        setAbv("dalmore_52", null);
        assertThat(product(lookup(Map.of("producer", "Dalmore 50")))).as("도수를 모르면 같은 상품일 수 있다")
                .containsEntry("id", "dalmore_40");
    }

    @Test
    void wholeNameMadeOfCommonWordsIsNotCrowdedOutByDescriptions() {
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, search_text, doc_tokens, search_tokens)
                SELECT 'ale_' || n, 'Ale ' || n, '맥주', '일본', 'gold', 'big juicy', '{big,juicy}', '{big,juicy}'
                FROM generate_series(1, 600) AS n
                """).update();
        insertProduct("beer_juicy", "Big Juicy", "맥주");
        insertProduct("beer_juicy_strong", "BIG Juicy", "맥주");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        assertThat(product(lookup(Map.of("producer", " big juicy")))).containsEntry("id", "beer_juicy");
        setAbv("beer_juicy", 6.1);
        setAbv("beer_juicy_strong", 8.5);
        assertThat(candidateIds(lookup(Map.of("producer", "big juicy"))))
                .containsExactly("beer_juicy", "beer_juicy_strong");
    }

    @Test
    void commonWordsFindProductsOnlyTogether() {
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, search_text, doc_tokens, search_tokens)
                SELECT word || n, initcap(word), '맥주', '일본', 'gold', word, ARRAY[word], ARRAY[word]
                FROM (VALUES ('harvest', 1200), ('summer', 1300), ('winter', 1100)) AS words(word, products),
                     generate_series(1, products) AS n
                """).update();
        insertProduct("both", "Summer Harvest", "맥주");
        insertProduct("rare", "Yuzu Winter", "맥주");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        // 흔한 단어 둘이 함께 든 상품은 하나만 든 상품 수천 개가 있어도 찾는다.
        assertThat(product(lookup(Map.of("brand", "Harvest", "expression", "Summer", "category", "맥주"))))
                .containsEntry("id", "both");
        assertThat(foundIds(lookup(Map.of("producer", "summer harvest winter")))).containsExactly("both");
        // 드문 단어는 하나만 겹쳐도 찾는다.
        assertThat(foundIds(lookup(Map.of("producer", "yuzu summer")))).containsExactly("rare");
        // 함께 든 상품이 없으면 가장 드문 단어로만 찾는다.
        assertThat(foundIds(lookup(Map.of("producer", "summer winter"))))
                .isNotEmpty().allMatch(id -> id.toString().startsWith("winter") || id.equals("rare"));
        // 흔한 단어 하나만 입력했으면 그 단어로 찾는다. 없는 단어가 섞여도 같다.
        assertThat(foundIds(lookup(Map.of("producer", "summer")))).isNotEmpty();
        assertThat(foundIds(lookup(Map.of("brand", "Summer", "expression", "Zzz", "category", "맥주")))).isNotEmpty();
    }

    @Test
    void koreanNameDoesNotFindProductsSharingOnlyACommonNumberOrWord() {
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, search_text, doc_tokens, search_tokens)
                SELECT word || n, initcap(word), '와인', '프랑스', 'gold', word, ARRAY[word], ARRAY[word]
                FROM (VALUES ('2016'), ('리저브')) AS words(word), generate_series(1, 1100) AS n
                """).update();
        insertNamed("latour", "Château Latour 2016", "와인", "샤토 라투르 2016", "Château Latour 2016");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        assertThat(product(lookup(Map.of("producer", "샤토 라투르 2016")))).containsEntry("id", "latour");
        assertThat(lookup(Map.of("producer", "토버모리 2016"))).containsEntry("status", "MISS");
        assertThat(lookup(Map.of("producer", "토버모리 그랑 리저브"))).containsEntry("status", "MISS");
        // 그 단어만 입력했으면 그 단어로 찾는다.
        assertThat(foundIds(lookup(Map.of("producer", "2016")))).isNotEmpty();
        assertThat(foundIds(lookup(Map.of("producer", "리저브")))).isNotEmpty();
    }

    @Test
    void koreanLabelIsComparedWithKoreanNames() {
        insertNamed("cass", "Cass Fresh", "맥주", "카스 프레시", "Cass Fresh", "카스 후레쉬", "카스");
        insertNamed("ob", "OB Lager Beer", "맥주", "OB 라거", "OB Lager Beer", "오비 맥주");
        insertNamed("frontera", "Zenne y Frontera", "맥주", "젠느 이 프론테라", "Zenne y Frontera");
        insertNamed("mac_double", "Macallan 12 Double Cask", "위스키", "맥캘란 12년 더블 캐스크", "Macallan 12 Double Cask");
        insertNamed("wine_2015", "Bonnet 2015 Blanc", "와인", "샤또 보네 블랑 2015", "Château Bonnet Blanc 2015");
        insertNamed("sake_cass", "かす", "사케", "카스", "Kasu");

        // 제조사나 수입사는 상품 이름에 없어도 된다.
        assertHit("cass", Map.of("producer", "오비맥주", "brand", "카스", "expression", "프레시", "category", "맥주"));
        assertHit("cass", Map.of("producer", "오비맥주", "expression", "카스 후레쉬 생맥주 500ml", "category", "맥주"));
        assertHit("mac_double", Map.of(
                "producer", "디앤피스피리츠", "brand", "맥켈란", "expression", "더블 캐스크", "age", "12", "category", "위스키"));
        assertHit("wine_2015", Map.of(
                "producer", "Château Bonnet", "expression", "샤또 보네 블랑", "vintage", "2015", "category", "와인"));
        // 글자를 틀리게 읽었거나 단어가 빠졌거나 연도가 다르면 사용자가 고르게 한다.
        assertThat(candidateIds(lookup(Map.of("expression", "샤또 보테 블랑", "vintage", "2015", "category", "와인"))))
                .containsExactly("wine_2015");
        assertThat(candidateIds(lookup(Map.of("brand", "맥캘란", "expression", "캐스크", "category", "위스키"))))
                .containsExactly("mac_double");
        assertThat(candidateIds(lookup(Map.of("expression", "샤또 보네 블랑", "vintage", "2019", "category", "와인"))))
                .containsExactly("wine_2015");
        // 회사만 같거나 이름 속의 글자가 우연히 맞는 상품은 보여 주지 않는다.
        assertMiss(Map.of("producer", "오비맥주", "brand", "한맥", "category", "맥주"));
        assertMiss(Map.of("producer", "하이트진로", "brand", "테라", "category", "맥주"));
        // 주종을 모르면 이름이 같은 다른 주종도 함께 보여 준다.
        assertThat(candidateIds(lookup(Map.of("brand", "카스", "confidence", 0.9)))).contains("cass", "sake_cass");
    }

    @Test
    void koreanLabelIsNotCertainWhenOnlyPartOfTheNameIsTheSame() {
        insertNamed("fresh", "Fresh Ale", "맥주", "프레시", "Fresh Ale");
        insertNamed("klaud", "Kloud", "맥주", "클라우드", "Kloud");
        insertNamed("klaud_light", "Lotte Kloud Light", "맥주", "롯데 클라우드 라이트", "Lotte Kloud Light");

        // 상표까지 읽었는데 나머지만 같으면 다른 상품일 수 있다.
        assertThat(candidateIds(lookup(Map.of("brand", "카스", "expression", "프레시", "category", "맥주"))))
                .containsExactly("fresh");
        assertHit("klaud", Map.of("producer", "오비맥주", "brand", "Kloud", "expression", "클라우드", "category", "맥주"));
        // 생산자까지 들어간 이름이 있어도 나머지가 이름 전체와 같은 상품을 빠뜨리지 않는다.
        assertThat(candidateIds(lookup(Map.of("producer", "롯데", "expression", "클라우드", "category", "맥주"))))
                .containsExactly("klaud", "klaud_light");
        // 주종만 적혀 있으면 견줄 이름이 없다.
        assertMiss(Map.of("expression", "위스키", "age", "12", "category", "위스키"));
    }

    @Test
    void scannedLabelWithOnlyTheProducerIsNotATypedSearch() {
        insertProduct("beer_sakura", "Sakura", "맥주");
        insertSake("sake_sakura", "櫻", "사쿠라", "Sakura");

        assertThat(scan(Map.of("producer", "Sakura"))).containsEntry("status", "HIT")
                .extracting("product.id").isEqualTo("beer_sakura");
        assertThat(scan(Map.of("producer", "사쿠라"))).containsEntry("status", "HIT")
                .extracting("product.id").isEqualTo("sake_sakura");
    }

    @Test
    void koreanLabelTellsSameNamedProductsApartByStrength() {
        insertNamed("dalmore_40", "Dalmore 50 A", "위스키", "달모어 50년", "Dalmore 50 Year Old");
        insertNamed("dalmore_52", "Dalmore 50 B", "위스키", "달모어 50년", "Dalmore 50 Year Old");
        setAbv("dalmore_40", 40.0);
        setAbv("dalmore_52", 52.8);

        assertThat(candidateIds(lookup(Map.of("producer", "달모어", "age", "50", "category", "위스키"))))
                .contains("dalmore_40", "dalmore_52");
        assertHit("dalmore_52", Map.of("producer", "달모어", "age", "50", "abv", 52.8, "category", "위스키"));
    }

    /** 사진 대신 라벨에서 읽은 값을 보낸다. */
    private Map<String, Object> scan(Map<String, String> label) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        label.forEach(form::add);
        HttpHeaders multipart = new HttpHeaders();
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        Map<String, Object> scan = restTemplate.postForObject("/scan", new HttpEntity<>(form, multipart), Map.class);
        return (Map<String, Object>) scan.get("result");
    }

    private void assertHit(String id, Map<String, Object> label) {
        Map<String, Object> result = lookup(label);
        assertThat(result).as(label.toString()).containsEntry("status", "HIT");
        assertThat(product(result)).as(label.toString()).containsEntry("id", id);
    }

    /** 웹 검색은 하지 않는다고 밝혀야 못 찾은 라벨을 웹에서 찾지 않는다. */
    private void assertMiss(Map<String, Object> label) {
        Map<String, Object> body = new HashMap<>(label);
        body.put("web_search", false);
        assertThat(lookup(body)).as(label.toString()).containsEntry("status", "MISS");
    }

    @Test
    void labelWithHundredsOfCommonWordsIsStillSearched() {
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, search_text, doc_tokens, search_tokens)
                SELECT 'long_' || n, 'Long ' || n, '맥주', '일본', 'gold', words.text,
                       string_to_array(words.text, ' '), string_to_array(words.text, ' ')
                FROM (SELECT string_agg('word' || w, ' ') AS text FROM generate_series(1, 600) AS w) AS words,
                     generate_series(1, 1100) AS n
                """).update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
        String label = IntStream.rangeClosed(1, 600).mapToObj(n -> "word" + n).collect(Collectors.joining(" "));

        assertThat(lookup(Map.of("expression", label))).containsKey("status").doesNotContainKey("error");
    }

    @Test
    void lookupIsUnavailableWhileThereAreNoActiveProducts() {
        jdbcClient.sql("UPDATE products SET is_active = false").update();

        assertThat(restTemplate.postForEntity("/lookup", Map.of("producer", "Hibiki 17"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void typedNumbersMatchWholeNumbersInAnySpelling() {
        insertWhisky("mac_18", "맥캘란 18년 셰리 오크", "Macallan 18 Year Old Sherry Oak");
        insertWhisky("mac_1841", "맥캘란 1841 레플리카", "Macallan 1841 Replica");
        insertWhisky("gf_15", "글렌피딕 15년", "Glenfiddich 15 Year Old");
        insertWhisky("ardbeg_an_oa", "아드벡 안 오", "Ardbeg An Oa", "아드벡 46.6");
        insertSake("sake_45", "四割五分", "준마이 ４５", "Junmai ４５");

        for (String query : List.of("맥캘란 18", "맥캘란 １８", "맥캘란18", "맥캘란 18년", "맥캘란\u00a018", "맥캘란\u300018년")) {
            assertThat(foundIds(lookup(Map.of("producer", query)))).as(query).containsExactly("mac_18");
        }
        assertThat(ids("/v1/dogam/countries/392/products?q={q}", "맥캘란\u2003셰리")).containsExactly("mac_18");
        assertThat(lookup(Map.of("producer", "글렌피딕 5년"))).as("15년이 아니다").containsEntry("status", "MISS");
        assertThat(foundIds(lookup(Map.of("producer", "아드벡 46.6")))).as("다른 표기에만 있는 숫자")
                .containsExactly("ardbeg_an_oa");
        assertThat(product(lookup(Map.of("producer", "준마이 45")))).as("저장된 이름의 숫자가 전각")
                .containsEntry("id", "sake_45");
    }

    @Test
    void wholeOriginalNameWinsOverABetterScoringProduct() {
        insertProduct("wine_plain", "Mondavi 2010 Cabernet Sauvignon (Oakville)", "와인");
        insertProduct("wine_reserve", "Mondavi 2010 Reserve Cabernet Sauvignon (Oakville)", "와인");
        jdbcClient.sql("UPDATE products SET description = 'Dark fruit, cedar and firm tannins for long aging' "
                + "WHERE id = 'wine_reserve'").update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        Map.of("Mondavi 2010 Cabernet Sauvignon (Oakville)", "wine_plain",
                "mondavi 2010 reserve cabernet sauvignon oakville", "wine_reserve"
        ).forEach((query, id) -> {
            Map<String, Object> result = lookup(Map.of("producer", query));
            assertThat(result).as(query).containsEntry("status", "HIT");
            assertThat(product(result)).as(query).containsEntry("id", id);
        });
    }

    @Test
    void typedSearchDropsPartialMatchesOnceEveryWordIsFound() {
        insertProduct("gf_12", "Glenfiddich 12", "위스키");
        insertProduct("gf_15", "Glenfiddich 15", "위스키");
        insertProduct("gf_other", "Glenfiddich 15년 1984 sherry hogshead independent", "위스키");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
        assertThat(candidateIds(lookup(Map.of("producer", "글렌피딕 15년")))).as("원어 이름만 있을 때").contains("gf_12");

        jdbcClient.sql("UPDATE products SET name_ko = '글렌피딕 ' || right(id, 2) || '년' WHERE id IN ('gf_12', 'gf_15')")
                .update();
        assertThat(candidateIds(lookup(Map.of("producer", "글렌피딕 15년"))))
                .as("12년은 빠지고, 이름을 아직 안 붙인 상품은 단어가 모두 맞으면 남는다").containsExactly("gf_15", "gf_other");
    }

    @Test
    void typedSearchShowsLinkedDuplicatesOnce() {
        insertWhisky("talisker_a", "탈리스커 10년", "Talisker 10 Year Old");
        insertWhisky("talisker_b", "탈리스커 10년", "Talisker 10 Year Old");
        assertThat(candidateIds(lookup(Map.of("producer", "탈리스커 10년")))).containsExactly("talisker_a", "talisker_b");

        jdbcClient.sql("INSERT INTO product_groups (product_id, group_id) SELECT id, 'talisker_b' FROM products "
                + "WHERE id LIKE 'talisker_%'").update();
        Map<String, Object> linked = lookup(Map.of("producer", "탈리스커 10년"));
        assertThat(linked).containsEntry("status", "HIT");
        assertThat(product(linked)).as("먼저 등록한 상품").containsEntry("id", "talisker_a");
        assertThat(foundIds(lookup(Map.of("producer", "탈리스커 10년 700ml")))).containsExactly("talisker_a");
    }

    @Test
    void linkedDuplicatesAreTheSameProductHoweverTheyAreFound() {
        insertProduct("alpha_old", "Alpha Reserve Malt", "위스키");
        insertNamed("alpha_new", "Alpha Reserve Malt bottling", "위스키", "알파 리저브", "Alpha Reserve");
        insertWhisky("alpha_peated", "알파 리저브 피티드", "Alpha Reserve Peated");
        jdbcClient.sql("INSERT INTO product_groups (product_id, group_id) SELECT id, 'alpha_new' FROM products "
                + "WHERE id IN ('alpha_old', 'alpha_new')").update();
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();

        assertThat(product(lookup(Map.of("brand", "Alpha", "expression", "Malt")))).as("라벨")
                .containsEntry("id", "alpha_old");
        assertThat(foundIds(lookup(Map.of("producer", "Alpha Reserve")))).as("원어 이름").containsExactly("alpha_old");
        assertThat(foundIds(lookup(Map.of("producer", "알파 리저브")))).as("한글 이름")
                .containsExactly("alpha_old", "alpha_peated");
        assertThat(foundIds(lookup(Map.of("producer", "알파 리저브 700ml")))).as("이름 앞부분")
                .containsExactly("alpha_old");
    }

    @Test
    void newlyAddedDuplicateDoesNotReplaceTheProductAlreadyFoundByLabel() {
        insertProduct("founders_old", "Glenlivet Founders Reserve 40% bottle", "위스키");
        insertProduct("nadurra", "Glenlivet Nadurra", "위스키");
        insertProduct("nadurra_oloroso", "Glenlivet Nadurra Oloroso matured", "위스키");
        insertProduct("founders_new", "Glenlivet Founders Reserve", "위스키");
        jdbcClient.sql("REFRESH MATERIALIZED VIEW product_term_stats").update();
        Map<String, Object> clear = Map.of("brand", "Glenlivet", "expression", "Founders Reserve", "category", "위스키");
        Map<String, Object> partial = Map.of("brand", "Glenlivet", "category", "위스키");
        assertThat(product(lookup(clear))).as("묶기 전에는 이름이 더 비슷한 쪽").containsEntry("id", "founders_new");
        assertThat(candidateIds(lookup(partial))).containsExactly("nadurra", "founders_new", "nadurra_oloroso");

        jdbcClient.sql("INSERT INTO product_groups (product_id, group_id) SELECT id, 'founders_new' FROM products "
                + "WHERE id LIKE 'founders_%'").update();
        assertThat(product(lookup(clear))).as("먼저 있던 상품").containsEntry("id", "founders_old");
        assertThat(candidateIds(lookup(partial))).as("묶인 상품은 한 번만")
                .containsExactly("nadurra", "founders_old", "nadurra_oloroso");
        assertThat(product(scan(Map.of("producer", "Glenlivet", "expression", "Founders Reserve")))).as("촬영")
                .containsEntry("id", "founders_old");

        jdbcClient.sql("UPDATE products SET is_active = false WHERE id = 'founders_old'").update();
        assertThat(product(lookup(clear))).as("먼저 있던 상품이 비활성").containsEntry("id", "founders_new");
    }

    @Test
    void lookupByOriginalNameAndByLabelTextStaysTheSame() {
        assertThat((Map<String, Object>) lookup(Map.of("producer", "Yamazaki 12")).get("product"))
                .containsEntry("id", "whisky_yama").containsEntry("name_ko", null);
        // 라벨에서 읽은 글자는 원어 이름과만 비교한다.
        assertThat(lookup(Map.of("brand", "Dassai", "category", "사케"))).containsEntry("status", "MISS");
        assertThat(lookup(Map.of("producer", " "))).containsEntry("status", "MISS");
    }

    @Test
    void everyProductResponseCarriesBothNames() {
        jdbcClient.sql("""
                INSERT INTO user_products (user_id, product_id, is_favorite, tasted_at)
                VALUES (:userId, 'sake_dassai', true, now()), (:userId, 'whisky_yama', false, now())
                """).param("userId", userId).update();
        jdbcClient.sql("""
                INSERT INTO scan_histories (id, user_id, matched_product_id, result_status, extraction, candidates)
                VALUES (:id, :userId, 'sake_dassai', 'HIT', '{}'::jsonb, '[]'::jsonb)
                """).param("id", UUID.randomUUID()).param("userId", userId).update();
        restTemplate.exchange("/v1/products/sake_dassai/reviews", HttpMethod.POST,
                new HttpEntity<>(Map.of("type", "short", "scores", Map.of(
                        "sweet", 7, "acidity", 4, "umami", 8, "body", 5, "fruity", 9)), auth), Map.class);

        jdbcClient.sql("""
                INSERT INTO flavor_observations (product_id, source_type, source_key, sweet, acidity, umami, fruity,
                                                 model_name, prompt_version)
                VALUES ('whisky_yama', 'product_ai', 'names', 7, 4, 8, 9, 'claude-opus-5-5', 'v2')
                """).update();
        tasteSpaceCacheService.evictAll();
        assertNamed((Map<String, Object>) items(get("/v1/products/whisky_yama/recommendations")).get(0).get("product"));
        assertNamed(get("/v1/products/sake_dassai"));
        assertNamed((Map<String, Object>) items(get("/v1/users/me/products")).stream()
                .map(item -> item.get("product"))
                .filter(product -> "sake_dassai".equals(((Map<String, Object>) product).get("id")))
                .findFirst().orElseThrow());
        assertNamed((Map<String, Object>) items(get("/v1/users/me/scans")).get(0).get("matched_product"));
        assertNamed((Map<String, Object>) items(get("/v1/users/me/reviews")).get(0).get("product"));
        List<Map<String, Object>> recent = (List<Map<String, Object>>) get("/v1/users/me/taste-report").get("recent");
        assertThat(recent).extracting(item -> product(item).get("name_ko")).containsExactlyInAnyOrder("닷사이", null);
        assertThat(get("/v1/products/whisky_yama")).containsEntry("name_ko", null).containsEntry("name_en", null);
    }

    @Test
    void namedListReadsOnlyOnePageFromEachIndex() {
        jdbcClient.sql("""
                INSERT INTO products (id, name, category, country, source, name_ko, name_en)
                SELECT 'many_' || lpad(n::text, 5, '0'), 'Original ' || n, '사케', '일본', 'gold',
                       CASE WHEN n % 10 = 0 THEN '이름' || n END, CASE WHEN n % 10 = 0 THEN 'Name ' || n END
                FROM generate_series(1, 20000) AS n
                """).update();
        jdbcClient.sql("ANALYZE products").update();
        try {
            for (NameLanguage language : NameLanguage.values()) {
                DogamRepository.BuiltQuery built = dogamRepository.buildCountryProductsByNameQuery(
                        "392", null, null, null, false, language, null, 51);
                var query = jdbcClient.sql("EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF, SUMMARY OFF) " + built.sql());
                for (Map.Entry<String, Object> param : built.params().entrySet()) {
                    query = query.param(param.getKey(), param.getValue());
                }
                assertThat(String.join("\n", query.query(String.class).list()))
                        .contains("ix_products_dogam_iso_" + (language == NameLanguage.KO ? "name_ko" : "name_en"))
                        .contains("ix_products_dogam_iso_name on")
                        .doesNotContain("Seq Scan");
            }
        } finally {
            jdbcClient.sql("DELETE FROM products WHERE id LIKE 'many_%'").update();
            jdbcClient.sql("ANALYZE products").update();
        }
    }

    private void assertNamed(Map<String, Object> product) {
        assertThat(product).containsEntry("name", "獺祭").containsEntry("name_ko", "닷사이")
                .containsEntry("name_en", "Dassai");
    }

    private Map<String, Object> get(String url) {
        ResponseEntity<Map> response = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(auth), Map.class);
        assertThat(response.getStatusCode().value()).as(url).isEqualTo(200);
        return response.getBody();
    }

    private Map<String, Object> lookup(Map<String, Object> body) {
        return restTemplate.postForObject("/lookup", body, Map.class);
    }

    private List<Object> candidateIds(Map<String, Object> result) {
        assertThat(result).containsEntry("status", "AMBIGUOUS");
        return foundIds(result);
    }

    /** 확정했으면 그 상품, 아니면 후보들. */
    private List<Object> foundIds(Map<String, Object> result) {
        List<Map<String, Object>> found = "HIT".equals(result.get("status"))
                ? List.of(result)
                : (List<Map<String, Object>>) result.get("candidates");
        return found.stream().map(item -> product(item).get("id")).toList();
    }

    private List<String> ids(String url, Object... variables) {
        Map<String, Object> page = restTemplate.getForObject(url, Map.class, variables);
        return items(page).stream().map(item -> (String) product(item).get("id")).toList();
    }

    private List<Object> names(String url, String field) {
        return items(get(url)).stream().map(item -> product(item).get(field)).toList();
    }

    private static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    private static Map<String, Object> product(Map<String, Object> item) {
        return (Map<String, Object>) item.get("product");
    }
}
