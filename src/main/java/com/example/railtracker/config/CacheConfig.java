package com.example.railtracker.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Configuration
@EnableCaching
public class CacheConfig implements CachingConfigurer {

    private static final Logger logger = LoggerFactory.getLogger(CacheConfig.class);

    @Bean
    public CacheManager cacheManager(
            RedisConnectionFactory connectionFactory,
            @Value("${app.cache.in-memory-fallback:true}") boolean inMemoryFallback) {
        // Setup Jackson Object Mapper for secure JSON typing with JSR310 Date Time support
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        // Restrict polymorphic deserialization strictly to application DTOs/entities and standard JDK value types
        BasicPolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("com.example.railtracker.dto.")
                .allowIfSubType("com.example.railtracker.entity.")
                .allowIfSubType("java.time.")
                .allowIfSubType("java.util.")
                .allowIfSubType("java.lang.")
                .allowIfSubType("java.math.")
                .build();
        mapper.activateDefaultTyping(
                ptv,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY
        );

        GenericJackson2JsonRedisSerializer jsonSerializer = new GenericJackson2JsonRedisSerializer(mapper);

        Duration defaultTtl = Duration.ofHours(1);
        RedisCacheConfiguration defaultCacheConfig = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(defaultTtl)
                .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer))
                .disableCachingNullValues();

        Map<String, Duration> ttlByCache = new HashMap<>();
        ttlByCache.put("train:live", Duration.ofMinutes(2));
        ttlByCache.put("station:live", Duration.ofMinutes(5));
        ttlByCache.put("live-station", Duration.ofMinutes(5));
        ttlByCache.put("station:trains", Duration.ofMinutes(30));
        ttlByCache.put("train:details", Duration.ofHours(12));
        ttlByCache.put("trains:search", Duration.ofMinutes(30));
        ttlByCache.put("trains:catalog", Duration.ofHours(6));
        ttlByCache.put("station:lookup", Duration.ofHours(12));
        ttlByCache.put("train:route", Duration.ofHours(1));
        ttlByCache.put("train:exceptions", Duration.ofMinutes(30));
        ttlByCache.put("train:exceptions:summary", Duration.ofMinutes(30));
        ttlByCache.put("train:delay", Duration.ofHours(6));
        ttlByCache.put("train:fare", Duration.ofHours(24));
        ttlByCache.put("trains:between", Duration.ofHours(1));
        ttlByCache.put("journey:overlay", Duration.ofMinutes(15));
        ttlByCache.put("train:coaches", Duration.ofHours(24));
        ttlByCache.put("train:coaches:station", Duration.ofHours(24));
        ttlByCache.put("corridor:delay", Duration.ofHours(6));
        ttlByCache.put("corridor:cleared", Duration.ofMinutes(30));

        Map<String, RedisCacheConfiguration> cacheConfigurations = new HashMap<>();
        ttlByCache.forEach((name, ttl) -> cacheConfigurations.put(name, defaultCacheConfig.entryTtl(ttl)));

        RedisCacheManager redisDelegate = RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(defaultCacheConfig)
                .withInitialCacheConfigurations(cacheConfigurations)
                .build();

        return new FallbackResilientCacheManager(redisDelegate, ttlByCache, defaultTtl, inMemoryFallback);
    }

    /**
     * Wraps RedisCacheManager with a local bounded in-memory TTL cache fallback so quota-saving caches
     * (2m /live, 12h /details, 1h /route, 6h /delay) remain effective even when Redis is unavailable.
     */
    static final class FallbackResilientCacheManager implements CacheManager {
        private final RedisCacheManager redisManager;
        private final Map<String, Duration> ttlByCache;
        private final Duration defaultTtl;
        private final boolean inMemoryFallback;
        private final ConcurrentHashMap<String, Cache> caches = new ConcurrentHashMap<>();
        private final AtomicLong redisRetryAfterMs = new AtomicLong(0L);

        FallbackResilientCacheManager(RedisCacheManager redisManager, Map<String, Duration> ttlByCache, Duration defaultTtl, boolean inMemoryFallback) {
            this.redisManager = redisManager;
            this.ttlByCache = ttlByCache;
            this.defaultTtl = defaultTtl;
            this.inMemoryFallback = inMemoryFallback;
        }

        @Override
        public Cache getCache(String name) {
            return caches.computeIfAbsent(name, n -> {
                Duration ttl = ttlByCache.getOrDefault(n, defaultTtl);
                return new ResilientTtlCache(n, redisManager, ttl.toMillis(), redisRetryAfterMs, inMemoryFallback);
            });
        }

        @Override
        public Collection<String> getCacheNames() {
            return ttlByCache.keySet();
        }
    }

    static final class ResilientTtlCache implements Cache {
        private static final int MAX_ENTRIES = 1000;
        private static final long REDIS_CIRCUIT_COOLDOWN_MS = 60_000L;

        private final String name;
        private final RedisCacheManager redisManager;
        private final long ttlMillis;
        private final AtomicLong redisRetryAfterMs;
        private final boolean inMemoryFallback;
        private final ConcurrentHashMap<Object, ExpiringValue> localStore = new ConcurrentHashMap<>();
        private final Object[] stripeLocks = new Object[64];

        private record ExpiringValue(Object value, long expiresAtMs) {}

        ResilientTtlCache(String name, RedisCacheManager redisManager, long ttlMillis, AtomicLong redisRetryAfterMs, boolean inMemoryFallback) {
            this.name = name;
            this.redisManager = redisManager;
            this.ttlMillis = ttlMillis;
            this.redisRetryAfterMs = redisRetryAfterMs;
            this.inMemoryFallback = inMemoryFallback;
            for (int i = 0; i < stripeLocks.length; i++) {
                stripeLocks[i] = new Object();
            }
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Object getNativeCache() {
            return localStore;
        }

        private Cache tryRedisCache() {
            if (System.currentTimeMillis() < redisRetryAfterMs.get()) {
                return null;
            }
            try {
                return redisManager.getCache(name);
            } catch (RuntimeException e) {
                markRedisDown(e);
                return null;
            }
        }

        private void markRedisDown(RuntimeException e) {
            long nextRetry = System.currentTimeMillis() + REDIS_CIRCUIT_COOLDOWN_MS;
            long prev = redisRetryAfterMs.getAndSet(nextRetry);
            if (prev == 0L || System.currentTimeMillis() >= prev) {
                logger.warn("Redis unavailable for cache '{}' ({}). Using in-memory TTL fallback ({}s).",
                        name, e.getMessage(), ttlMillis / 1000);
            }
        }

        private ValueWrapper getLocal(Object key) {
            if (!inMemoryFallback || key == null) return null;
            ExpiringValue entry = localStore.get(key);
            if (entry == null) return null;
            if (System.currentTimeMillis() > entry.expiresAtMs()) {
                localStore.remove(key, entry);
                return null;
            }
            return new SimpleValueWrapper(entry.value());
        }

        private void putLocal(Object key, Object value) {
            if (!inMemoryFallback || key == null || value == null) return;
            if (localStore.size() >= MAX_ENTRIES) {
                long now = System.currentTimeMillis();
                localStore.entrySet().removeIf(e -> now > e.getValue().expiresAtMs());
                if (localStore.size() >= MAX_ENTRIES) {
                    localStore.clear();
                }
            }
            localStore.put(key, new ExpiringValue(value, System.currentTimeMillis() + ttlMillis));
        }

        @Override
        public ValueWrapper get(Object key) {
            Cache redis = tryRedisCache();
            if (redis != null) {
                try {
                    ValueWrapper vw = redis.get(key);
                    if (vw != null) {
                        putLocal(key, vw.get());
                        return vw;
                    }
                } catch (RuntimeException e) {
                    markRedisDown(e);
                }
            }
            return getLocal(key);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T get(Object key, Class<T> type) {
            ValueWrapper vw = get(key);
            return vw != null ? (T) vw.get() : null;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T get(Object key, Callable<T> valueLoader) {
            ValueWrapper existing = get(key);
            if (existing != null) {
                return (T) existing.get();
            }
            Object lock = stripeLocks[key == null ? 0 : (key.hashCode() & 0x7fffffff) % stripeLocks.length];
            synchronized (lock) {
                ValueWrapper rechecked = get(key);
                if (rechecked != null) {
                    return (T) rechecked.get();
                }
                try {
                    T computed = valueLoader.call();
                    if (computed != null) {
                        put(key, computed);
                    }
                    return computed;
                } catch (Exception ex) {
                    throw new ValueRetrievalException(key, valueLoader, ex);
                }
            }
        }

        @Override
        public void put(Object key, Object value) {
            putLocal(key, value);
            Cache redis = tryRedisCache();
            if (redis != null) {
                try {
                    redis.put(key, value);
                } catch (RuntimeException e) {
                    markRedisDown(e);
                }
            }
        }

        @Override
        public void evict(Object key) {
            if (key != null) localStore.remove(key);
            Cache redis = tryRedisCache();
            if (redis != null) {
                try {
                    redis.evict(key);
                } catch (RuntimeException e) {
                    markRedisDown(e);
                }
            }
        }

        @Override
        public void clear() {
            localStore.clear();
            Cache redis = tryRedisCache();
            if (redis != null) {
                try {
                    redis.clear();
                } catch (RuntimeException e) {
                    markRedisDown(e);
                }
            }
        }
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new CacheErrorHandler() {
            @Override
            public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
                logger.warn("Cache GET error on '{}' (key: '{}'): {}", cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
                logger.warn("Cache PUT error on '{}' (key: '{}'): {}", cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
                logger.warn("Cache EVICT error on '{}' (key: '{}'): {}", cache.getName(), key, exception.getMessage());
            }

            @Override
            public void handleCacheClearError(RuntimeException exception, Cache cache) {
                logger.warn("Cache CLEAR error on '{}': {}", cache.getName(), exception.getMessage());
            }
        };
    }
}
