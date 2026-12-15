package com.example.railtracker.service;

import com.example.railtracker.client.RailRadarClient;
import com.example.railtracker.client.RailRadarClient.RailRadarTrain;
import com.example.railtracker.client.impl.RailRadarDataProvider;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;

import java.lang.reflect.Constructor;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class QuotaCachingOptimizationTest {

    @Test
    void railRadarProviderDeduplicatesConsecutiveDetailsAndRouteCalls() {
        RailRadarClient client = mock(RailRadarClient.class);
        RailRadarClient.RailRadarStationInfo st1 = new RailRadarClient.RailRadarStationInfo("SC", "Secunderabad", 17.43, 78.50);
        RailRadarClient.RailRadarStationInfo st2 = new RailRadarClient.RailRadarStationInfo("MCI", "Mancherial", 18.86, 79.46);
        List<RailRadarClient.RailRadarTrainStation> stops = List.of(
                new RailRadarClient.RailRadarTrainStation(1, st1, true, null, "18:00", 0, 0, 0.0, 70.0),
                new RailRadarClient.RailRadarTrainStation(2, st2, true, "21:30", "21:32", 0, 0, 240.0, 0.0)
        );
        RailRadarTrain mockTrain = new RailRadarTrain(
                "04149", "Special Exp", "Express", "SPECIAL",
                "SC", "MCI", 240, 210, "Mon,Thu", true, "ENG-SL", stops
        );
        when(client.getTrainDetails("04149", "2026-12-03")).thenReturn(mockTrain);
        when(client.getTrainDetails("04149")).thenReturn(mockTrain);

        RailRadarDataProvider provider = new RailRadarDataProvider(client);

        assertNotNull(provider.getTrainDetails("04149", "2026-12-03"));
        assertEquals(2, provider.getTrainRoute("04149", "2026-12-03").stations().size());
        verify(client, times(1)).getTrainDetails("04149", "2026-12-03");

        assertNotNull(provider.getTrainDetails("04149"));
        assertEquals(2, provider.getTrainRoute("04149").stations().size());
        verify(client, times(1)).getTrainDetails("04149");
    }

    @Test
    void railRadarProviderCoalescesConcurrentDetailsAndRouteCalls() throws Exception {
        RailRadarClient client = mock(RailRadarClient.class);
        RailRadarClient.RailRadarStationInfo st1 = new RailRadarClient.RailRadarStationInfo("SC", "Secunderabad", 17.43, 78.50);
        RailRadarClient.RailRadarStationInfo st2 = new RailRadarClient.RailRadarStationInfo("MCI", "Mancherial", 18.86, 79.46);
        List<RailRadarClient.RailRadarTrainStation> stops = List.of(
                new RailRadarClient.RailRadarTrainStation(1, st1, true, null, "18:00", 0, 0, 0.0, 70.0),
                new RailRadarClient.RailRadarTrainStation(2, st2, true, "21:30", "21:32", 0, 0, 240.0, 0.0)
        );
        RailRadarTrain mockTrain = new RailRadarTrain(
                "12951", "Rajdhani", "Rajdhani", "RAJDHANI",
                "MMCT", "NDLS", 1386, 940, "Daily", true, "ENG-H1", stops
        );
        when(client.getTrainDetails("12951")).thenAnswer(inv -> {
            Thread.sleep(150);
            return mockTrain;
        });

        RailRadarDataProvider provider = new RailRadarDataProvider(client);
        var exec = java.util.concurrent.Executors.newFixedThreadPool(2);
        var f1 = exec.submit(() -> provider.getTrainDetails("12951"));
        var f2 = exec.submit(() -> provider.getTrainRoute("12951"));
        assertNotNull(f1.get());
        assertEquals(2, f2.get().stations().size());
        exec.shutdown();
        verify(client, times(1)).getTrainDetails("12951");
    }

    @Test
    void resilientTtlCacheStoresAndExpiresLocallyWhenRedisUnavailable() throws Exception {
        Class<?> cacheClass = Class.forName("com.example.railtracker.config.CacheConfig$ResilientTtlCache");
        Constructor<?> ctor = cacheClass.getDeclaredConstructor(
                String.class,
                org.springframework.data.redis.cache.RedisCacheManager.class,
                long.class,
                AtomicLong.class,
                boolean.class
        );
        ctor.setAccessible(true);

        org.springframework.data.redis.cache.RedisCacheManager brokenRedis = mock(org.springframework.data.redis.cache.RedisCacheManager.class);
        when(brokenRedis.getCache(anyString())).thenThrow(new RuntimeException("Redis offline"));

        Cache enabledCache = (Cache) ctor.newInstance("train:live", brokenRedis, 5000L, new AtomicLong(0L), true);
        enabledCache.put("04149_current", "cached-live");
        assertNotNull(enabledCache.get("04149_current"));
        assertEquals("cached-live", enabledCache.get("04149_current", String.class));

        Cache disabledCache = (Cache) ctor.newInstance("train:live", brokenRedis, 5000L, new AtomicLong(0L), false);
        disabledCache.put("04149_current", "should-not-store");
        assertNull(disabledCache.get("04149_current"));
    }

    @Test
    void resilientTtlCacheSingleFlightDeduplicatesConcurrentLoaders() throws Exception {
        Class<?> cacheClass = Class.forName("com.example.railtracker.config.CacheConfig$ResilientTtlCache");
        Constructor<?> ctor = cacheClass.getDeclaredConstructor(
                String.class,
                org.springframework.data.redis.cache.RedisCacheManager.class,
                long.class,
                AtomicLong.class,
                boolean.class
        );
        ctor.setAccessible(true);

        org.springframework.data.redis.cache.RedisCacheManager brokenRedis = mock(org.springframework.data.redis.cache.RedisCacheManager.class);
        when(brokenRedis.getCache(anyString())).thenThrow(new RuntimeException("Redis offline"));

        Cache cache = (Cache) ctor.newInstance("train:live", brokenRedis, 5000L, new AtomicLong(0L), true);
        java.util.concurrent.atomic.AtomicInteger loaderCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);

        java.util.concurrent.Callable<String> task = () -> {
            startGate.await();
            return cache.get("16094_current", () -> {
                loaderCalls.incrementAndGet();
                Thread.sleep(80);
                return "live-payload";
            });
        };

        java.util.concurrent.Future<String> f1 = pool.submit(task);
        java.util.concurrent.Future<String> f2 = pool.submit(task);
        startGate.countDown();

        assertEquals("live-payload", f1.get());
        assertEquals("live-payload", f2.get());
        assertEquals(1, loaderCalls.get(), "Concurrent misses for same key must invoke loader exactly once");
        pool.shutdownNow();
    }
}
