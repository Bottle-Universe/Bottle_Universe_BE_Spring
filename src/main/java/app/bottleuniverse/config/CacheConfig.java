package app.bottleuniverse.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;

/**
 * L1(Caffeine) + L2(Redis 7) 하이브리드 캐시 인프라 설정.
 * Phase 2(도감 통계) 및 Phase 3(TasteSpace 추천 프로필)에서 캐시 이름별로 선택 사용한다.
 */
@Configuration
@EnableCaching
public class CacheConfig {

    public static final String L1_CACHE_MANAGER = "caffeineCacheManager";
    public static final String L2_CACHE_MANAGER = "redisCacheManager";

    @Bean(name = L1_CACHE_MANAGER)
    @Primary
    CacheManager caffeineCacheManager() {
        CaffeineCacheManager manager = new CaffeineCacheManager("dogamSummary", "tasteSpace");
        manager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(1_000)
                .expireAfterWrite(Duration.ofMinutes(5))
                .recordStats());
        return manager;
    }

    @Bean(name = L2_CACHE_MANAGER)
    CacheManager redisCacheManager(RedisConnectionFactory connectionFactory) {
        RedisCacheConfiguration config = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(5))
                .disableCachingNullValues()
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(
                        new GenericJackson2JsonRedisSerializer()));
        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(config)
                .build();
    }
}
