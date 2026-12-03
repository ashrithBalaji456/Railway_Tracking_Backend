package com.example.railtracker.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

@Configuration
@EnableCaching
public class CacheConfig implements CachingConfigurer {

    private static final Logger logger = LoggerFactory.getLogger(CacheConfig.class);

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {
        // Setup Jackson Object Mapper for secure JSON typing with JSR310 Date Time support
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.activateDefaultTyping(
                BasicPolymorphicTypeValidator.builder().allowIfBaseType(Object.class).build(),
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );

        GenericJackson2JsonRedisSerializer jsonSerializer = new GenericJackson2JsonRedisSerializer(mapper);

        // Default global cache configuration (1 hour TTL)
        RedisCacheConfiguration defaultCacheConfig = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofHours(1))
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer))
                .disableCachingNullValues();

        // Custom configurations per cache name
        Map<String, RedisCacheConfiguration> cacheConfigurations = new HashMap<>();
        
        // Live caches - 5 minutes TTL to safeguard Free-plan monthly quota while maintaining freshness
        cacheConfigurations.put("train:live", defaultCacheConfig.entryTtl(Duration.ofMinutes(2)));
        cacheConfigurations.put("station:live", defaultCacheConfig.entryTtl(Duration.ofMinutes(5)));
        cacheConfigurations.put("live-station", defaultCacheConfig.entryTtl(Duration.ofMinutes(5)));
        
        // Station timetable cache (30 minutes TTL)
        cacheConfigurations.put("station:trains", defaultCacheConfig.entryTtl(Duration.ofMinutes(30)));
        
        // Static & directory caches - long TTL
        cacheConfigurations.put("train:details", defaultCacheConfig.entryTtl(Duration.ofHours(12)));
        cacheConfigurations.put("trains:search", defaultCacheConfig.entryTtl(Duration.ofMinutes(30)));
        cacheConfigurations.put("trains:catalog", defaultCacheConfig.entryTtl(Duration.ofHours(6)));
        cacheConfigurations.put("station:lookup", defaultCacheConfig.entryTtl(Duration.ofHours(12)));
        
        // Route cache - medium TTL (1 hour)
        cacheConfigurations.put("train:route", defaultCacheConfig.entryTtl(Duration.ofHours(1)));

        // Disruption & Exception caches (30 minutes TTL to protect monthly quota)
        cacheConfigurations.put("train:exceptions", defaultCacheConfig.entryTtl(Duration.ofMinutes(30)));
        cacheConfigurations.put("train:exceptions:summary", defaultCacheConfig.entryTtl(Duration.ofMinutes(30)));

        // Performance & Pricing caches (6h - 24h TTL)
        cacheConfigurations.put("train:delay", defaultCacheConfig.entryTtl(Duration.ofHours(6)));
        cacheConfigurations.put("train:fare", defaultCacheConfig.entryTtl(Duration.ofHours(24)));
        cacheConfigurations.put("trains:between", defaultCacheConfig.entryTtl(Duration.ofHours(1)));
        cacheConfigurations.put("journey:overlay", defaultCacheConfig.entryTtl(Duration.ofMinutes(15)));

        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(defaultCacheConfig)
                .withInitialCacheConfigurations(cacheConfigurations)
                .build();
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                logger.warn("Redis GET error on cache: '{}' (key: '{}'). Falling back to database/API. Error message: {}",
                        cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
                logger.warn("Redis PUT error on cache: '{}' (key: '{}'). Error message: {}",
                        cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                logger.warn("Redis EVICT error on cache: '{}' (key: '{}'). Error message: {}",
                        cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCacheClearError(RuntimeException exception, Cache cache) {
                logger.warn("Redis CLEAR error on cache: '{}'. Error message: {}",
                        cache.getName(), exception.getMessage());
            }
        };
    }
}
