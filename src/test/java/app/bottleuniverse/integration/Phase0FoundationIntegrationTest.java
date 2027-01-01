package app.bottleuniverse.integration;

import app.bottleuniverse.config.AiProperties;
import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Phase0FoundationIntegrationTest extends PostgresRedisTestcontainersBase {

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private AiProperties aiProperties;

    @Autowired
    private ServletWebServerApplicationContext webServerContext;

    @BeforeEach
    void cleanProducts() {
        jdbcClient.sql("DELETE FROM flavor_observations").update();
        jdbcClient.sql("DELETE FROM product_reviews").update();
        jdbcClient.sql("DELETE FROM scan_histories").update();
        jdbcClient.sql("DELETE FROM user_products").update();
        jdbcClient.sql("DELETE FROM products").update();
    }

    @Test
    void requestsRunOnPlatformThreads() throws Exception {
        CompletableFuture<Boolean> virtual = new CompletableFuture<>();
        ((TomcatWebServer) webServerContext.getWebServer()).getTomcat().getConnector().getProtocolHandler().getExecutor()
                .execute(() -> virtual.complete(Thread.currentThread().isVirtual()));

        assertThat(virtual.get(5, TimeUnit.SECONDS)).as("application.yml의 spring.threads.virtual.enabled 설명 참고").isFalse();
    }

    @Test
    void flywayV1CreatesAll11TablesMaterializedViewAndSearchTrigger() {
        List<String> tables = jdbcClient.sql("""
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                ORDER BY table_name
                """).query(String.class).list();

        assertThat(tables).contains(
                "users",
                "social_accounts",
                "email_verifications",
                "refresh_sessions",
                "products",
                "product_sources",
                "external_reviews",
                "product_reviews",
                "flavor_observations",
                "user_products",
                "scan_histories"
        );

        String matView = jdbcClient.sql("""
                SELECT matviewname
                FROM pg_matviews
                WHERE schemaname = 'public' AND matviewname = 'product_term_stats'
                """).query(String.class).single();
        assertThat(matView).isEqualTo("product_term_stats");

        // Verify products_search_document trigger populates search_doc tsvector automatically
        jdbcClient.sql("""
                INSERT INTO products (id, name, brand, category, country, source, search_text, doc_tokens, search_tokens)
                VALUES ('whisky_t1', 'Lagavulin 16', 'Lagavulin', '위스키', '스코틀랜드', 'gold',
                        'lagavulin 16 islay single malt', ARRAY['lagavulin','16'], ARRAY['lagavulin','16'])
                """).update();

        Boolean matched = jdbcClient.sql("""
                SELECT search_doc @@ to_tsquery('simple', 'lagavulin & islay')
                FROM products WHERE id = 'whisky_t1'
                """).query(Boolean.class).single();
        assertThat(matched).isTrue();

        // Verify CHECK constraint rejects invalid category
        assertThatThrownBy(() -> jdbcClient.sql("""
                INSERT INTO products (id, name, category, source)
                VALUES ('bad_cat', 'Invalid Spirit', '소주', 'gold')
                """).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void flywayBaselineOnMigratePreservesExistingAlembic0007DataAndAppliesV2Backfill() {
        String legacySchema = "legacy_alembic_sim";
        jdbcClient.sql("DROP SCHEMA IF EXISTS " + legacySchema + " CASCADE").update();
        jdbcClient.sql("CREATE SCHEMA " + legacySchema).update();
        jdbcClient.sql("CREATE TABLE " + legacySchema + ".alembic_version (version_num VARCHAR(32) PRIMARY KEY)").update();
        jdbcClient.sql("INSERT INTO " + legacySchema + ".alembic_version VALUES ('0007_products_country_name')").update();
        jdbcClient.sql("""
                CREATE TABLE legacy_alembic_sim.products (
                    id TEXT PRIMARY KEY,
                    name TEXT NOT NULL,
                    brand TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT '위스키',
                    country TEXT NOT NULL DEFAULT '',
                    region TEXT NOT NULL DEFAULT '',
                    variety TEXT NOT NULL DEFAULT '',
                    image_url TEXT,
                    is_active BOOLEAN NOT NULL DEFAULT true
                )
                """).update();
        jdbcClient.sql("""
                INSERT INTO legacy_alembic_sim.products (id, name, category, country, region, is_active)
                VALUES ('existing_1', 'Ardbeg 10', '위스키', '스코틀랜드', 'Islay', true)
                """).update();
        jdbcClient.sql("""
                CREATE TABLE legacy_alembic_sim.flavor_observations (
                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                    product_id TEXT NOT NULL,
                    source_type VARCHAR(20) NOT NULL,
                    review_id UUID,
                    source_key TEXT,
                    external_review_id TEXT,
                    sweet SMALLINT,
                    CONSTRAINT ck_flavor_observations_owner CHECK (
                        (source_type IN ('short_review','long_review_llm')) = (review_id IS NOT NULL) AND
                        (source_type = 'product_ai') = (source_key IS NOT NULL)
                    ),
                    CONSTRAINT ck_flavor_observations_external CHECK (
                        (source_type <> 'external_review' OR external_review_id IS NOT NULL) AND
                        (external_review_id IS NULL OR source_type IN ('external_review','product_ai'))
                    )
                )
                """).update();
        jdbcClient.sql("""
                INSERT INTO legacy_alembic_sim.flavor_observations
                    (product_id, source_type, review_id, source_key, external_review_id, sweet)
                VALUES
                    ('existing_1', 'short_review', gen_random_uuid(), NULL, NULL, 1),
                    ('existing_1', 'external_review', NULL, NULL, 'ext_1', 2),
                    ('existing_1', 'product_ai', NULL, 'ai:1', NULL, 3),
                    ('existing_1', 'product_ai', NULL, 'ai:2', 'ext_2', 4)
                """).update();
        jdbcClient.sql("""
                CREATE TABLE legacy_alembic_sim.refresh_sessions (
                    id VARCHAR(36) PRIMARY KEY,
                    user_id VARCHAR(36) NOT NULL,
                    token_hash VARCHAR(64) NOT NULL UNIQUE,
                    expires_at TIMESTAMPTZ NOT NULL,
                    revoked_at TIMESTAMPTZ,
                    replaced_by_id VARCHAR(36),
                    created_at TIMESTAMPTZ NOT NULL
                )
                """).update();
        jdbcClient.sql("""
                INSERT INTO legacy_alembic_sim.refresh_sessions (id, user_id, token_hash, expires_at, revoked_at, replaced_by_id, created_at)
                VALUES
                    ('sess-legacy-root', 'user-1', repeat('a', 64), NOW() + INTERVAL '30 days', NOW() - INTERVAL '1 day', 'sess-legacy-child', NOW() - INTERVAL '2 days'),
                    ('sess-legacy-child', 'user-1', repeat('b', 64), NOW() + INTERVAL '30 days', NULL, NULL, NOW() - INTERVAL '1 day')
                """).update();

        Flyway legacyFlyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(legacySchema)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .load();

        var result = legacyFlyway.migrate();
        assertThat(result.migrationsExecuted).isGreaterThanOrEqualTo(1);

        String preservedName = jdbcClient.sql("SELECT name FROM " + legacySchema + ".products WHERE id = 'existing_1'")
                .query(String.class).single();
        assertThat(preservedName).isEqualTo("Ardbeg 10");

        // V13의 느슨한 제약에 기존 점수가 모두 맞고, 원문 없는 외부 점수도 들어간다
        jdbcClient.sql("""
                INSERT INTO legacy_alembic_sim.flavor_observations (product_id, source_type, source_key, sweet)
                VALUES ('existing_1', 'external_review', 'site:1', 5)
                """).update();
        assertThat(jdbcClient.sql("SELECT sweet FROM " + legacySchema + ".flavor_observations ORDER BY sweet")
                .query(Integer.class).list()).containsExactly(1, 2, 3, 4, 5);

        // V3 migration must backfill country_iso for legacy Alembic rows
        String backfilledIso = jdbcClient.sql("SELECT country_iso FROM " + legacySchema + ".products WHERE id = 'existing_1'")
                .query(String.class).single();
        assertThat(backfilledIso).isEqualTo("826");

        // Recursive CTE must backfill rotated legacy chain to its root session id
        String childFamily = jdbcClient.sql("SELECT family_id FROM " + legacySchema + ".refresh_sessions WHERE id = 'sess-legacy-child'")
                .query(String.class).single();
        assertThat(childFamily).isEqualTo("sess-legacy-root");

        // Expand-phase rollback compatibility: FastAPI-style INSERT omitting family_id & absolute_expires_at succeeds
        jdbcClient.sql("""
                INSERT INTO legacy_alembic_sim.refresh_sessions (id, user_id, token_hash, expires_at, created_at)
                VALUES ('sess-fastapi-rollback', 'user-1', repeat('c', 64), NOW() + INTERVAL '30 days', NOW())
                """).update();
        Long insertedCount = jdbcClient.sql("SELECT COUNT(*) FROM " + legacySchema + ".refresh_sessions WHERE id = 'sess-fastapi-rollback'")
                .query(Long.class).single();
        assertThat(insertedCount).isEqualTo(1L);

        String alembicRev = jdbcClient.sql("SELECT version_num FROM " + legacySchema + ".alembic_version")
                .query(String.class).single();
        assertThat(alembicRev).isEqualTo("0007_products_country_name");
    }

    @Test
    @SuppressWarnings("unchecked")
    void healthEndpointMatchesFastApiContractForEmptyAndPopulatedCatalog() {
        ResponseEntity<Map> emptyResp = restTemplate.getForEntity("/health", Map.class);
        assertThat(emptyResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(emptyResp.getBody()).isNotNull();
        assertThat(emptyResp.getBody().get("status")).isEqualTo("degraded");
        assertThat(((Number) emptyResp.getBody().get("dataset_size")).longValue()).isZero();
        assertThat(emptyResp.getBody().get("dataset_error")).isEqualTo("catalog_empty");
        assertThat(emptyResp.getBody().get("auth")).isEqualTo("ready");

        jdbcClient.sql("""
                INSERT INTO products (id, name, category, source)
                VALUES ('whisky_ok', 'Macallan 12', '위스키', 'gold')
                """).update();

        ResponseEntity<Map> okResp = restTemplate.getForEntity("/health", Map.class);
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(okResp.getBody()).isNotNull();
        assertThat(okResp.getBody().get("status")).isEqualTo("ok");
        assertThat(((Number) okResp.getBody().get("dataset_size")).longValue()).isEqualTo(1L);
        assertThat(okResp.getBody().get("dataset_error")).isNull();
    }

    @Test
    void redisL2ConnectionActuatorAndBizRouterConfigAreReady() {
        redisTemplate.opsForValue().set("bottle:phase0:ping", "pong");
        assertThat(redisTemplate.opsForValue().get("bottle:phase0:ping")).isEqualTo("pong");

        ResponseEntity<String> actuatorHealth = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(actuatorHealth.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(actuatorHealth.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> prometheus = restTemplate.getForEntity("/actuator/prometheus", String.class);
        assertThat(prometheus.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prometheus.getBody()).contains("jvm_threads_");

        assertThat(aiProperties.gateway().provider()).isEqualTo("bizrouter");
        assertThat(aiProperties.gateway().baseUrl()).contains("bizrouter");
    }
}
