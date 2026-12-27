package com.example.railtracker.service;

import com.example.railtracker.dto.*;
import com.example.railtracker.dto.TrainCorridorDto.CorridorStationDto;
import com.example.railtracker.dto.TrainCorridorDto.CorridorTrainDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.util.StationPlatformCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Dual-Side + Live-Probed Corridor & Crossing Schematic Service.
 * Strategy:
 *   1. Reads corridor route stops & overlapping trains from PostgreSQL in ONE batch JOIN FETCH (0 API calls).
 *   2. Queries up to TWO cached 5-minute live station boards: one at/behind the train and one ahead (<= 2 calls/5m).
 *   3. Peeks warm 2-minute `train:live` cache entries across multi-day origin dates (0 API calls), then probes up to
 *      8 uncached active corridor trains in parallel (`train:live`, 2-min shared cache) for exact real locations.
 *   4. Drops unverified future `UPCOMING` station-board arrivals so far-away trains are never dumped on a junction hub.
 *   5. Maps intermediate non-stopping stations (e.g. `KMPT` between `KZJ` and `HSP`) cleanly onto the corridor segment.
 */
@Service
public class TrainCorridorService {

    private static final Logger logger = LoggerFactory.getLogger(TrainCorridorService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final long HUB_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final long ERROR_COOLDOWN_MS = 60 * 1000L;
    private static final int MAX_CORRIDOR_TRAINS = 24;
    private static final int MIN_BUCKET_TRAINS = 2; // Target >= 2 AHEAD, >= 2 BEHIND, >= 2 OPPOSITE (may be more, never less when available)
    private static final int MAX_EXPANSION_RADIUS = 25; // Hard safety cap per side (~250 km) during DB/cache expansion
    private static final int EXPANSION_STEP_STOPS = 4;
    private static final int MIN_CONFIGURABLE_PROBES = 8;
    private static final int MAX_LIVE_TRAIN_PROBES = 18; // Default/upper cap: <= 2 boards + <= 18 probes = <= 20 API calls cold (0 warm)
    private static final int LIVE_PROBE_THREADS = 12;

    @org.springframework.beans.factory.annotation.Value("${app.corridor.max-probes:18}")
    private int configuredMaxLiveProbes = MAX_LIVE_TRAIN_PROBES;

    void setMaxLiveTrainProbes(int value) {
        this.configuredMaxLiveProbes = value;
    }

    int resolveMaxLiveTrainProbes() {
        return Math.max(MIN_CONFIGURABLE_PROBES, Math.min(MAX_LIVE_TRAIN_PROBES, configuredMaxLiveProbes));
    }
    private static final long JUNCTION_TOPOLOGY_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_JUNCTION_TOPOLOGY_ENTRIES = 1000;

    private record CachedJunctionNeighbors(List<JunctionNeighbor> neighbors, long expiresAtMs) {}
    private record JunctionNeighbor(String code, String name, Double lat, Double lng, long trainCount) {}

    private final Map<String, CachedJunctionNeighbors> junctionTopologyCache = new ConcurrentHashMap<>();
    private static final long LIVE_PROBE_TIMEOUT_SECONDS = 8L;
    private static final int HUB_DEPARTED_MAX_MINS = 15;
    private static final int PROBE_LOOKBACK_MINS = 90;
    private static final int PROBE_LOOKAHEAD_MINS = 90;
    private static final int MAX_SPARE_DELAYED_PROBES = 6;
    private static final int MAX_DEDICATED_DELAYED_PROBES = 5; // Reserve up to 5 of 18 slots for >90m overdue stopping trains
    private static final int DELAYED_FALLBACK_MAX_MINS = 15 * 60;
    private static final String CORRIDOR_DELAY_CACHE = "corridor:delay";
    private static final String CORRIDOR_CLEARED_CACHE = "corridor:cleared";
    private static final long OBSERVED_DELAY_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final int MAX_OBSERVED_DELAY_ENTRIES = 4000;
    private static final long CLEARED_PROBE_TTL_MS = 30L * 60L * 1000L;
    private static final int MAX_CLEARED_PROBE_ENTRIES = 1000;
    private static final int JUNCTION_SNAP_DISTANCE = 3;

    private record ObservedDelay(int delayMinutes, long expiresAtMs) {}

    private final Map<String, ObservedDelay> observedDelayCache = new ConcurrentHashMap<>();

    private Cache getCorridorCache(String name) {
        if (cacheManager == null) return null;
        try {
            return cacheManager.getCache(name);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void putPersistentDelay(String key, int delayMinutes) {
        Cache cache = getCorridorCache(CORRIDOR_DELAY_CACHE);
        if (cache == null) return;
        try {
            cache.put(key, delayMinutes);
        } catch (Exception ignored) {}
    }

    private void evictPersistentDelay(String key) {
        Cache cache = getCorridorCache(CORRIDOR_DELAY_CACHE);
        if (cache == null) return;
        try {
            cache.evict(key);
        } catch (Exception ignored) {}
    }

    private Integer getPersistentDelay(String key) {
        Cache cache = getCorridorCache(CORRIDOR_DELAY_CACHE);
        if (cache == null) return null;
        try {
            return cache.get(key, Integer.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    void recordObservedDelay(String trainNum, String originDate, Integer delayMinutes) {
        if (trainNum == null || trainNum.isBlank() || delayMinutes == null) return;
        boolean hasExplicitDate = originDate != null && !originDate.isBlank();
        String datePart = hasExplicitDate ? originDate.trim().substring(0, Math.min(10, originDate.trim().length())) : "*";
        String key = norm(trainNum) + "@" + datePart;
        long now = System.currentTimeMillis();
        if (delayMinutes < 30) {
            if (hasExplicitDate) {
                // Store a 0 sentinel on this exact originDate (local + Redis) so lookups don't fall through to stale @*
                if (observedDelayCache.size() >= MAX_OBSERVED_DELAY_ENTRIES) {
                    observedDelayCache.entrySet().removeIf(e -> now > e.getValue().expiresAtMs());
                    if (observedDelayCache.size() >= MAX_OBSERVED_DELAY_ENTRIES) observedDelayCache.clear();
                }
                observedDelayCache.put(key, new ObservedDelay(0, now + OBSERVED_DELAY_TTL_MS));
                putPersistentDelay(key, 0);
            } else {
                observedDelayCache.remove(key);
                evictPersistentDelay(key);
            }
            return;
        }
        if (observedDelayCache.size() >= MAX_OBSERVED_DELAY_ENTRIES) {
            observedDelayCache.entrySet().removeIf(e -> now > e.getValue().expiresAtMs());
            if (observedDelayCache.size() >= MAX_OBSERVED_DELAY_ENTRIES) {
                observedDelayCache.clear();
            }
        }
        observedDelayCache.put(key, new ObservedDelay(delayMinutes, now + OBSERVED_DELAY_TTL_MS));
        putPersistentDelay(key, delayMinutes);
    }

    private Integer getObservedDelayMinutes(String trainNum, String originDate) {
        if (trainNum == null || trainNum.isBlank()) return null;
        long now = System.currentTimeMillis();
        String normT = norm(trainNum);
        if (originDate != null && !originDate.isBlank()) {
            String key = normT + "@" + originDate.trim().substring(0, Math.min(10, originDate.trim().length()));
            ObservedDelay od = observedDelayCache.get(key);
            if (od != null) {
                if (now <= od.expiresAtMs()) return od.delayMinutes() >= 30 ? od.delayMinutes() : null;
                observedDelayCache.remove(key, od);
            }
            Integer persisted = getPersistentDelay(key);
            if (persisted != null) {
                observedDelayCache.put(key, new ObservedDelay(persisted, now + OBSERVED_DELAY_TTL_MS));
                return persisted >= 30 ? persisted : null;
            }
        }
        String wildKey = normT + "@*";
        ObservedDelay wildcard = observedDelayCache.get(wildKey);
        if (wildcard != null) {
            if (now <= wildcard.expiresAtMs()) return wildcard.delayMinutes() >= 30 ? wildcard.delayMinutes() : null;
            observedDelayCache.remove(wildKey, wildcard);
        }
        Integer persistedWild = getPersistentDelay(wildKey);
        if (persistedWild != null) {
            observedDelayCache.put(wildKey, new ObservedDelay(persistedWild, now + OBSERVED_DELAY_TTL_MS));
            return persistedWild >= 30 ? persistedWild : null;
        }
        return null;
    }

    private void recordObservedDelayFromLive(String trainNum, TrainLiveStatusDto live) {
        if (live == null) return;
        String runU = live.runStatus() != null ? live.runStatus().trim().toUpperCase() : "";
        if (Boolean.TRUE.equals(live.isCancelled()) || runU.contains("CANCEL")
                || "COMPLETED".equals(runU) || "REACHED".equals(runU) || "TERMINATED".equals(runU)) {
            if (live.startDate() != null) {
                String exactKey = norm(trainNum) + "@" + live.startDate();
                observedDelayCache.remove(exactKey);
                evictPersistentDelay(exactKey);
            }
            String wildKey = norm(trainNum) + "@*";
            observedDelayCache.remove(wildKey);
            evictPersistentDelay(wildKey);
            return;
        }
        recordObservedDelay(trainNum, live.startDate(), live.delayMinutes());
    }

    private final Map<String, Long> clearedCorridorProbeCache = new ConcurrentHashMap<>();

    private boolean isProbeCleared(String trainNum, String centerCode) {
        String key = norm(trainNum) + "@" + norm(centerCode);
        Long exp = clearedCorridorProbeCache.get(key);
        if (exp != null) {
            if (System.currentTimeMillis() <= exp) return true;
            clearedCorridorProbeCache.remove(key, exp);
        }
        Cache cache = getCorridorCache(CORRIDOR_CLEARED_CACHE);
        if (cache != null) {
            try {
                if (Boolean.TRUE.equals(cache.get(key, Boolean.class))) {
                    clearedCorridorProbeCache.put(key, System.currentTimeMillis() + CLEARED_PROBE_TTL_MS);
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private void markProbeCleared(String trainNum, String centerCode) {
        String key = norm(trainNum) + "@" + norm(centerCode);
        if (clearedCorridorProbeCache.size() >= MAX_CLEARED_PROBE_ENTRIES) {
            long now = System.currentTimeMillis();
            clearedCorridorProbeCache.entrySet().removeIf(e -> now > e.getValue());
            if (clearedCorridorProbeCache.size() >= MAX_CLEARED_PROBE_ENTRIES) {
                clearedCorridorProbeCache.clear();
            }
        }
        clearedCorridorProbeCache.put(key, System.currentTimeMillis() + CLEARED_PROBE_TTL_MS);
        Cache cache = getCorridorCache(CORRIDOR_CLEARED_CACHE);
        if (cache != null) {
            try {
                cache.put(key, Boolean.TRUE);
            } catch (Exception ignored) {}
        }
    }
    private static final int SCHEDULE_LOOKBACK_MINS = 45;
    private static final int SCHEDULE_LOOKAHEAD_MINS = 90;

    private final ExecutorService corridorProbeExecutor = Executors.newFixedThreadPool(LIVE_PROBE_THREADS, r -> {
        Thread t = new Thread(r, "corridor-live-probe");
        t.setDaemon(true);
        return t;
    });

    @jakarta.annotation.PreDestroy
    public void shutdownExecutors() {
        corridorProbeExecutor.shutdownNow();
    }

    private final TrainService trainService;
    private final StationService stationService;
    private final TrainStationRepository trainStationRepository;
    private final CacheManager cacheManager;
    private final CorridorTrackService corridorTrackService;
    private final StationRepository stationRepository;

    @Autowired(required = false)
    private DisruptionLookupHelper disruptionLookupHelper;

    private record CachedHubBoard(List<StationBoardTrainDto> trains, long fetchedAtMs, boolean errorEntry) {
        boolean isExpired() {
            long ttl = errorEntry ? ERROR_COOLDOWN_MS : HUB_CACHE_TTL_MS;
            return System.currentTimeMillis() - fetchedAtMs > ttl;
        }
    }

    private static final int MAX_HUB_CACHE_ENTRIES = 120;
    private final Map<String, CachedHubBoard> hubCache = new ConcurrentHashMap<>();

    private void putBoundedHubCache(String code, CachedHubBoard board) {
        if (hubCache.size() >= MAX_HUB_CACHE_ENTRIES) {
            hubCache.entrySet().removeIf(e -> e.getValue().isExpired());
            if (hubCache.size() >= MAX_HUB_CACHE_ENTRIES) {
                hubCache.entrySet().stream()
                        .min(Comparator.comparingLong(e -> e.getValue().fetchedAtMs))
                        .map(Map.Entry::getKey)
                        .ifPresent(hubCache::remove);
            }
        }
        hubCache.put(code, board);
    }

    public TrainCorridorService(
            TrainService trainService,
            StationService stationService,
            TrainStationRepository trainStationRepository,
            CacheManager cacheManager) {
        this(trainService, stationService, trainStationRepository, cacheManager, null, null);
    }

    public TrainCorridorService(
            TrainService trainService,
            StationService stationService,
            TrainStationRepository trainStationRepository,
            CacheManager cacheManager,
            CorridorTrackService corridorTrackService) {
        this(trainService, stationService, trainStationRepository, cacheManager, corridorTrackService, null);
    }

    @Autowired
    public TrainCorridorService(
            TrainService trainService,
            StationService stationService,
            TrainStationRepository trainStationRepository,
            @Autowired(required = false) CacheManager cacheManager,
            @Autowired(required = false) CorridorTrackService corridorTrackService,
            @Autowired(required = false) StationRepository stationRepository) {
        this.trainService = trainService;
        this.stationService = stationService;
        this.trainStationRepository = trainStationRepository;
        this.cacheManager = cacheManager;
        this.corridorTrackService = corridorTrackService;
        this.stationRepository = stationRepository;
    }

    public TrainCorridorDto getTrainCorridor(
            String rawTrainNumber,
            String requestedCenterStation,
            int requestedRadius,
            String journeyDate
    ) {
        return getTrainCorridor(rawTrainNumber, requestedCenterStation, requestedRadius, journeyDate,
                LocalDate.now(IST), LocalTime.now(IST));
    }

    /**
     * Package-private deterministic overload for unit testing across fixed IST dates/times.
     */
    TrainCorridorDto getTrainCorridor(
            String rawTrainNumber,
            String requestedCenterStation,
            int requestedRadius,
            String journeyDate,
            LocalDate todayIst,
            LocalTime nowIst
    ) {
        return getTrainCorridorInternal(rawTrainNumber, requestedCenterStation, requestedRadius,
                journeyDate, todayIst, nowIst, true);
    }

    private TrainCorridorDto getTrainCorridorInternal(
            String rawTrainNumber,
            String requestedCenterStation,
            int requestedRadius,
            String journeyDate,
            LocalDate todayIst,
            LocalTime nowIst,
            boolean allowAutoExpand
    ) {
        String trainNumber = rawTrainNumber != null ? rawTrainNumber.trim().toUpperCase() : "";
        int radius = Math.max(2, Math.min(8, requestedRadius));
        int nowMin = nowIst.getHour() * 60 + nowIst.getMinute();

        // 1. Load our train's route (uses existing cache / DB) + peek warm live status without forcing extra API calls
        TrainRouteDto route = (journeyDate == null || journeyDate.isBlank())
                ? trainService.getTrainRoute(trainNumber)
                : trainService.getTrainRoute(trainNumber, journeyDate);
        if (route == null || route.stations() == null || route.stations().isEmpty()) {
            return new TrainCorridorDto(trainNumber, "Train " + trainNumber, null, null, null,
                    null, null, true, System.currentTimeMillis(), List.of(), List.of());
        }

        TrainLiveStatusDto ownLive = peekLiveCache(trainNumber, journeyDate, todayIst);
        if (ownLive == null) {
            try {
                ownLive = (journeyDate == null || journeyDate.isBlank())
                        ? trainService.getTrainLiveStatus(trainNumber)
                        : trainService.getTrainLiveStatus(trainNumber, journeyDate);
            } catch (Exception e) {
                logger.debug("Live status unavailable while building corridor for {}: {}", trainNumber, e.getMessage());
            }
        }

        if (ownLive != null) {
            recordObservedDelayFromLive(trainNumber, ownLive);
        }

        List<RouteStationDto> allStops = trimCancelledStops(route.stations(), ownLive);
        // Skip hub live-board calls (0 quota) for completed/short-terminated, cancelled, future,
        // not-started/rescheduled-waiting, or currently off-route diverted rakes.
        if (isOwnTrainCompletedOrCancelled(ownLive, allStops)
                || isOwnTrainNotStartedOrFuture(ownLive, allStops, journeyDate, todayIst, nowIst)
                || isOwnTrainCurrentlyDiverted(ownLive, allStops)) {
            RouteStationDto anchorStop = isOwnTrainCompletedOrCancelled(ownLive, allStops)
                    ? allStops.get(allStops.size() - 1)
                    : allStops.get(0);
            String anchorCode = norm(anchorStop.stationCode());
            String anchorName = anchorStop.stationName() != null ? anchorStop.stationName() : anchorCode;
            return new TrainCorridorDto(
                    trainNumber,
                    normalizeTrainName(route.trainName() != null ? route.trainName() : ("Train " + trainNumber)),
                    route.trainType(),
                    anchorCode,
                    anchorName,
                    null,
                    null,
                    true,
                    System.currentTimeMillis(),
                    List.of(),
                    List.of(),
                    List.of()
            );
        }
        Map<String, Integer> routeIdxByCode = new HashMap<>();
        for (int i = 0; i < allStops.size(); i++) {
            String code = norm(allStops.get(i).stationCode());
            if (!code.isEmpty()) routeIdxByCode.putIfAbsent(code, i);
        }

        // 2. Pick center station index around our train's current position (initial window ±radius)
        String centerCode = resolveCenterStationCode(requestedCenterStation, ownLive, allStops, routeIdxByCode);
        int centerIdx = routeIdxByCode.getOrDefault(centerCode, 0);
        int initStartIdx = Math.max(0, centerIdx - radius);
        int initEndIdx = Math.min(allStops.size() - 1, centerIdx + radius);
        int startIdx = initStartIdx;
        int endIdx = initEndIdx;

        List<RouteStationDto> initWindowStops = allStops.subList(initStartIdx, initEndIdx + 1);
        int initCurrentLocalIdx = centerIdx - initStartIdx;
        List<String> initWindowCodes = new ArrayList<>(initWindowStops.size());
        for (RouteStationDto s : initWindowStops) {
            initWindowCodes.add(norm(s.stationCode()));
        }

        Map<String, TrainLiveStatusDto.StationStatusDto> ownLiveByCode = new HashMap<>();
        if (ownLive != null && ownLive.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
                String c = norm(ls.stationCode());
                if (!c.isEmpty()) ownLiveByCode.putIfAbsent(c, ls);
            }
        }

        // 3. Batch-query ALL trains touching ANY station in our initial corridor window (single SQL JOIN FETCH, 0 N+1)
        Map<String, List<TrainStation>> rowsByTrain = new LinkedHashMap<>();
        Map<String, String> dbCategoryByCode = new HashMap<>();
        Set<String> queriedStationCodes = new HashSet<>();
        Set<String> seenTrainStationKeys = new HashSet<>();
        loadCorridorRowsForCodes(initWindowCodes, rowsByTrain, dbCategoryByCode, queriedStationCodes, seenTrainStationKeys);

        // 4. Distance-aware dual boards picked strictly from our IMMEDIATE ±5 neighborhood (never 200 km away!):
        //    immediate before/after stations on open lines; snap to a Junction / major hub only when <= 3 stops.
        List<String> selectedHubCodes = chooseDualHubs(initWindowStops, dbCategoryByCode, initCurrentLocalIdx);
        String focalHubCode = selectedHubCodes.get(0);
        Map<String, String> hubNameByCode = new HashMap<>();
        for (RouteStationDto s : allStops) {
            String c = norm(s.stationCode());
            if (!c.isEmpty() && s.stationName() != null) hubNameByCode.putIfAbsent(c, s.stationName());
        }
        String focalHubName = selectedHubCodes.stream()
                .map(c -> hubNameByCode.getOrDefault(c, c))
                .reduce((a, b) -> a + " + " + b)
                .orElse(focalHubCode);

        // 5. Reuse warm enhanced "live-station" cache if present (0 extra API calls, includes rescued missing/delayed trains);
        //    otherwise fetch cached 5-minute live station boards for each selected anchor (max 2 calls cold).
        //    Also opportunistically peek warm caches for ANY other major hub inside initWindowStops (0 extra calls — e.g. RU!).
        boolean hubCacheHit = true;
        long fetchedAt = 0L;
        Map<String, StationBoardTrainDto> hubRowByTrain = new HashMap<>();
        Map<String, String> hubCodeByTrain = new HashMap<>();
        Map<String, Integer> maxObservedPlatformByCode = new HashMap<>();
        Set<String> alreadyMergedHubs = new HashSet<>();

        for (String hubCode : selectedHubCodes) {
            alreadyMergedHubs.add(hubCode);
            List<StationBoardTrainDto> warmEnhanced = peekEnhancedLiveStationCache(hubCode);
            long thisFetchedAt = System.currentTimeMillis();
            List<StationBoardTrainDto> hubTrains;
            if (warmEnhanced != null) {
                hubTrains = warmEnhanced;
                logger.debug("[TrainCorridor] Reused warm live-station cache for {} ({} trains, 0 API calls)",
                        hubCode, hubTrains.size());
            } else {
                CachedHubBoard previousHub = hubCache.get(hubCode);
                boolean thisHit = previousHub != null && !previousHub.isExpired();
                if (thisHit) {
                    hubTrains = previousHub.trains;
                    thisFetchedAt = previousHub.fetchedAtMs;
                } else {
                    hubCacheHit = false;
                    try {
                        logger.info("[TrainCorridor] Fetching live board for anchor {} (corridor of {})", hubCode, trainNumber);
                        List<StationBoardTrainDto> liveList = stationService.getStationLiveBoard(hubCode, 4, "ALL");
                        hubTrains = liveList != null ? liveList : List.of();
                        putBoundedHubCache(hubCode, new CachedHubBoard(hubTrains, thisFetchedAt, false));
                    } catch (Exception e) {
                        logger.warn("[TrainCorridor] Live board failed for {}: {}", hubCode, e.getMessage());
                        hubTrains = previousHub != null ? previousHub.trains : List.of();
                        putBoundedHubCache(hubCode, new CachedHubBoard(hubTrains, thisFetchedAt, true));
                    }
                }
            }
            if (thisFetchedAt > fetchedAt) fetchedAt = thisFetchedAt;

            for (StationBoardTrainDto ht : hubTrains) {
                if (ht == null || ht.trainNumber() == null) continue;
                String tNum = norm(ht.trainNumber());
                if (ht.delayMinutes() != null && ht.delayMinutes() >= 30 && !"CANCELLED".equals(normalizeStatus(ht.currentStatus()))) {
                    recordObservedDelay(tNum, null, ht.delayMinutes());
                }
                recordObservedPlatform(maxObservedPlatformByCode, hubCode, ht.platform());
                StationBoardTrainDto prevRow = hubRowByTrain.get(tNum);
                if (prevRow == null || shouldReplaceHubRow(prevRow, ht, nowMin)) {
                    hubRowByTrain.put(tNum, ht);
                    hubCodeByTrain.put(tNum, hubCode);
                }
            }
        }
        // Opportunistic 0-call warm cache peek for any other station in the immediate ±5 window (e.g. user just viewed RU Live Board)
        for (String extraCode : initWindowCodes) {
            if (!alreadyMergedHubs.add(extraCode)) continue;
            List<StationBoardTrainDto> warmExtra = peekEnhancedLiveStationCache(extraCode);
            if (warmExtra == null || warmExtra.isEmpty()) continue;
            logger.debug("[TrainCorridor] Bonus warm live-station cache hit for {} ({} trains, 0 API calls)",
                    extraCode, warmExtra.size());
            for (StationBoardTrainDto ht : warmExtra) {
                if (ht == null || ht.trainNumber() == null) continue;
                String tNum = norm(ht.trainNumber());
                if (ht.delayMinutes() != null && ht.delayMinutes() >= 30 && !"CANCELLED".equals(normalizeStatus(ht.currentStatus()))) {
                    recordObservedDelay(tNum, null, ht.delayMinutes());
                }
                recordObservedPlatform(maxObservedPlatformByCode, extraCode, ht.platform());
                StationBoardTrainDto prevRow = hubRowByTrain.get(tNum);
                if (prevRow == null || shouldReplaceHubRow(prevRow, ht, nowMin)) {
                    hubRowByTrain.put(tNum, ht);
                    hubCodeByTrain.put(tNum, extraCode);
                }
            }
        }
        if (fetchedAt == 0L) fetchedAt = System.currentTimeMillis();

        // Also observe real assigned platforms from our own train's live status
        for (String sCode : initWindowCodes) {
            TrainLiveStatusDto.StationStatusDto ls = ownLiveByCode.get(sCode);
            if (ls != null) recordObservedPlatform(maxObservedPlatformByCode, sCode, ls.platform());
        }

        Map<String, List<TrainExceptionDTO>> activeDisIdx =
                disruptionLookupHelper != null ? disruptionLookupHelper.loadActiveIndex() : Map.of();
        String ownSourceCode = allStops.get(0).stationCode();
        String ownDestCode = allStops.get(allStops.size() - 1).stationCode();
        Map<String, TrainLiveStatusDto> warmLiveByTrain = new HashMap<>();
        Set<String> warmCheckedNums = new HashSet<>();

        // 5a. Independent asymmetric DB + warm-cache expansion (0 extra RailRadar API calls!):
        //     Keep expanding behind and/or ahead separately (up to MAX_EXPANSION_RADIUS stops per side)
        //     until ALL 3 buckets have >= 2 active candidates: AHEAD same-dir, BEHIND same-dir, and OPPOSITE.
        List<RouteStationDto> windowStops;
        int currentLocalIdx;
        List<String> windowCodes;
        Map<String, Integer> windowIdxByCode;
        Set<String> warmScanNums;
        Map<String, double[]> coordByCode;
        double[] winVec;
        int minAllowedStart = Math.max(0, centerIdx - MAX_EXPANSION_RADIUS);
        int maxAllowedEnd = Math.min(allStops.size() - 1, centerIdx + MAX_EXPANSION_RADIUS);

        while (true) {
            windowStops = allStops.subList(startIdx, endIdx + 1);
            currentLocalIdx = centerIdx - startIdx;
            windowCodes = new ArrayList<>(windowStops.size());
            windowIdxByCode = new LinkedHashMap<>();
            for (int i = 0; i < windowStops.size(); i++) {
                String c = norm(windowStops.get(i).stationCode());
                windowCodes.add(c);
                windowIdxByCode.putIfAbsent(c, i);
            }

            warmScanNums = new LinkedHashSet<>(rowsByTrain.keySet());
            warmScanNums.addAll(hubRowByTrain.keySet());
            warmScanNums.remove(trainNumber);
            for (String candNum : warmScanNums) {
                if (!warmCheckedNums.add(candNum)) continue;
                TrainLiveStatusDto warm = peekLiveCache(candNum, null, todayIst);
                if (warm == null) continue;
                warmLiveByTrain.put(candNum, warm);
                recordObservedDelayFromLive(candNum, warm);
                if (warm.stations() != null) {
                    for (TrainLiveStatusDto.StationStatusDto ls : warm.stations()) {
                        String c = norm(ls.stationCode());
                        if (windowIdxByCode.containsKey(c)) {
                            recordObservedPlatform(maxObservedPlatformByCode, c, ls.platform());
                        }
                    }
                }
            }

            coordByCode = loadCandidateEndpointCoords(hubRowByTrain.values(), windowStops);
            winVec = computeWindowDirectionVector(windowStops);

            if (!allowAutoExpand) break;

            int[] counts = countActiveBucketCandidates(
                    warmScanNums, rowsByTrain, hubRowByTrain, hubCodeByTrain, warmLiveByTrain,
                    windowStops, windowIdxByCode, currentLocalIdx, centerCode, todayIst, nowIst, nowMin,
                    ownSourceCode, ownDestCode, coordByCode, winVec, activeDisIdx
            );
            boolean needAhead = counts[0] < MIN_BUCKET_TRAINS;
            boolean needBehind = counts[1] < MIN_BUCKET_TRAINS;
            boolean needOpp = counts[2] < MIN_BUCKET_TRAINS;
            if (!needAhead && !needBehind && !needOpp) break;

            int nextStart = (needBehind || needOpp) ? Math.max(minAllowedStart, startIdx - EXPANSION_STEP_STOPS) : startIdx;
            int nextEnd = (needAhead || needOpp) ? Math.min(maxAllowedEnd, endIdx + EXPANSION_STEP_STOPS) : endIdx;
            if (nextStart == startIdx && nextEnd == endIdx) break;

            List<String> newCodes = new ArrayList<>();
            for (int i = nextStart; i < startIdx; i++) newCodes.add(norm(allStops.get(i).stationCode()));
            for (int i = endIdx + 1; i <= nextEnd; i++) newCodes.add(norm(allStops.get(i).stationCode()));
            startIdx = nextStart;
            endIdx = nextEnd;
            loadCorridorRowsForCodes(newCodes, rowsByTrain, dbCategoryByCode, queriedStationCodes, seenTrainStationKeys);
        }

        // Observe own live platforms for any newly expanded stops
        for (String sCode : windowCodes) {
            TrainLiveStatusDto.StationStatusDto ls = ownLiveByCode.get(sCode);
            if (ls != null) recordObservedPlatform(maxObservedPlatformByCode, sCode, ls.platform());
        }

        // 5b. Parallel live position probes for top up to 18 uncached active corridor trains (2-min shared cache;
        //     <= 2 boards + <= 18 probes = <= 20 API calls worst-case cold, 0 warm),
        //     reserving up to 2 AHEAD + 2 BEHIND + 2 OPPOSITE + up to 5 overdue >90m stopping trains first.
        List<ProbeTarget> probeTargets = selectProbeCandidates(
                warmScanNums, rowsByTrain, hubRowByTrain, hubCodeByTrain, warmLiveByTrain,
                windowIdxByCode, currentLocalIdx, centerCode, todayIst, nowIst, nowMin,
                ownSourceCode, ownDestCode, coordByCode, winVec, activeDisIdx
        );
        if (!probeTargets.isEmpty()) {
            logger.info("[TrainCorridor] Probing {} surrounding trains for exact live positions (corridor of {}): {}",
                    probeTargets.size(), trainNumber,
                    probeTargets.stream().map(ProbeTarget::label).toList());
            Map<String, TrainLiveStatusDto> probed = fetchLiveProbesParallel(probeTargets);
            for (Map.Entry<String, TrainLiveStatusDto> e : probed.entrySet()) {
                TrainLiveStatusDto pl = e.getValue();
                if (pl == null) continue;
                warmLiveByTrain.put(e.getKey(), pl);
                recordObservedDelayFromLive(e.getKey(), pl);
                if (isProbedTrainDoneOrOutside(pl, windowStops, windowIdxByCode, nowMin)) {
                    markProbeCleared(e.getKey(), centerCode);
                }
                if (pl.stations() != null) {
                    for (TrainLiveStatusDto.StationStatusDto ls : pl.stations()) {
                        String c = norm(ls.stationCode());
                        if (windowIdxByCode.containsKey(c)) {
                            recordObservedPlatform(maxObservedPlatformByCode, c, ls.platform());
                        }
                    }
                }
            }
        }

        Integer ownDelayRef = ownLive != null && ownLive.delayMinutes() != null
                ? ownLive.delayMinutes()
                : (ownLiveByCode.get(centerCode) != null ? ownLiveByCode.get(centerCode).delayMinutes() : 0);

        // 6. Build station metadata with verified + auto-expanding platform counts (zero guessing!)
        List<CorridorStationDto> corridorStations = new ArrayList<>(windowStops.size());
        Integer lastShownClockMin = null;
        for (int i = 0; i < windowStops.size(); i++) {
            RouteStationDto s = windowStops.get(i);
            String sCode = norm(s.stationCode());
            TrainLiveStatusDto.StationStatusDto ls = ownLiveByCode.get(sCode);
            Integer verifiedPf = StationPlatformCatalog.getVerifiedPlatformCount(sCode);
            int observedMax = maxObservedPlatformByCode.getOrDefault(sCode, 0);

            int platformCount;
            String platformSource;
            if (verifiedPf != null) {
                if (observedMax > verifiedPf) {
                    platformCount = observedMax;
                    platformSource = "EXPANDED";
                } else {
                    platformCount = verifiedPf;
                    platformSource = "VERIFIED";
                }
            } else if (observedMax > 2) {
                platformCount = observedMax;
                platformSource = "EXPANDED";
            } else {
                platformCount = 2; // Clean double-track default; expands automatically when PF > 2 is observed
                platformSource = "AUTO";
            }

            Integer currentPf = ls != null ? StationPlatformCatalog.parsePlatformNumber(ls.platform()) : null;
            String actualOrExpected = ls != null
                    ? firstNonBlank(ls.actualDeparture(), ls.actualArrival(), ls.expectedDeparture(), ls.expectedArrival())
                    : null;
            // Prevent ahead stations from looking backward in time when live omits intermediate non-stops
            // or when station dwell at the current stop pushed departure past the upstream prediction for the next stop.
            if (i >= currentLocalIdx) {
                Integer shownMin = parseClockMinutes(actualOrExpected);
                if (i == currentLocalIdx && shownMin != null) {
                    lastShownClockMin = shownMin;
                } else if (i > currentLocalIdx) {
                    if (actualOrExpected == null && ownDelayRef != null && ownDelayRef != 0) {
                        LocalTime schedRef = s.arrivalTime() != null ? s.arrivalTime() : s.departureTime();
                        if (schedRef != null) {
                            actualOrExpected = "Exp " + formatLocalTime(schedRef.plusMinutes(ownDelayRef));
                            shownMin = parseClockMinutes(actualOrExpected);
                        }
                    }
                    if (lastShownClockMin != null && shownMin != null) {
                        int delta = shownMin - lastShownClockMin;
                        if (delta < -720) delta += 1440;
                        if (delta > 720) delta -= 1440;
                        if (delta < 1) {
                            int clampedMin = (lastShownClockMin + 1) % 1440;
                            actualOrExpected = "Exp " + formatLocalTime(LocalTime.of(clampedMin / 60, clampedMin % 60));
                            lastShownClockMin = clampedMin;
                        } else {
                            lastShownClockMin = shownMin;
                        }
                    } else if (shownMin != null) {
                        lastShownClockMin = shownMin;
                    }
                }
            }

            corridorStations.add(new CorridorStationDto(
                    sCode,
                    s.stationName() != null ? s.stationName() : sCode,
                    dbCategoryByCode.get(sCode),
                    s.sequenceNumber() != null ? s.sequenceNumber() : (startIdx + i + 1),
                    s.distance() != null ? s.distance() : 0.0,
                    Boolean.TRUE.equals(s.isHalt()),
                    i == currentLocalIdx,
                    platformCount,
                    platformSource,
                    currentPf,
                    formatLocalTime(s.arrivalTime()),
                    formatLocalTime(s.departureTime()),
                    actualOrExpected
            ));
        }

        // 7. Build our own CURRENT train card + nearby ahead/behind/crossing train cards
        double ownPos = computeOwnCorridorPos(currentLocalIdx, ownLive, windowStops, nowMin);
        RouteStationDto currentStopDto = windowStops.get(currentLocalIdx);
        TrainLiveStatusDto.StationStatusDto currentLs = ownLiveByCode.get(centerCode);
        String ownLocLabel = buildOwnLocationLabel(currentLs, currentStopDto, windowStops, currentLocalIdx);
        String ownStatus = currentLs != null && currentLs.status() != null
                ? normalizeStatus(currentLs.status())
                : "RUNNING";
        Integer ownDelay = ownLive != null && ownLive.delayMinutes() != null
                ? ownLive.delayMinutes()
                : (currentLs != null ? currentLs.delayMinutes() : 0);

        List<CorridorTrainDto> resultTrains = new ArrayList<>();
        resultTrains.add(new CorridorTrainDto(
                trainNumber,
                normalizeTrainName(route.trainName() != null ? route.trainName() : ("Train " + trainNumber)),
                route.trainType(),
                toCategoryBadge(route.trainType(), route.trainName()),
                "CURRENT",
                +1,
                ownPos,
                centerCode,
                currentLocalIdx + 1 < windowStops.size() ? norm(windowStops.get(currentLocalIdx + 1).stationCode()) : null,
                ownLocLabel,
                ownStatus,
                ownDelay,
                currentLs != null ? cleanPlatform(currentLs.platform()) : null,
                currentLs != null ? firstNonBlank(currentLs.actualDeparture(), currentLs.actualArrival(),
                        currentLs.expectedDeparture(), currentLs.expectedArrival()) : formatLocalTime(currentStopDto.arrivalTime()),
                ownLive != null ? "CURRENT_LIVE" : "SCHEDULE_EST"
        ));

        // Merge candidate train numbers from DB corridor + focal hub live board
        Set<String> candidateTrainNumbers = new LinkedHashSet<>(rowsByTrain.keySet());
        candidateTrainNumbers.addAll(hubRowByTrain.keySet());
        candidateTrainNumbers.remove(trainNumber);

        List<CorridorTrainDto> liveCacheOnCorridor = new ArrayList<>();
        List<CorridorTrainDto> hubLiveOnCorridor = new ArrayList<>();
        List<CorridorTrainDto> liveCacheHubOnly = new ArrayList<>();
        List<CorridorTrainDto> schedOnCorridor = new ArrayList<>();
        List<CorridorTrainDto> hubLiveHubOnly = new ArrayList<>();

        for (String candNum : candidateTrainNumbers) {
            List<TrainStation> sharedStops = rowsByTrain.getOrDefault(candNum, List.of());
            StationBoardTrainDto hubRow = hubRowByTrain.get(candNum);
            TrainLiveStatusDto cachedLive = warmLiveByTrain.get(candNum);

            // Determine direction (+1 same, -1 opposite) using shared stop sequence, cached live, or endpoint geo vector
            int dirSign = inferDirectionSign(sharedStops, windowIdxByCode, cachedLive, hubRow,
                    ownSourceCode, ownDestCode, coordByCode, winVec);

            // Must have either warm live cache, focal hub live row, or >=2 shared corridor stops running now
            if (cachedLive == null && hubRow == null && sharedStops.size() < 2) continue;

            boolean isOnCorridor = isTrainOnCorridor(sharedStops, cachedLive, windowIdxByCode);
            String rowHubCode = hubCodeByTrain.getOrDefault(candNum, focalHubCode);
            Integer rowHubIdx = windowIdxByCode.get(rowHubCode);
            boolean hubIsJunction = rowHubIdx != null
                    && isJunctionOrMajorHub(windowStops.get(rowHubIdx), dbCategoryByCode.get(rowHubCode));
            CorridorTrainDto built = buildNearbyTrainDto(
                    candNum, sharedStops, hubRow, cachedLive, dirSign, ownPos,
                    windowStops, windowIdxByCode, rowHubCode, isOnCorridor, hubIsJunction, todayIst, nowMin
            );
            if (built == null) continue;
            if ("LIVE_CACHE".equals(built.dataSource())) {
                if (isOnCorridor) liveCacheOnCorridor.add(built);
                else liveCacheHubOnly.add(built);
            } else if ("HUB_LIVE".equals(built.dataSource())) {
                if (isOnCorridor) hubLiveOnCorridor.add(built);
                else hubLiveHubOnly.add(built);
            } else if (isOnCorridor) {
                schedOnCorridor.add(built);
            }
        }

        Comparator<CorridorTrainDto> byDist = Comparator.comparingDouble(t -> Math.abs(t.corridorPos() - ownPos));
        liveCacheOnCorridor.sort(byDist);
        hubLiveOnCorridor.sort(byDist);
        liveCacheHubOnly.sort(byDist);
        hubLiveHubOnly.sort(byDist);

        // Interleave ahead and behind scheduled corridor trains so both directions show cleanly
        List<CorridorTrainDto> schedBalanced = balanceAheadAndBehind(schedOnCorridor, ownPos);

        // Reserve at least 2 AHEAD same-dir + 2 BEHIND same-dir + 2 OPPOSITE (CROSSING/CROSSED)
        // in strict source priority order (LIVE_CACHE > HUB_LIVE > SCHEDULE_EST), then fill up to MAX_CORRIDOR_TRAINS.
        List<CorridorTrainDto> orderedAll = new ArrayList<>();
        appendUpTo(orderedAll, liveCacheOnCorridor, Integer.MAX_VALUE);
        appendUpTo(orderedAll, liveCacheHubOnly, Integer.MAX_VALUE);
        appendUpTo(orderedAll, hubLiveOnCorridor, Integer.MAX_VALUE);
        appendUpTo(orderedAll, hubLiveHubOnly, Integer.MAX_VALUE);
        appendUpTo(orderedAll, schedBalanced, Integer.MAX_VALUE);

        List<CorridorTrainDto> chosen = new ArrayList<>(MAX_CORRIDOR_TRAINS);
        Set<String> chosenNums = new HashSet<>();
        int aheadCount = 0, behindCount = 0, oppCount = 0;
        for (CorridorTrainDto t : orderedAll) {
            if ("AHEAD".equals(t.relation()) && aheadCount < MIN_BUCKET_TRAINS) {
                if (chosenNums.add(t.trainNumber())) { chosen.add(t); aheadCount++; }
            } else if ("BEHIND".equals(t.relation()) && behindCount < MIN_BUCKET_TRAINS) {
                if (chosenNums.add(t.trainNumber())) { chosen.add(t); behindCount++; }
            } else if (("CROSSING".equals(t.relation()) || "CROSSED".equals(t.relation())) && oppCount < MIN_BUCKET_TRAINS) {
                if (chosenNums.add(t.trainNumber())) { chosen.add(t); oppCount++; }
            }
            if (aheadCount >= MIN_BUCKET_TRAINS && behindCount >= MIN_BUCKET_TRAINS && oppCount >= MIN_BUCKET_TRAINS) break;
        }
        appendUpTo(chosen, orderedAll, MAX_CORRIDOR_TRAINS);

        resultTrains.addAll(chosen);

        // 8. Resolve India-wide real block-section track counts (OSM permanently cached in DB) + live-evidence floor
        List<TrainCorridorDto.CorridorSegmentDto> segments = resolveCorridorSegments(windowStops, resultTrains);

        // 9. Build real junction branch tracks (structural DB spurs for major junctions like RU/KZJ/SC +
        //    strictly off-route live branch trains already in warm cache/probes — 0 extra RailRadar calls!)
        Set<String> mainTrainNums = new HashSet<>();
        for (CorridorTrainDto t : resultTrains) mainTrainNums.add(norm(t.trainNumber()));
        List<TrainCorridorDto.CorridorBranchDto> branches = buildJunctionBranches(
                candidateTrainNumbers, mainTrainNums, warmLiveByTrain, hubRowByTrain, rowsByTrain,
                windowStops, windowIdxByCode, currentLocalIdx, routeIdxByCode.keySet(), initWindowCodes,
                dbCategoryByCode, maxObservedPlatformByCode, coordByCode, winVec, ownLiveByCode
        );

        return new TrainCorridorDto(
                trainNumber,
                route.trainName() != null ? route.trainName() : ("Train " + trainNumber),
                route.trainType(),
                centerCode,
                currentStopDto.stationName() != null ? currentStopDto.stationName() : centerCode,
                focalHubCode,
                focalHubName,
                hubCacheHit,
                fetchedAt,
                corridorStations,
                resultTrains,
                segments,
                branches
        );
    }

    /**
     * Collects real off-route branch tracks & trains at junctions inside the corridor window
     * using ONLY already-fetched live telemetry + 24h-cached DB adjacency (0 extra RailRadar calls).
     * Strictly guarantees NO main-line train beyond the window edge is ever drawn as a fake branch!
     */
    private List<TrainCorridorDto.CorridorBranchDto> buildJunctionBranches(
            Set<String> candidateTrainNumbers,
            Set<String> mainTrainNums,
            Map<String, TrainLiveStatusDto> warmLiveByTrain,
            Map<String, StationBoardTrainDto> hubRowByTrain,
            Map<String, List<TrainStation>> rowsByTrain,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            int currentLocalIdx,
            Set<String> allRouteCodes,
            List<String> initWindowCodes,
            Map<String, String> dbCategoryByCode,
            Map<String, Integer> maxObservedPlatformByCode,
            Map<String, double[]> existingCoords,
            double[] winVec,
            Map<String, TrainLiveStatusDto.StationStatusDto> ownLiveByCode
    ) {
        record PendingBranchTrain(
                String junctionCode,
                String junctionName,
                String neighborCode,
                String neighborName,
                String displayName,
                String fallbackBearingCode,
                TrainCorridorDto.CorridorBranchTrainDto dto
        ) {}

        List<PendingBranchTrain> pending = new ArrayList<>();
        Set<String> coordCodesNeeded = new HashSet<>();

        if (warmLiveByTrain != null && !warmLiveByTrain.isEmpty()) {
            for (String candNum : candidateTrainNumbers) {
                if (mainTrainNums.contains(candNum)) continue;
                TrainLiveStatusDto live = warmLiveByTrain.get(candNum);
                if (live == null || live.stations() == null || live.stations().isEmpty()) continue;
                if (Boolean.TRUE.equals(live.isCancelled()) || "CANCELLED".equals(normalizeStatus(live.runStatus()))) continue;
                String runU = live.runStatus() != null ? live.runStatus().trim().toUpperCase().replace('-', '_').replace(' ', '_') : "";
                if (runU.equals("COMPLETED") || runU.equals("REACHED") || runU.equals("REACHED_DESTINATION")
                        || runU.equals("TERMINATED") || runU.equals("FINISHED")) continue;

                List<TrainLiveStatusDto.StationStatusDto> stops = live.stations();
                int latestIdx = -1;
                for (int i = 0; i < stops.size(); i++) {
                    TrainLiveStatusDto.StationStatusDto ls = stops.get(i);
                    String st = normalizeStatus(ls.status());
                    boolean active = "AT_STATION".equals(st) || "ARRIVED".equals(st) || "DEPARTED".equals(st)
                            || (!"UPCOMING".equals(st) && !"SCHEDULED".equals(st) && !Boolean.TRUE.equals(ls.isPredicted())
                                && ((ls.actualArrival() != null && !ls.actualArrival().isBlank())
                                    || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank())));
                    if (active) latestIdx = i;
                }
                if (latestIdx < 0) continue;

                TrainLiveStatusDto.StationStatusDto cur = stops.get(latestIdx);
                // Skip finished terminating trains
                if (stops.size() >= 2 && latestIdx == stops.size() - 1
                        && (cur.scheduledDeparture() == null || cur.scheduledDeparture().isBlank())) {
                    continue;
                }
                String curCode = norm(cur.stationCode());
                if (curCode.isEmpty() || windowIdxByCode.containsKey(curCode)) continue; // Only off-route branch positions

                // Find the nearest merge/split station in windowStops within <= 3 stops along this train's live route.
                // Interior stations (0 < wIdx < last) qualify for bypass cabins (e.g. KZJT); window edges require NSG1-4 hub.
                // CRITICAL invariant: reject if ANY closer stop between latestIdx and bestJLiveIdx is on windowStops,
                // OR if neighborLiveIdx (the stop joining bestJLiveIdx) is ALREADY inside windowStops!
                // That permanently prevents main-line trains past the edge (e.g. 12656 at MJRI -> BUX -> TAE) from
                // turning into fake "Bhandak side" branches at TAE!
                int bestDist = 4;
                int bestJLiveIdx = -1;
                int bestJWinIdx = -1;
                for (int i = 0; i < stops.size(); i++) {
                    int dist = Math.abs(i - latestIdx);
                    if (dist == 0 || dist > 3 || dist >= bestDist) continue;
                    String c = norm(stops.get(i).stationCode());
                    Integer wIdx = windowIdxByCode.get(c);
                    if (wIdx == null) continue;
                    int step = i > latestIdx ? 1 : -1;
                    boolean crossesWindowStop = false;
                    for (int k = latestIdx + step; k != i; k += step) {
                        if (windowIdxByCode.containsKey(norm(stops.get(k).stationCode()))) {
                            crossesWindowStop = true;
                            break;
                        }
                    }
                    if (crossesWindowStop) continue;
                    int nbIdx = latestIdx < i ? i - 1 : i + 1;
                    String nbCandidate = norm(stops.get(nbIdx).stationCode());
                    if (nbCandidate.isEmpty() || windowIdxByCode.containsKey(nbCandidate)
                            || (allRouteCodes != null && allRouteCodes.contains(nbCandidate))) continue;

                    boolean isWindowEdge = (wIdx == 0 || wIdx == windowStops.size() - 1);
                    if (isWindowEdge && !isJunctionOrMajorHubWithMeta(windowStops.get(wIdx), dbCategoryByCode.get(c), maxObservedPlatformByCode)) continue;
                    bestDist = dist;
                    bestJLiveIdx = i;
                    bestJWinIdx = wIdx;
                }
                if (bestJLiveIdx < 0) continue;

                RouteStationDto jStop = windowStops.get(bestJWinIdx);
                String jCode = norm(jStop.stationCode());
                String jName = stationLabel(jStop);
                // Immediate off-route neighbor touching the junction defines the branch line label & bearing
                int neighborLiveIdx = latestIdx < bestJLiveIdx ? bestJLiveIdx - 1 : bestJLiveIdx + 1;
                TrainLiveStatusDto.StationStatusDto nbStop = stops.get(neighborLiveIdx);
                String nbCode = norm(nbStop.stationCode());
                if (nbCode.isEmpty() || windowIdxByCode.containsKey(nbCode)
                        || (allRouteCodes != null && allRouteCodes.contains(nbCode))) continue;
                String nbName = firstNonBlank(nbStop.stationName(), nbCode);
                int stepOut = latestIdx < bestJLiveIdx ? -1 : 1;
                String displayName = resolveReadableBranchName(
                        stops, neighborLiveIdx, stepOut, nbName, windowIdxByCode, allRouteCodes
                );

                String curName = firstNonBlank(cur.stationName(), curCode);
                String st = normalizeStatus(cur.status());
                boolean inbound = latestIdx < bestJLiveIdx;
                String locLabel;
                if ("DEPARTED".equals(st)) {
                    int nextLiveIdx = Math.min(stops.size() - 1, latestIdx + 1);
                    String nextName = firstNonBlank(stops.get(nextLiveIdx).stationName(), stops.get(nextLiveIdx).stationCode());
                    locLabel = (curName + " – " + nextName).toUpperCase(Locale.ROOT);
                } else {
                    locLabel = "At " + curName.toUpperCase(Locale.ROOT);
                }

                List<TrainStation> shared = rowsByTrain.getOrDefault(candNum, List.of());
                StationBoardTrainDto hubRow = hubRowByTrain.get(candNum);
                Train trainEnt = !shared.isEmpty() ? shared.get(0).getTrain() : null;
                String tName = normalizeTrainName(firstNonBlank(
                        live.trainName(),
                        hubRow != null ? hubRow.trainName() : null,
                        trainEnt != null ? trainEnt.getTrainName() : null,
                        "Train " + candNum
                ));
                String tType = firstNonBlank(
                        hubRow != null ? hubRow.trainType() : null,
                        trainEnt != null ? trainEnt.getTrainType() : null,
                        null
                );
                Integer effDelay = cur.delayMinutes() != null ? cur.delayMinutes() : live.delayMinutes();
                String tLabel = firstNonBlank(cur.actualDeparture(), cur.actualArrival(), cur.expectedDeparture(), cur.expectedArrival());

                // Text-only ETA comparison at merge junction (never moves any train arrow!)
                String mergeEtaNote = null;
                if (inbound) {
                    TrainLiveStatusDto.StationStatusDto brAtJ = stops.get(bestJLiveIdx);
                    TrainLiveStatusDto.StationStatusDto ownAtJ = ownLiveByCode != null ? ownLiveByCode.get(jCode) : null;
                    Integer brArrMin = parseClockMinutes(firstNonBlank(brAtJ.actualArrival(), brAtJ.expectedArrival(), brAtJ.scheduledArrival()));
                    Integer ownArrMin = ownAtJ != null
                            ? parseClockMinutes(firstNonBlank(ownAtJ.actualArrival(), ownAtJ.expectedArrival(), ownAtJ.scheduledArrival()))
                            : parseClockMinutes(formatLocalTime(jStop.arrivalTime()));
                    if (brArrMin != null && ownArrMin != null) {
                        int diff = brArrMin - ownArrMin;
                        if (diff < -720) diff += 1440;
                        if (diff > 720) diff -= 1440;
                        int abs = Math.abs(diff);
                        if (abs <= 2) {
                            mergeEtaNote = "Arr " + jCode + " ~same time";
                        } else {
                            String dur = abs >= 60 ? ((abs / 60) + "h " + (abs % 60) + "m") : (abs + "m");
                            mergeEtaNote = "Arr " + jCode + " " + dur + (diff < 0 ? " before you" : " after you");
                        }
                    }
                }

                coordCodesNeeded.add(jCode);
                coordCodesNeeded.add(nbCode);
                String fallbackBearingCode = (!curCode.isEmpty() && !curCode.equals(nbCode)) ? curCode : null;
                if (fallbackBearingCode != null) coordCodesNeeded.add(fallbackBearingCode);
                pending.add(new PendingBranchTrain(
                        jCode, jName, nbCode, nbName, displayName, fallbackBearingCode,
                        new TrainCorridorDto.CorridorBranchTrainDto(
                                candNum, tName, toCategoryBadge(tType, tName),
                                inbound ? "INBOUND" : "OUTBOUND",
                                curCode, curName, locLabel, st, effDelay,
                                cleanPlatform(cur.platform()), tLabel, "LIVE_CACHE", mergeEtaNote
                        )
                ));
            }
        }

        // Also discover real structural branch lines at major junctions (e.g. RU, KZJ, SC, BPQ)
        // via 24h-cached DB adjacency (0 RailRadar API calls!) so real converging tracks show even with 0 branch trains!
        // Prioritize junctions in initWindowStops first, then expanded window major hubs ranked by NSG tier then distance (cap 5).
        Set<String> initSet = initWindowCodes != null ? new HashSet<>(initWindowCodes) : Set.of();
        List<int[]> initHubs = new ArrayList<>();
        List<int[]> expandedHubs = new ArrayList<>();
        for (int i = 0; i < windowStops.size(); i++) {
            RouteStationDto s = windowStops.get(i);
            String code = norm(s.stationCode());
            if (!isJunctionOrMajorHubWithMeta(s, dbCategoryByCode.get(code), maxObservedPlatformByCode)) continue;
            int tier = effectiveHubTierRank(code, dbCategoryByCode.get(code), maxObservedPlatformByCode);
            if (initSet.contains(code)) initHubs.add(new int[]{i, Math.abs(i - currentLocalIdx), tier});
            else expandedHubs.add(new int[]{i, Math.abs(i - currentLocalIdx), tier});
        }
        initHubs.sort(Comparator.comparingInt(a -> a[1]));
        expandedHubs.sort(Comparator.comparingInt((int[] a) -> a[2]).thenComparingInt(a -> a[1]));
        List<String> structuralJunctions = new ArrayList<>(5);
        for (int[] pair : initHubs) {
            if (structuralJunctions.size() >= 5) break;
            structuralJunctions.add(norm(windowStops.get(pair[0]).stationCode()));
        }
        for (int[] pair : expandedHubs) {
            if (structuralJunctions.size() >= 5) break;
            structuralJunctions.add(norm(windowStops.get(pair[0]).stationCode()));
        }
        Map<String, List<JunctionNeighbor>> topoByHub = loadJunctionTopology(structuralJunctions);

        Map<String, double[]> coords = new HashMap<>();
        if (existingCoords != null) {
            for (Map.Entry<String, double[]> ce : existingCoords.entrySet()) {
                double[] v = ce.getValue();
                if (v != null && v.length >= 2 && hasValidCoord(v[0], v[1])) {
                    coords.put(ce.getKey(), v);
                }
            }
        }
        for (RouteStationDto s : windowStops) {
            if (hasValidCoord(s.latitude(), s.longitude())) {
                coords.putIfAbsent(norm(s.stationCode()), new double[]{s.latitude(), s.longitude()});
            }
        }
        for (List<JunctionNeighbor> nbs : topoByHub.values()) {
            for (JunctionNeighbor nb : nbs) {
                if (hasValidCoord(nb.lat(), nb.lng())) {
                    coords.putIfAbsent(nb.code(), new double[]{nb.lat(), nb.lng()});
                }
            }
        }

        // Single batch lookup for any live branch neighbor coordinates not yet loaded (0 N+1)
        if (stationRepository != null && !coordCodesNeeded.isEmpty()) {
            List<String> missing = new ArrayList<>();
            for (String c : coordCodesNeeded) {
                if (!coords.containsKey(c)) missing.add(c);
            }
            if (!missing.isEmpty()) {
                try {
                    List<Station> found = stationRepository.findByStationCodeIn(missing);
                    if (found != null) {
                        for (Station s : found) {
                            if (s != null && s.getStationCode() != null && hasValidCoord(s.getLatitude(), s.getLongitude())) {
                                coords.put(norm(s.getStationCode()), new double[]{s.getLatitude(), s.getLongitude()});
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.debug("Skipped branch coordinate lookup: {}", e.getMessage());
                }
            }
        }

        Map<String, List<TrainCorridorDto.CorridorBranchTrainDto>> grouped = new LinkedHashMap<>();
        Map<String, String[]> metaByKey = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> displayNameVotesByKey = new HashMap<>();
        Map<String, Integer> sideCountsByJunction = new HashMap<>();

        // 1. Place live branch trains first (highest priority)
        for (PendingBranchTrain pb : pending) {
            String side = resolveBranchSide(pb.junctionCode(), pb.neighborCode(), pb.fallbackBearingCode(),
                    coords, winVec, sideCountsByJunction);
            String key = pb.junctionCode() + "::" + pb.neighborCode();
            if (!grouped.containsKey(key)) {
                String sideKey = pb.junctionCode() + "::" + side;
                int existingOnSide = sideCountsByJunction.getOrDefault(sideKey, 0);
                if (existingOnSide >= 3) continue; // Cap at 3 fanned spurs per side per junction for readability
                sideCountsByJunction.put(sideKey, existingOnSide + 1);
                grouped.put(key, new ArrayList<>());
                String shortLabel = formatReadableBranchLabel(pb.displayName());
                metaByKey.put(key, new String[]{pb.junctionCode(), shortLabel + " side", side, pb.neighborCode()});
            }
            if (pb.displayName() != null && !pb.displayName().isBlank()) {
                displayNameVotesByKey.computeIfAbsent(key, k -> new LinkedHashMap<>())
                        .merge(formatReadableBranchLabel(pb.displayName()), 1, Integer::sum);
            }
            List<TrainCorridorDto.CorridorBranchTrainDto> list = grouped.get(key);
            if (list.size() < 4) list.add(pb.dto());
        }
        // Pick the most frequent passenger-facing branch name when multiple trains share a technical cabin spur
        for (Map.Entry<String, Map<String, Integer>> ve : displayNameVotesByKey.entrySet()) {
            String bestName = null;
            int bestVotes = -1;
            for (Map.Entry<String, Integer> ce : ve.getValue().entrySet()) {
                if (ce.getValue() > bestVotes) {
                    bestVotes = ce.getValue();
                    bestName = ce.getKey();
                }
            }
            if (bestName != null && !bestName.isBlank()) {
                String[] m = metaByKey.get(ve.getKey());
                if (m != null) m[1] = bestName + " side";
            }
        }

        // 2. Add quiet structural junction lines (max 2 per side total) so junctions like RU/KZJ/SC always show real tracks!
        // Skip empty technical operating points (e.g. "Vijayawada Bulb", "Howrah Cabin") with 0 live trains to avoid confusion.
        for (String jCode : structuralJunctions) {
            List<JunctionNeighbor> nbs = topoByHub.getOrDefault(jCode, List.of());
            for (JunctionNeighbor nb : nbs) {
                if (windowIdxByCode.containsKey(nb.code())
                        || (allRouteCodes != null && allRouteCodes.contains(nb.code()))) continue; // Already on our train's route!
                if (isTechnicalJunctionPoint(nb.name())) continue;
                String key = jCode + "::" + nb.code();
                if (grouped.containsKey(key)) continue;
                String side = resolveBranchSide(jCode, nb.code(), null, coords, winVec, sideCountsByJunction);
                String sideKey = jCode + "::" + side;
                int existingOnSide = sideCountsByJunction.getOrDefault(sideKey, 0);
                if (existingOnSide >= 2) continue;
                sideCountsByJunction.put(sideKey, existingOnSide + 1);
                grouped.put(key, new ArrayList<>());
                String shortLabel = formatReadableBranchLabel(nb.name());
                metaByKey.put(key, new String[]{jCode, shortLabel + " side", side, nb.code()});
            }
        }

        if (grouped.isEmpty()) return List.of();
        List<TrainCorridorDto.CorridorBranchDto> out = new ArrayList<>(Math.min(12, grouped.size()));
        for (Map.Entry<String, List<TrainCorridorDto.CorridorBranchTrainDto>> e : grouped.entrySet()) {
            if (out.size() >= 12) break;
            String[] m = metaByKey.get(e.getKey());
            out.add(new TrainCorridorDto.CorridorBranchDto(m[0], m[1], m[2], m[3], e.getValue()));
        }
        return out;
    }

    private Map<String, List<JunctionNeighbor>> loadJunctionTopology(List<String> hubCodes) {
        if (hubCodes == null || hubCodes.isEmpty() || trainStationRepository == null) return Map.of();
        Map<String, List<JunctionNeighbor>> result = new HashMap<>();
        List<String> toFetch = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String code : hubCodes) {
            CachedJunctionNeighbors cached = junctionTopologyCache.get(code);
            if (cached != null && now < cached.expiresAtMs()) {
                result.put(code, cached.neighbors());
            } else {
                toFetch.add(code);
            }
        }
        if (!toFetch.isEmpty()) {
            Map<String, List<JunctionNeighbor>> fetched = new HashMap<>();
            for (String code : toFetch) fetched.put(code, new ArrayList<>());
            try {
                List<Object[]> rows = trainStationRepository.findJunctionAdjacentStations(toFetch);
                if (rows != null) {
                    for (Object[] r : rows) {
                        if (r == null || r.length < 6 || r[0] == null || r[1] == null) continue;
                        String hCode = norm(String.valueOf(r[0]));
                        String nCode = norm(String.valueOf(r[1]));
                        if (hCode.isEmpty() || nCode.isEmpty()) continue;
                        String nName = r[2] != null ? String.valueOf(r[2]) : nCode;
                        Double lat = r[3] instanceof Number num ? num.doubleValue() : null;
                        Double lng = r[4] instanceof Number num ? num.doubleValue() : null;
                        long cnt = r[5] instanceof Number num ? num.longValue() : 0L;
                        fetched.computeIfAbsent(hCode, k -> new ArrayList<>())
                                .add(new JunctionNeighbor(nCode, nName, lat, lng, cnt));
                    }
                }
            } catch (Exception e) {
                logger.debug("Skipped junction adjacency lookup for {}: {}", toFetch, e.getMessage());
            }
            if (junctionTopologyCache.size() >= MAX_JUNCTION_TOPOLOGY_ENTRIES) {
                junctionTopologyCache.entrySet().removeIf(en -> now >= en.getValue().expiresAtMs());
                if (junctionTopologyCache.size() >= MAX_JUNCTION_TOPOLOGY_ENTRIES) {
                    junctionTopologyCache.clear();
                }
            }
            for (Map.Entry<String, List<JunctionNeighbor>> en : fetched.entrySet()) {
                List<JunctionNeighbor> list = en.getValue();
                list.sort(Comparator.comparingLong(JunctionNeighbor::trainCount).reversed());
                List<JunctionNeighbor> trimmed = list.size() > 8 ? list.subList(0, 8) : list;
                junctionTopologyCache.put(en.getKey(), new CachedJunctionNeighbors(trimmed, now + JUNCTION_TOPOLOGY_TTL_MS));
                result.put(en.getKey(), trimmed);
            }
        }
        return result;
    }

    private static boolean isTechnicalJunctionPoint(String name) {
        if (name == null || name.isBlank()) return true;
        return name.matches("(?i).*\\b(CABIN|BULB|BYPASS|BY\\s*PASS|YARD|OUTER|SIDING|GOODS|PANEL|BLOCK\\s*HUT|CHORD|DEPOT|WORKSHOP|LOCO|SHED|CAR\\s*SHED|TRIANGLE|REVERSAL)\\b.*")
                || name.matches("(?i).*[\\s\\-][A-Z]\\s+CABIN$");
    }

    private static String resolveReadableBranchName(
            List<TrainLiveStatusDto.StationStatusDto> stops,
            int neighborLiveIdx,
            int stepOut,
            String nbName,
            Map<String, Integer> windowIdxByCode,
            Set<String> allRouteCodes
    ) {
        if (!isTechnicalJunctionPoint(nbName)) return nbName;
        if (stops != null) {
            int maxScan = 8;
            for (int hop = 1; hop <= maxScan; hop++) {
                int idx = neighborLiveIdx + hop * stepOut;
                if (idx < 0 || idx >= stops.size()) break;
                TrainLiveStatusDto.StationStatusDto st = stops.get(idx);
                String code = norm(st.stationCode());
                if (code.isEmpty() || windowIdxByCode.containsKey(code)
                        || (allRouteCodes != null && allRouteCodes.contains(code))) continue;
                String candidate = firstNonBlank(st.stationName(), null);
                if (candidate != null && !isTechnicalJunctionPoint(candidate)) {
                    return candidate;
                }
            }
            // Fallback to the branch's outer endpoint if every nearby point is a cabin/yard
            for (int idx = stepOut < 0 ? 0 : stops.size() - 1;
                 stepOut < 0 ? idx < neighborLiveIdx : idx > neighborLiveIdx;
                 idx += stepOut < 0 ? 1 : -1) {
                TrainLiveStatusDto.StationStatusDto st = stops.get(idx);
                String code = norm(st.stationCode());
                if (code.isEmpty() || windowIdxByCode.containsKey(code)
                        || (allRouteCodes != null && allRouteCodes.contains(code))) continue;
                String candidate = firstNonBlank(st.stationName(), null);
                if (candidate != null && !isTechnicalJunctionPoint(candidate)) {
                    return candidate;
                }
            }
        }
        return nbName;
    }

    private static String formatReadableBranchLabel(String rawName) {
        if (rawName == null || rawName.isBlank()) return "Branch";
        String cleaned = rawName.replaceAll("(?i)\\s+(JN|JUNCTION)\\.?$", "").trim();
        if (cleaned.isEmpty()) return "Branch";
        if (cleaned.equals(cleaned.toUpperCase(Locale.ROOT))) {
            String[] words = cleaned.split("\\s+");
            StringBuilder sb = new StringBuilder();
            for (String w : words) {
                if (w.isEmpty()) continue;
                if (sb.length() > 0) sb.append(' ');
                sb.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) sb.append(w.substring(1).toLowerCase(Locale.ROOT));
            }
            return sb.toString();
        }
        return cleaned;
    }

    /** Real geographic side (LEFT vs RIGHT) using 2D cross product of corridor forward vector vs branch bearing. */
    private static String resolveBranchSide(
            String junctionCode,
            String neighborCode,
            String fallbackBearingCode,
            Map<String, double[]> coords,
            double[] winVec,
            Map<String, Integer> sideCountsByJunction
    ) {
        double[] jc = coords.get(junctionCode);
        double[] nc = coords.get(neighborCode);
        if (nc == null && fallbackBearingCode != null) {
            nc = coords.get(fallbackBearingCode);
        }
        if (jc != null && nc != null && winVec != null && (winVec[0] != 0.0 || winVec[1] != 0.0)) {
            // winVec is already [dx=dLng, dy=dLat]; branch = (dLng, dLat)
            double bx = nc[1] - jc[1];
            double by = nc[0] - jc[0];
            double fx = winVec[0];
            double fy = winVec[1];
            double cross = fx * by - fy * bx;
            if (Math.abs(cross) > 1e-6) {
                return cross > 0 ? "LEFT" : "RIGHT";
            }
        }
        if (sideCountsByJunction != null) {
            int leftCount = sideCountsByJunction.getOrDefault(junctionCode + "::LEFT", 0);
            int rightCount = sideCountsByJunction.getOrDefault(junctionCode + "::RIGHT", 0);
            return leftCount <= rightCount ? "LEFT" : "RIGHT";
        }
        return "RIGHT";
    }

    private List<TrainCorridorDto.CorridorSegmentDto> resolveCorridorSegments(
            List<RouteStationDto> windowStops,
            List<CorridorTrainDto> trains
    ) {
        if (windowStops.size() < 2) return List.of();
        List<TrainCorridorDto.CorridorSegmentDto> base;
        if (corridorTrackService != null) {
            base = corridorTrackService.resolveSegmentsNonBlocking(windowStops);
        } else {
            base = new ArrayList<>(windowStops.size() - 1);
            for (int i = 0; i < windowStops.size() - 1; i++) {
                base.add(new TrainCorridorDto.CorridorSegmentDto(
                        norm(windowStops.get(i).stationCode()),
                        norm(windowStops.get(i + 1).stationCode()),
                        2,
                        "AUTO"));
            }
        }
        // Live-evidence floor: never draw fewer tracks than live trains actively occupying the open section simultaneously
        List<TrainCorridorDto.CorridorSegmentDto> out = new ArrayList<>(base.size());
        for (int i = 0; i < base.size(); i++) {
            TrainCorridorDto.CorridorSegmentDto seg = base.get(i);
            int liveInside = 0;
            boolean hasUp = false, hasDown = false;
            for (CorridorTrainDto t : trains) {
                if ("SCHEDULE_EST".equals(t.dataSource())) continue;
                if (t.corridorPos() > i + 0.08 && t.corridorPos() < i + 0.92) {
                    liveInside++;
                    if (t.directionSign() < 0) hasDown = true;
                    else hasUp = true;
                }
            }
            int minByEvidence = 1;
            if (hasUp && hasDown) minByEvidence = 2;
            if (liveInside >= 3) minByEvidence = Math.max(minByEvidence, 3);
            if (liveInside >= 4) minByEvidence = Math.max(minByEvidence, 4);

            if (minByEvidence > seg.trackCount()) {
                out.add(new TrainCorridorDto.CorridorSegmentDto(seg.fromCode(), seg.toCode(), Math.min(4, minByEvidence), "LIVE_EXPANDED"));
            } else {
                out.add(seg);
            }
        }
        return out;
    }

    private CorridorTrainDto buildNearbyTrainDto(
            String candNum,
            List<TrainStation> sharedStops,
            StationBoardTrainDto hubRow,
            TrainLiveStatusDto cachedLive,
            int dirSign,
            double ownPos,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            String focalHubCode,
            boolean isOnCorridor,
            boolean hubIsJunction,
            LocalDate todayIst,
            int nowMin
    ) {
        Train trainEntity = !sharedStops.isEmpty() ? sharedStops.get(0).getTrain() : null;
        String trainName = normalizeTrainName(firstNonBlank(
                cachedLive != null ? cachedLive.trainName() : null,
                hubRow != null ? hubRow.trainName() : null,
                trainEntity != null ? trainEntity.getTrainName() : null,
                "Train " + candNum
        ));
        String trainType = firstNonBlank(
                hubRow != null ? hubRow.trainType() : null,
                trainEntity != null ? trainEntity.getTrainType() : null,
                null
        );

        // Priority 1: warm 2-min train:live cache (exact live station + delay)
        if (cachedLive != null && cachedLive.stations() != null && !cachedLive.stations().isEmpty()) {
            if (Boolean.TRUE.equals(cachedLive.isCancelled())
                    || "CANCELLED".equals(normalizeStatus(cachedLive.runStatus()))) {
                return null;
            }
            LivePlacement place = locateLiveTrainInWindow(cachedLive, windowStops, windowIdxByCode, dirSign, nowMin);
            if (place != null) {
                String relation = resolveRelation(dirSign, place.pos, ownPos);
                Integer effectiveDelay = place.delayMinutes != null ? place.delayMinutes : cachedLive.delayMinutes();
                return new CorridorTrainDto(
                        candNum, trainName, trainType, toCategoryBadge(trainType, trainName),
                        relation, dirSign, place.pos, place.stationCode, place.nextStationCode,
                        place.locationLabel, place.status, effectiveDelay,
                        cleanPlatform(place.platform), place.timeLabel, "LIVE_CACHE"
                );
            }
            // If cached live proves the train is active elsewhere (already exited or not yet entered), don't fake a HUB_LIVE/EST pin
            if (hasAnyConfirmedStopOutsideWindow(cachedLive, windowIdxByCode)) {
                return null;
            }
        }

        // Priority 2: station board row — ONLY when confirmed AT_STATION / ARRIVED right now,
        // or DEPARTED within the last 15 minutes (NEVER dump far-away UPCOMING arrivals onto a junction hub!).
        if (hubRow != null) {
            Integer hubLocalIdx = windowIdxByCode.get(focalHubCode);
            if (hubLocalIdx == null) return null;
            String normStatus = normalizeStatus(hubRow.currentStatus());
            if ("CANCELLED".equals(normStatus)) return null;

            String candSrc = norm(hubRow.sourceStation());
            String candDst = norm(hubRow.destinationStation());
            boolean startsAtHub = !candSrc.isEmpty() && candSrc.equals(focalHubCode);
            boolean endsAtHub = !candDst.isEmpty() && candDst.equals(focalHubCode);

            Set<String> confirmedStops = new HashSet<>();
            for (TrainStation ts : sharedStops) {
                if (ts.getStation() != null) confirmedStops.add(norm(ts.getStation().getStationCode()));
            }
            if (cachedLive != null && cachedLive.stations() != null) {
                for (TrainLiveStatusDto.StationStatusDto ls : cachedLive.stations()) {
                    confirmedStops.add(norm(ls.stationCode()));
                }
            }

            LocalTime tActual = firstNonNull(hubRow.actualDeparture(), hubRow.actualArrival());
            LocalTime tSched = firstNonNull(hubRow.scheduledDeparture(), hubRow.scheduledArrival());
            int hubDelayMin = hubRow.delayMinutes() != null ? hubRow.delayMinutes() : 0;
            LocalTime tRef = tActual != null
                    ? tActual
                    : (tSched != null && hubDelayMin != 0 ? tSched.plusMinutes(hubDelayMin) : tSched);
            String tLabel = formatLocalTime(tRef);
            int refMin = tRef != null ? (tRef.getHour() * 60 + tRef.getMinute()) : nowMin;
            int signedDiffMin = refMin - nowMin;
            if (signedDiffMin < -720) signedDiffMin += 1440;
            if (signedDiffMin > 720) signedDiffMin -= 1440;

            boolean currentlyAtHub = "AT_STATION".equals(normStatus) || "ARRIVED".equals(normStatus);
            boolean recentlyDepartedHub = "DEPARTED".equals(normStatus)
                    && signedDiffMin >= -HUB_DEPARTED_MAX_MINS
                    && signedDiffMin <= 2;

            // Finished terminating train that already departed its final stop must never be drawn past its terminus
            if (endsAtHub && (recentlyDepartedHub || "DEPARTED".equals(normStatus))) {
                return null;
            }

            // Drop all unverified future UPCOMING arrivals (never fake "Exp 3:06 AM • KAZIPET JN" pins);
            // only fall through to honest timetable EST if the train shares >=2 corridor stops, isn't terminating,
            // and is within ±45m delay (including unprobed DEPARTED > 15m rows so they don't vanish).
            boolean canFallThroughToEst = !recentlyDepartedHub
                    && !endsAtHub
                    && isOnCorridor
                    && Math.abs(hubDelayMin) <= 45;
            if (!currentlyAtHub && !recentlyDepartedHub) {
                if (canFallThroughToEst) {
                    // Fall through to Priority 3 (SCHEDULE_EST) below
                } else {
                    return null;
                }
            } else {

            double offset = 0.0;
            String nextCode = null;
            String locLabel;
            String hubName = stationLabel(windowStops.get(hubLocalIdx));
            if (endsAtHub && (currentlyAtHub || recentlyDepartedHub)) {
                offset = 0.0;
                locLabel = "Terminating at " + hubName;
            } else if (recentlyDepartedHub) {
                int minsAgo = Math.max(2, -signedDiffMin);
                double spread = Math.min(0.45, Math.max(0.14, minsAgo / 35.0));
                int nextIdx = hubLocalIdx + dirSign;
                boolean touchesNext = nextIdx >= 0 && nextIdx < windowStops.size()
                        && confirmedStops.contains(norm(windowStops.get(nextIdx).stationCode()));
                if (touchesNext) {
                    offset = dirSign * spread;
                    nextCode = norm(windowStops.get(nextIdx).stationCode());
                    locLabel = hubName + " – " + stationLabel(windowStops.get(nextIdx));
                } else {
                    offset = dirSign * Math.min(0.32, spread);
                    locLabel = "Departed " + hubName;
                }
            } else {
                offset = 0.0;
                locLabel = startsAtHub ? ("Starting at " + hubName) : ("At " + hubName);
            }
            if (!isOnCorridor && hubIsJunction) {
                locLabel = locLabel + " • branch";
            }

            double clampedPos = Math.max(0.0, Math.min(windowStops.size() - 1.0, hubLocalIdx + offset));
            String relation = resolveRelation(dirSign, clampedPos, ownPos);

            return new CorridorTrainDto(
                    candNum, trainName, trainType, toCategoryBadge(trainType, trainName),
                    relation, dirSign, clampedPos, focalHubCode, nextCode,
                    locLabel, normStatus, hubRow.delayMinutes(),
                    cleanPlatform(hubRow.platform()), tLabel, "HUB_LIVE"
            );
            }
        }

        // Priority 3: PostgreSQL scheduled timetable estimate (only if running today & within [-45m .. +90m])
        if (trainEntity == null || sharedStops.isEmpty()) return null;
        int estShiftMins = (hubRow != null && hubRow.delayMinutes() != null && Math.abs(hubRow.delayMinutes()) <= 45)
                ? hubRow.delayMinutes()
                : 0;
        Integer departedHubIdx = (hubRow != null && "DEPARTED".equals(normalizeStatus(hubRow.currentStatus())))
                ? windowIdxByCode.get(focalHubCode)
                : null;
        java.time.LocalDateTime nowDtEst = todayIst.atTime(nowMin / 60, nowMin % 60);
        LocalDate[] estDates = new LocalDate[]{todayIst.minusDays(1), todayIst, todayIst.plusDays(1)};
        TrainStation bestStop = null;
        int bestAbsDiff = Integer.MAX_VALUE;
        int bestSignedDiff = 0;
        LocalTime bestEffRef = null;
        for (TrainStation ts : sharedStops) {
            if (ts.getStation() == null) continue;
            Integer wIdx = windowIdxByCode.get(norm(ts.getStation().getStationCode()));
            if (wIdx == null) continue;
            if (departedHubIdx != null && ((dirSign > 0 && wIdx < departedHubIdx) || (dirSign < 0 && wIdx > departedHubIdx))) {
                continue;
            }
            LocalTime schedRef = ts.getArrivalTime() != null ? ts.getArrivalTime() : ts.getDepartureTime();
            if (schedRef == null) continue;
            int dayOffset = ts.getArrivalDay() != null && ts.getArrivalDay() > 0 ? ts.getArrivalDay() : 1;
            for (LocalDate candDate : estDates) {
                // Check runningDays against unshifted scheduled boarding date so 23:40 + 30m -> 00:10 checks SAT, not SUN!
                if (!runsForBoardingDate(trainEntity.getRunningDays(), candDate, dayOffset)) continue;
                java.time.LocalDateTime effDt = candDate.atTime(schedRef).plusMinutes(estShiftMins);
                long diffLong = java.time.Duration.between(nowDtEst, effDt).toMinutes();
                if (diffLong >= -SCHEDULE_LOOKBACK_MINS && diffLong <= SCHEDULE_LOOKAHEAD_MINS) {
                    int diff = (int) diffLong;
                    int abs = Math.abs(diff);
                    if (abs < bestAbsDiff) {
                        bestAbsDiff = abs;
                        bestSignedDiff = diff;
                        bestStop = ts;
                        bestEffRef = effDt.toLocalTime();
                    }
                }
            }
        }
        if (bestStop == null) return null;

        String sCode = norm(bestStop.getStation().getStationCode());
        Integer localIdx = windowIdxByCode.get(sCode);
        if (localIdx == null) return null;
        String sName = stationLabel(windowStops.get(localIdx));
        double estOffset = bestSignedDiff < -5 ? (dirSign * 0.25) : (bestSignedDiff > 10 ? (-dirSign * 0.25) : 0.0);
        double clampedPos = Math.max(0.0, Math.min(windowStops.size() - 1.0, localIdx + estOffset));
        String status = bestSignedDiff < -5 ? "DEPARTED" : (Math.abs(bestSignedDiff) <= 5 ? "AT_STATION" : "UPCOMING");
        LocalTime ref = bestEffRef != null ? bestEffRef : (bestStop.getArrivalTime() != null ? bestStop.getArrivalTime() : bestStop.getDepartureTime());

        return new CorridorTrainDto(
                candNum, trainName, trainType, toCategoryBadge(trainType, trainName),
                resolveRelation(dirSign, clampedPos, ownPos),
                dirSign, clampedPos, sCode, null,
                "Est. near " + sName, status, null,
                null, formatLocalTime(ref), "SCHEDULE_EST"
        );
    }

    private record LivePlacement(double pos, String stationCode, String nextStationCode, String locationLabel,
                                 String status, Integer delayMinutes, String platform, String timeLabel) {}

    private LivePlacement locateLiveTrainInWindow(
            TrainLiveStatusDto live,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            int dirSign,
            int nowMin
    ) {
        int latestConfirmedGlobalIdx = -1;
        int latestConfirmedWindowIdx = -1;
        int latestWindowGlobalIdx = -1;
        TrainLiveStatusDto.StationStatusDto latestLs = null;
        List<TrainLiveStatusDto.StationStatusDto> liveStops = live.stations();
        for (int i = 0; i < liveStops.size(); i++) {
            TrainLiveStatusDto.StationStatusDto ls = liveStops.get(i);
            String st = normalizeStatus(ls.status());
            boolean active = "AT_STATION".equals(st) || "ARRIVED".equals(st) || "DEPARTED".equals(st)
                    || (!"UPCOMING".equals(st) && !"SCHEDULED".equals(st) && !Boolean.TRUE.equals(ls.isPredicted())
                        && ((ls.actualArrival() != null && !ls.actualArrival().isBlank())
                            || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank())));
            if (!active) continue;
            latestConfirmedGlobalIdx = i;
            String code = norm(ls.stationCode());
            Integer wIdx = windowIdxByCode.get(code);
            if (wIdx != null) {
                latestConfirmedWindowIdx = wIdx;
                latestWindowGlobalIdx = i;
                latestLs = ls;
            }
        }
        // Train already moved past our corridor window OR already reached its final destination stop
        // (scheduledDeparture blank at final live stop) — never pin a finished terminating train (e.g. 22151 at KZJ) past its terminus!
        if (latestConfirmedWindowIdx < 0 || latestLs == null) {
            return null;
        }
        boolean isRealFinalStop = liveStops.size() >= 2
                && latestConfirmedGlobalIdx == liveStops.size() - 1
                && (latestLs.scheduledDeparture() == null || latestLs.scheduledDeparture().isBlank());
        if (isRealFinalStop) {
            return null;
        }
        // Check whether the latest confirmed stop outside the window is genuinely PAST our corridor exit
        // OR simply an intermediate non-stopping station skipped by our train's route (e.g. KMPT between KZJ and HSP on 22075!).
        String intermediateName = null;
        if (latestConfirmedGlobalIdx > latestWindowGlobalIdx) {
            boolean hasUpcomingWindowStopAhead = false;
            int nextExpectedWindowIdx = latestConfirmedWindowIdx + dirSign;
            for (int i = latestConfirmedGlobalIdx + 1; i < liveStops.size(); i++) {
                String c = norm(liveStops.get(i).stationCode());
                Integer w = windowIdxByCode.get(c);
                if (w != null && ((dirSign > 0 && w > latestConfirmedWindowIdx) || (dirSign < 0 && w < latestConfirmedWindowIdx))) {
                    hasUpcomingWindowStopAhead = true;
                    nextExpectedWindowIdx = w;
                    break;
                }
            }
            if (!hasUpcomingWindowStopAhead) {
                return null; // Confirmed past our corridor window exit
            }
            TrainLiveStatusDto.StationStatusDto curOut = liveStops.get(latestConfirmedGlobalIdx);
            intermediateName = firstNonBlank(curOut.stationName(), live.currentStationName(), curOut.stationCode());
            String sCode = norm(latestLs.stationCode());
            String sName = stationLabel(windowStops.get(latestConfirmedWindowIdx));
            String nextName = stationLabel(windowStops.get(nextExpectedWindowIdx));
            double pos = (latestConfirmedWindowIdx + nextExpectedWindowIdx) / 2.0;
            String label = intermediateName != null
                    ? (intermediateName.toUpperCase(Locale.ROOT) + " (" + sName + " – " + nextName + ")")
                    : (sName + " – " + nextName);
            String tLabel = firstNonBlank(curOut.actualDeparture(), curOut.actualArrival(),
                    curOut.expectedDeparture(), curOut.expectedArrival());
            String stOut = normalizeStatus(curOut.status());
            Integer effDelay = curOut.delayMinutes() != null ? curOut.delayMinutes() : latestLs.delayMinutes();
            return new LivePlacement(pos, sCode, norm(windowStops.get(nextExpectedWindowIdx).stationCode()),
                    label, stOut, effDelay, curOut.platform() != null ? curOut.platform() : latestLs.platform(), tLabel);
        }

        String st = normalizeStatus(latestLs.status());
        String sCode = norm(latestLs.stationCode());
        String sName = stationLabel(windowStops.get(latestConfirmedWindowIdx));
        double pos = latestConfirmedWindowIdx;
        String nextCode = null;
        String locLabel;
        if ("DEPARTED".equals(st)) {
            int nextIdx = latestConfirmedWindowIdx + dirSign;
            if (nextIdx >= 0 && nextIdx < windowStops.size()) {
                double frac = computeElapsedSegmentFraction(
                        latestLs, windowStops.get(latestConfirmedWindowIdx), windowStops.get(nextIdx),
                        liveStops, nowMin, false);
                pos = latestConfirmedWindowIdx + dirSign * frac;
                nextCode = norm(windowStops.get(nextIdx).stationCode());
                locLabel = sName + " – " + stationLabel(windowStops.get(nextIdx));
            } else {
                locLabel = "Past " + sName;
            }
        } else {
            locLabel = "At " + sName;
        }
        String tLabel = firstNonBlank(latestLs.actualDeparture(), latestLs.actualArrival(),
                latestLs.expectedDeparture(), latestLs.expectedArrival());
        return new LivePlacement(pos, sCode, nextCode, locLabel, st, latestLs.delayMinutes(), latestLs.platform(), tLabel);
    }

    private int inferDirectionSign(
            List<TrainStation> sharedStops,
            Map<String, Integer> windowIdxByCode,
            TrainLiveStatusDto cachedLive,
            StationBoardTrainDto hubRow,
            String ownSourceCode,
            String ownDestCode,
            Map<String, double[]> coordByCode,
            double[] winVec
    ) {
        if (sharedStops.size() >= 2) {
            List<TrainStation> sorted = new ArrayList<>(sharedStops);
            sorted.sort(Comparator.comparingInt(ts -> ts.getSequenceNumber() != null ? ts.getSequenceNumber() : 0));
            Integer firstW = windowIdxByCode.get(norm(sorted.get(0).getStation().getStationCode()));
            Integer lastW = windowIdxByCode.get(norm(sorted.get(sorted.size() - 1).getStation().getStationCode()));
            Set<String> seenLoopCodes = new HashSet<>();
            boolean hasLoopDuplicate = false;
            for (TrainStation ts : sorted) {
                if (ts.getStation() == null) continue;
                String sc = norm(ts.getStation().getStationCode());
                if (!sc.isEmpty() && !seenLoopCodes.add(sc)) {
                    hasLoopDuplicate = true;
                    break;
                }
            }
            if (!hasLoopDuplicate && firstW != null && lastW != null && !firstW.equals(lastW)) {
                return lastW > firstW ? +1 : -1;
            }
            // Looping/reversing train with no cached live leg: try active hub/live anchor neighbor pair before defaulting
            if (hasLoopDuplicate && hubRow != null) {
                Integer hubW = null;
                if (hubRow.sourceStation() != null && hubRow.destinationStation() != null) {
                    String candSrc = norm(hubRow.sourceStation());
                    String candDst = norm(hubRow.destinationStation());
                    String src = norm(ownSourceCode);
                    String dst = norm(ownDestCode);
                    if (!src.isEmpty() && !dst.isEmpty() && (candSrc.equals(dst) || candDst.equals(src))) return -1;
                    hubW = -1;
                }
                if (hubW == null && firstW != null && lastW != null && !firstW.equals(lastW)) {
                    return lastW > firstW ? +1 : -1;
                }
            }
        }
        if (cachedLive != null && cachedLive.stations() != null && cachedLive.stations().size() >= 2) {
            List<TrainLiveStatusDto.StationStatusDto> liveStops = cachedLive.stations();
            int latestActiveIdx = -1;
            for (int i = 0; i < liveStops.size(); i++) {
                TrainLiveStatusDto.StationStatusDto ls = liveStops.get(i);
                String st = normalizeStatus(ls.status());
                boolean active = "AT_STATION".equals(st) || "ARRIVED".equals(st) || "DEPARTED".equals(st)
                        || (ls.actualArrival() != null && !ls.actualArrival().isBlank())
                        || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank());
                if (active) latestActiveIdx = i;
            }
            // Local consecutive window pair around the train's active leg handles U-turns/reversal loops cleanly
            // while remaining identical to firstW/lastW for monotonic corridors.
            // Prefer the outgoing leg (cur -> next upcoming) when turning around at a reversal station.
            if (latestActiveIdx >= 0) {
                Integer curMatchedW = null;
                for (int i = latestActiveIdx; i >= 0; i--) {
                    Integer w = windowIdxByCode.get(norm(liveStops.get(i).stationCode()));
                    if (w != null) { curMatchedW = w; break; }
                }
                if (curMatchedW != null) {
                    for (int i = latestActiveIdx + 1; i < liveStops.size(); i++) {
                        Integer w = windowIdxByCode.get(norm(liveStops.get(i).stationCode()));
                        if (w != null && !w.equals(curMatchedW)) {
                            return w > curMatchedW ? +1 : -1;
                        }
                    }
                    for (int i = latestActiveIdx - 1; i >= 0; i--) {
                        Integer w = windowIdxByCode.get(norm(liveStops.get(i).stationCode()));
                        if (w != null && !w.equals(curMatchedW)) {
                            return curMatchedW > w ? +1 : -1;
                        }
                    }
                }
            }
            Integer firstW = null, lastW = null;
            for (TrainLiveStatusDto.StationStatusDto ls : liveStops) {
                Integer w = windowIdxByCode.get(norm(ls.stationCode()));
                if (w != null) {
                    if (firstW == null) firstW = w;
                    lastW = w;
                }
            }
            if (firstW != null && lastW != null && !firstW.equals(lastW)) {
                return lastW > firstW ? +1 : -1;
            }
        }
        if (hubRow != null) {
            String candSrc = norm(hubRow.sourceStation());
            String candDst = norm(hubRow.destinationStation());
            String src = norm(ownSourceCode);
            String dst = norm(ownDestCode);
            if (!src.isEmpty() && !dst.isEmpty() && (candSrc.equals(dst) || candDst.equals(src))) return -1;
            // Geographic vector comparison against our corridor window direction (zero guessing on reversed terminals)
            if (winVec != null && coordByCode != null) {
                double[] sCoord = coordByCode.get(candSrc);
                double[] dCoord = coordByCode.get(candDst);
                if (sCoord != null && dCoord != null) {
                    double dx = dCoord[1] - sCoord[1];
                    double dy = dCoord[0] - sCoord[0];
                    double mag = Math.hypot(dx, dy);
                    if (mag > 0.02) {
                        double dot = (dx / mag) * winVec[0] + (dy / mag) * winVec[1];
                        if (dot < -0.15) return -1;
                        if (dot > 0.15) return +1;
                    }
                }
            }
        }
        return +1;
    }

    private Map<String, double[]> loadCandidateEndpointCoords(
            Collection<StationBoardTrainDto> hubRows,
            List<RouteStationDto> windowStops
    ) {
        if (stationRepository == null || hubRows == null || hubRows.isEmpty()) return Map.of();
        Set<String> codes = new HashSet<>();
        for (StationBoardTrainDto r : hubRows) {
            if (r == null) continue;
            if (r.sourceStation() != null && !r.sourceStation().isBlank()) codes.add(norm(r.sourceStation()));
            if (r.destinationStation() != null && !r.destinationStation().isBlank()) codes.add(norm(r.destinationStation()));
        }
        for (RouteStationDto s : windowStops) {
            if (s.stationCode() != null) codes.add(norm(s.stationCode()));
        }
        if (codes.isEmpty()) return Map.of();
        Map<String, double[]> map = new HashMap<>();
        try {
            List<Station> found = stationRepository.findByStationCodeIn(codes);
            if (found != null) {
                for (Station st : found) {
                    if (st != null && st.getStationCode() != null && st.getLatitude() != null && st.getLongitude() != null
                            && !(st.getLatitude() == 0.0 && st.getLongitude() == 0.0)) {
                        map.put(norm(st.getStationCode()), new double[]{st.getLatitude(), st.getLongitude()});
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Candidate station coord lookup skipped: {}", e.getMessage());
        }
        return map;
    }

    private static boolean hasValidCoord(Double lat, Double lng) {
        return lat != null && lng != null
                && Double.isFinite(lat) && Double.isFinite(lng)
                && !(lat == 0.0 && lng == 0.0)
                && lat >= -90.0 && lat <= 90.0
                && lng >= -180.0 && lng <= 180.0;
    }

    private static double[] computeWindowDirectionVector(List<RouteStationDto> windowStops) {
        if (windowStops == null || windowStops.size() < 2) return null;
        RouteStationDto a = null;
        RouteStationDto b = null;
        for (int i = 0; i < windowStops.size(); i++) {
            RouteStationDto s = windowStops.get(i);
            if (hasValidCoord(s.latitude(), s.longitude())) { a = s; break; }
        }
        for (int i = windowStops.size() - 1; i >= 0; i--) {
            RouteStationDto s = windowStops.get(i);
            if (hasValidCoord(s.latitude(), s.longitude())) { b = s; break; }
        }
        if (a == null || b == null || a == b) return null;
        double dx = b.longitude() - a.longitude();
        double dy = b.latitude() - a.latitude();
        double mag = Math.hypot(dx, dy);
        return mag > 0.005 ? new double[]{dx / mag, dy / mag} : null;
    }

    private static String format12hLabel(LocalTime t) {
        if (t == null) return "";
        int h = t.getHour();
        int m = t.getMinute();
        String suffix = h >= 12 ? "PM" : "AM";
        int h12 = h % 12 == 0 ? 12 : h % 12;
        return String.format(Locale.US, "%d:%02d %s", h12, m, suffix);
    }

    private boolean hasAnyConfirmedStopOutsideWindow(
            TrainLiveStatusDto live,
            Map<String, Integer> windowIdxByCode
    ) {
        if (live.currentStationCode() != null && !live.currentStationCode().isBlank()
                && !live.currentStationCode().equals("-")
                && !windowIdxByCode.containsKey(norm(live.currentStationCode()))) {
            return true;
        }
        for (TrainLiveStatusDto.StationStatusDto ls : live.stations()) {
            String st = normalizeStatus(ls.status());
            boolean active = "AT_STATION".equals(st) || "ARRIVED".equals(st) || "DEPARTED".equals(st)
                    || (!"UPCOMING".equals(st) && !"SCHEDULED".equals(st) && !Boolean.TRUE.equals(ls.isPredicted())
                        && ((ls.actualArrival() != null && !ls.actualArrival().isBlank())
                            || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank())));
            if (active && !windowIdxByCode.containsKey(norm(ls.stationCode()))) {
                return true;
            }
        }
        return false;
    }

    private double computeOwnCorridorPos(
            int currentLocalIdx,
            TrainLiveStatusDto ownLive,
            List<RouteStationDto> windowStops,
            int nowMin
    ) {
        if (ownLive == null || ownLive.stations() == null) return currentLocalIdx;
        String code = norm(windowStops.get(currentLocalIdx).stationCode());
        for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
            if (!norm(ls.stationCode()).equals(code)) continue;
            if ("DEPARTED".equals(normalizeStatus(ls.status())) && currentLocalIdx + 1 < windowStops.size()) {
                double frac = computeElapsedSegmentFraction(ls, windowStops.get(currentLocalIdx),
                        windowStops.get(currentLocalIdx + 1), ownLive.stations(), nowMin);
                return currentLocalIdx + frac;
            }
        }
        return currentLocalIdx;
    }

    private double computeElapsedSegmentFraction(
            TrainLiveStatusDto.StationStatusDto currentLs,
            RouteStationDto currentStop,
            RouteStationDto nextStop,
            List<TrainLiveStatusDto.StationStatusDto> allLiveStops,
            int nowMin
    ) {
        return computeElapsedSegmentFraction(currentLs, currentStop, nextStop, allLiveStops, nowMin, true);
    }

    /**
     * Computes real elapsed fraction [0.10..0.90] between currentStop and nextStop.
     * For nearby trains (useRouteFallback=false), strictly uses that train's OWN live stop timestamps
     * (never another train's schedule!) and falls back to 0.45 only when timestamps are missing.
     */
    private double computeElapsedSegmentFraction(
            TrainLiveStatusDto.StationStatusDto currentLs,
            RouteStationDto currentStop,
            RouteStationDto nextStop,
            List<TrainLiveStatusDto.StationStatusDto> allLiveStops,
            int nowMin,
            boolean useRouteFallback
    ) {
        String depRaw = useRouteFallback
                ? firstNonBlank(currentLs.actualDeparture(), currentLs.expectedDeparture())
                : firstNonBlank(currentLs.actualDeparture(), currentLs.expectedDeparture(), currentLs.scheduledDeparture());
        Integer depMin = parseClockMinutes(depRaw);
        if (depMin == null && currentLs.actualArrival() != null && !currentLs.actualArrival().isBlank()) {
            Integer arrAtCur = parseClockMinutes(currentLs.actualArrival());
            if (arrAtCur != null) {
                int halt = (useRouteFallback && currentStop.haltMinutes() != null && currentStop.haltMinutes() > 0)
                        ? currentStop.haltMinutes()
                        : 2;
                depMin = (arrAtCur + halt) % 1440;
            }
        }
        if (depMin == null && useRouteFallback) {
            depMin = parseClockMinutes(firstNonBlank(formatLocalTime(currentStop.departureTime()),
                    formatLocalTime(currentStop.arrivalTime())));
        }
        String nextCode = norm(nextStop.stationCode());
        String nextArrStr = null;
        for (TrainLiveStatusDto.StationStatusDto ls : allLiveStops) {
            if (norm(ls.stationCode()).equals(nextCode)) {
                nextArrStr = useRouteFallback
                        ? firstNonBlank(ls.expectedArrival(), ls.actualArrival(),
                                formatLocalTime(nextStop.arrivalTime()), formatLocalTime(nextStop.departureTime()))
                        : firstNonBlank(ls.expectedArrival(), ls.actualArrival(),
                                ls.scheduledArrival(), ls.expectedDeparture(), ls.scheduledDeparture());
                break;
            }
        }
        if (nextArrStr == null && useRouteFallback) {
            nextArrStr = firstNonBlank(formatLocalTime(nextStop.arrivalTime()), formatLocalTime(nextStop.departureTime()));
        }
        double fallback = useRouteFallback ? 0.35 : 0.45;
        Integer arrMin = parseClockMinutes(nextArrStr);
        if (depMin == null || arrMin == null) return fallback;

        int span = arrMin - depMin;
        if (span < 0) span += 1440;
        if (span <= 0 || span > 720) return fallback;

        // Guard against impossible speed (> 130 km/h) when crossing midnight without date metadata (direction-safe abs!)
        if (currentStop.distance() != null && nextStop.distance() != null) {
            double segKm = Math.abs(nextStop.distance() - currentStop.distance());
            if (segKm > 0 && (segKm / (span / 60.0)) > 130.0) return fallback;
        }

        int elapsed = nowMin - depMin;
        if (elapsed < -720) elapsed += 1440;
        if (elapsed > 720) elapsed -= 1440;
        if (elapsed <= 0) return 0.12;
        return Math.max(0.10, Math.min(0.90, (double) elapsed / span));
    }

    private static Integer parseClockMinutes(String raw) {
        if (raw == null || raw.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,2}):(\\d{2})").matcher(raw.trim());
        if (!m.find()) return null;
        int h = Integer.parseInt(m.group(1));
        int min = Integer.parseInt(m.group(2));
        if (h < 0 || h > 23 || min < 0 || min > 59) return null;
        if (raw.toUpperCase().contains("PM") && h < 12) h += 12;
        if (raw.toUpperCase().contains("AM") && h == 12) h = 0;
        return h * 60 + min;
    }

    private String resolveCenterStationCode(
            String requestedCenter,
            TrainLiveStatusDto live,
            List<RouteStationDto> allStops,
            Map<String, Integer> routeIdxByCode
    ) {
        if (requestedCenter != null && !requestedCenter.isBlank()) {
            String c = norm(requestedCenter);
            if (routeIdxByCode.containsKey(c)) return c;
        }
        if (live != null && live.stations() != null) {
            String bestConfirmed = null;
            int bestIdx = -1;
            for (TrainLiveStatusDto.StationStatusDto ls : live.stations()) {
                String code = norm(ls.stationCode());
                Integer idx = routeIdxByCode.get(code);
                if (idx == null) continue;
                String st = normalizeStatus(ls.status());
                boolean confirmed = "AT_STATION".equals(st) || "ARRIVED".equals(st) || "DEPARTED".equals(st)
                        || (ls.actualArrival() != null && !ls.actualArrival().isBlank())
                        || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank());
                if (confirmed && idx >= bestIdx) {
                    bestIdx = idx;
                    bestConfirmed = code;
                }
            }
            if (bestConfirmed != null) return bestConfirmed;
            if (live.currentStationCode() != null && routeIdxByCode.containsKey(norm(live.currentStationCode()))) {
                return norm(live.currentStationCode());
            }
        }
        return norm(allStops.get(0).stationCode());
    }

    private List<String> chooseDualHubs(
            List<RouteStationDto> windowStops,
            Map<String, String> dbCategoryByCode,
            int currentLocalIdx
    ) {
        if (windowStops.size() <= 1) {
            return List.of(norm(windowStops.get(0).stationCode()));
        }
        RouteStationDto curStop = windowStops.get(currentLocalIdx);
        String curCode = norm(curStop.stationCode());
        String curCat = dbCategoryByCode.get(curCode);
        boolean curIsHub = isJunctionOrMajorHubWithMeta(curStop, curCat, null);

        // 1. Behind/at side: ALWAYS anchor on current station if it IS itself a junction/major hub (e.g. parked at Renigunta Jn RU!)
        //    so we never skip the giant junction we're sitting at in favor of a distant hub.
        String behindCode = null;
        if (curIsHub) {
            behindCode = curCode;
        } else {
            int behindStart = Math.max(0, currentLocalIdx - JUNCTION_SNAP_DISTANCE);
            int behindScore = Integer.MAX_VALUE;
            for (int i = behindStart; i <= currentLocalIdx; i++) {
                RouteStationDto s = windowStops.get(i);
                String code = norm(s.stationCode());
                String cat = dbCategoryByCode.get(code);
                if (!isJunctionOrMajorHubWithMeta(s, cat, null)) continue;
                int score = effectiveHubTierRank(code, cat, null) * 10 + (currentLocalIdx - i);
                if (score < behindScore) {
                    behindScore = score;
                    behindCode = code;
                }
            }
            if (behindCode == null) {
                int fallbackBehind = Math.max(0, currentLocalIdx - 1);
                behindCode = norm(windowStops.get(fallbackBehind).stationCode());
            }
        }

        // 2. Ahead side: snap to a junction or major hub only if within <= 3 stops;
        //    otherwise stay on the immediate next station ahead of us.
        String aheadCode = null;
        if (currentLocalIdx + 1 < windowStops.size()) {
            int aheadEnd = Math.min(windowStops.size() - 1, currentLocalIdx + JUNCTION_SNAP_DISTANCE);
            int aheadScore = Integer.MAX_VALUE;
            for (int i = currentLocalIdx + 1; i <= aheadEnd; i++) {
                RouteStationDto s = windowStops.get(i);
                String code = norm(s.stationCode());
                String cat = dbCategoryByCode.get(code);
                if (!isJunctionOrMajorHubWithMeta(s, cat, null)) continue;
                int score = effectiveHubTierRank(code, cat, null) * 10 + (i - currentLocalIdx);
                if (score < aheadScore) {
                    aheadScore = score;
                    aheadCode = code;
                }
            }
            if (aheadCode == null) {
                aheadCode = norm(windowStops.get(currentLocalIdx + 1).stationCode());
            }
        }

        List<String> hubs = new ArrayList<>(2);
        if (behindCode != null) hubs.add(behindCode);
        if (aheadCode != null && !aheadCode.equals(behindCode)) hubs.add(aheadCode);
        if (hubs.isEmpty()) hubs.add(norm(windowStops.get(currentLocalIdx).stationCode()));
        return hubs;
    }

    private static boolean isJunctionOrMajorHub(RouteStationDto s, String dbCategory) {
        if (dbCategory != null) {
            String cat = dbCategory.trim().toUpperCase().replace("-", "");
            if ("NSG1".equals(cat) || "NSG2".equals(cat) || "NSG3".equals(cat) || "NSG4".equals(cat)) {
                return true;
            }
        }
        String name = s != null && s.stationName() != null ? s.stationName() : "";
        return name.matches("(?i).*\\b(JN|JUNCTION|TERMINAL|TERM|CENTRAL|CANTT|CANT)\\b.*");
    }

    private static boolean isMissingCategory(String cat) {
        if (cat == null) return true;
        String c = cat.trim().toUpperCase(Locale.ROOT);
        return c.isEmpty() || "-".equals(c) || "--".equals(c)
                || "NA".equals(c) || "N/A".equals(c) || "NONE".equals(c) || "NULL".equals(c);
    }

    /** Fallback strictly when DB newCategory is missing/placeholder: promotes only verified/live >= 4-platform hubs. */
    private static boolean isJunctionOrMajorHubWithMeta(
            RouteStationDto s,
            String dbCategory,
            Map<String, Integer> maxObservedPlatformByCode
    ) {
        if (isJunctionOrMajorHub(s, dbCategory)) return true;
        if (!isMissingCategory(dbCategory)) return false;
        String code = s != null ? norm(s.stationCode()) : "";
        if (code.isEmpty()) return false;
        Integer verifiedPf = StationPlatformCatalog.getVerifiedPlatformCount(code);
        if (verifiedPf != null && verifiedPf >= 4) return true;
        return maxObservedPlatformByCode != null && maxObservedPlatformByCode.getOrDefault(code, 0) >= 4;
    }

    /**
     * Peeks StationServiceImpl's warm enhanced "live-station" cache (0 extra API calls).
     * When present, it already includes rescued missing, rescheduled, and 4h-12h delayed trains.
     */
    private List<StationBoardTrainDto> peekEnhancedLiveStationCache(String stationCode) {
        if (cacheManager == null || stationCode == null || stationCode.isBlank()) return null;
        Cache cache = cacheManager.getCache("live-station");
        if (cache == null) return null;
        String code = norm(stationCode);
        for (int hrs : new int[]{2, 3, 4}) {
            try {
                LiveStationBoardResponse res = cache.get(code + ":" + hrs, LiveStationBoardResponse.class);
                if (res != null && res.trains() != null && !res.trains().isEmpty()) {
                    List<StationBoardTrainDto> converted = new ArrayList<>(res.trains().size());
                    for (LiveStationBoardResponse.LiveStationBoardTrain t : res.trains()) {
                        if (t == null || t.trainNumber() == null || t.trainNumber().isBlank()) continue;
                        boolean isHalt = t.passType() == null || t.passType() == StationPassType.STOPPING;
                        String statusStr = t.liveStatus() != null ? t.liveStatus().name() : "UPCOMING";
                        converted.add(new StationBoardTrainDto(
                                t.trainNumber(),
                                t.trainName(),
                                t.trainType(),
                                t.runningDays(),
                                t.source() != null ? t.source().code() : null,
                                t.destination() != null ? t.destination().code() : null,
                                parseLocalTime(t.scheduledArrival()),
                                parseLocalTime(t.scheduledDeparture()),
                                parseLocalTime(t.actualArrival()),
                                parseLocalTime(t.actualDeparture()),
                                t.delayMinutes(),
                                isHalt ? "STOPPING" : "PASS_THROUGH",
                                isHalt,
                                statusStr,
                                1,
                                1,
                                t.platform(),
                                t.rakeType(),
                                t.disruptionStatus(),
                                t.disruptionMessage()
                        ));
                    }
                    return converted;
                }
            } catch (Exception e) {
                logger.debug("[TrainCorridor] Enhanced live-station cache peek skipped for {}:{}: {}", code, hrs, e.getMessage());
            }
        }
        return null;
    }

    private static LocalTime parseLocalTime(String raw) {
        Integer mins = parseClockMinutes(raw);
        return mins != null ? LocalTime.of(mins / 60, mins % 60) : null;
    }

    private void loadCorridorRowsForCodes(
            List<String> codes,
            Map<String, List<TrainStation>> rowsByTrain,
            Map<String, String> dbCategoryByCode,
            Set<String> queriedStationCodes,
            Set<String> seenTrainStationKeys
    ) {
        if (codes == null || codes.isEmpty()) return;
        List<String> toQuery = new ArrayList<>(codes.size());
        for (String c : codes) {
            if (c != null && !c.isEmpty() && queriedStationCodes.add(c)) {
                toQuery.add(c);
            }
        }
        if (toQuery.isEmpty()) return;
        List<TrainStation> corridorRows = trainStationRepository.findByStationCodesWithDetails(toQuery);
        if (corridorRows == null) return;
        for (TrainStation ts : corridorRows) {
            if (ts == null || ts.getTrain() == null || ts.getStation() == null) continue;
            String tNum = norm(ts.getTrain().getTrainNumber());
            String sCode = norm(ts.getStation().getStationCode());
            if (tNum.isEmpty() || sCode.isEmpty()) continue;
            if (ts.getStation().getNewCategory() != null) {
                dbCategoryByCode.putIfAbsent(sCode, ts.getStation().getNewCategory());
            }
            String seqPart = ts.getSequenceNumber() != null ? String.valueOf(ts.getSequenceNumber()) : "";
            if (seenTrainStationKeys.add(tNum + "@" + sCode + "@" + seqPart)) {
                rowsByTrain.computeIfAbsent(tNum, k -> new ArrayList<>()).add(ts);
            }
        }
    }

    /** Counts active corridor candidates in each independent bucket: [0]=aheadSame, [1]=behindSame, [2]=opposite. */
    private int[] countActiveBucketCandidates(
            Set<String> allCandidates,
            Map<String, List<TrainStation>> rowsByTrain,
            Map<String, StationBoardTrainDto> hubRowByTrain,
            Map<String, String> hubCodeByTrain,
            Map<String, TrainLiveStatusDto> warmLiveByTrain,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            int currentLocalIdx,
            String centerCode,
            LocalDate todayIst,
            LocalTime nowIst,
            int nowMin,
            String ownSourceCode,
            String ownDestCode,
            Map<String, double[]> coordByCode,
            double[] winVec,
            Map<String, List<TrainExceptionDTO>> activeDisIdx
    ) {
        int aheadSame = 0, behindSame = 0, opposite = 0;
        java.time.LocalDateTime nowDt = todayIst.atTime(nowIst);

        for (String candNum : allCandidates) {
            List<TrainStation> sharedStops = rowsByTrain.getOrDefault(candNum, List.of());
            StationBoardTrainDto hubRow = hubRowByTrain.get(candNum);
            TrainLiveStatusDto warm = warmLiveByTrain.get(candNum);
            boolean onCorridor = sharedStops.size() >= 2;
            Integer bestIdx = null;

            if (warm != null) {
                if (isProbedTrainDoneOrOutside(warm, windowStops, windowIdxByCode, nowMin)) continue;
                Integer located = locateWarmLiveIdx(warm, windowStops, windowIdxByCode, nowMin);
                if (located != null) bestIdx = located;
            }
            Integer staleHubIdx = null;
            int dirSignForCand = inferDirectionSign(sharedStops, windowIdxByCode, warm, hubRow,
                    ownSourceCode, ownDestCode, coordByCode, winVec);
            if (bestIdx == null && hubRow != null && !"CANCELLED".equals(normalizeStatus(hubRow.currentStatus()))) {
                Integer diff = computeHubBoardSignedDiffMin(hubRow, nowMin);
                if (diff != null && diff >= -PROBE_LOOKBACK_MINS && diff <= PROBE_LOOKAHEAD_MINS) {
                    String rowHubCode = hubCodeByTrain.get(candNum);
                    Integer hubW = rowHubCode != null ? windowIdxByCode.get(rowHubCode) : null;
                    if (hubW != null) {
                        // For stale DEPARTED > 15m rows on corridor trains, evaluate sharedStops along dirSign first
                        if (isStaleDepartedHubRow(hubRow, nowMin) && onCorridor) {
                            staleHubIdx = hubW;
                        } else {
                            bestIdx = hubW;
                        }
                    }
                }
            }
            if (bestIdx == null && onCorridor && !isProbeCleared(candNum, centerCode)) {
                Train trainEntity = sharedStops.get(0).getTrain();
                String runningDays = trainEntity != null ? trainEntity.getRunningDays() : null;
                int hubDelayShift = resolveEffectiveHubShiftMinutes(hubRow);
                LocalDate[] candDates = new LocalDate[]{
                        todayIst.minusDays(2), todayIst.minusDays(1), todayIst, todayIst.plusDays(1)
                };
                outer:
                for (TrainStation ts : sharedStops) {
                    LocalTime ref = ts.getArrivalTime() != null ? ts.getArrivalTime() : ts.getDepartureTime();
                    if (ref == null) continue;
                    Integer w = ts.getStation() != null ? windowIdxByCode.get(norm(ts.getStation().getStationCode())) : null;
                    if (w == null) continue;
                    if (staleHubIdx != null && ((dirSignForCand > 0 && w < staleHubIdx) || (dirSignForCand < 0 && w > staleHubIdx))) {
                        continue;
                    }
                    int dayOffset = ts.getArrivalDay() != null && ts.getArrivalDay() > 0 ? ts.getArrivalDay() : 1;
                    for (LocalDate candDate : candDates) {
                        if (!runsForBoardingDate(runningDays, candDate, dayOffset)) continue;
                        LocalDate originDate = candDate.minusDays(Math.max(0, dayOffset - 1));
                        DisruptionLookupHelper.ResolvedDisruption dis =
                                (disruptionLookupHelper != null && !activeDisIdx.isEmpty())
                                        ? disruptionLookupHelper.resolve(activeDisIdx, candNum, originDate.toString(), false)
                                        : null;
                        if (dis != null && dis.status() != null) {
                            String ds = dis.status().toUpperCase(Locale.ROOT);
                            if (ds.contains("CANCEL") && !ds.contains("PARTIAL")) continue;
                        }
                        Integer reschedDelay = dis != null
                                ? DisruptionLookupHelper.resolveRescheduledDelayMinutes(dis, ref)
                                : null;
                        Integer knownObservedDelay = getObservedDelayMinutes(candNum, originDate.toString());
                        int reschedShift = (reschedDelay != null && reschedDelay > 0) ? reschedDelay : 0;
                        int obsShift = (knownObservedDelay != null && knownObservedDelay >= 30) ? knownObservedDelay : 0;
                        int shiftMins = Math.max(Math.max(reschedShift, obsShift), hubDelayShift);
                        if (candDate.isBefore(todayIst.minusDays(1)) && reschedShift <= 0 && obsShift <= 0) continue;
                        java.time.LocalDateTime effPassage = candDate.atTime(ref).plusMinutes(shiftMins);
                        long diffMins = java.time.Duration.between(nowDt, effPassage).toMinutes();
                        // Only widen lookback to 48h for confirmed RESCHEDULED disruptions (not small observed delays on hub boards!)
                        long effectiveLookback = reschedShift > 0 ? 48L * 60L : PROBE_LOOKBACK_MINS;
                        if (diffMins >= -effectiveLookback && diffMins <= PROBE_LOOKAHEAD_MINS) {
                            bestIdx = w;
                            break outer;
                        }
                    }
                }
            }
            if (bestIdx == null && staleHubIdx != null) {
                bestIdx = staleHubIdx;
            }
            if (bestIdx == null) continue;

            boolean isOpposite = dirSignForCand < 0;
            if (isOpposite) opposite++;
            else if (bestIdx >= currentLocalIdx) aheadSame++;
            else behindSame++;
        }
        return new int[]{aheadSame, behindSame, opposite};
    }

    private Integer locateWarmLiveIdx(
            TrainLiveStatusDto warm,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            int nowMin
    ) {
        String curr = norm(warm.currentStationCode());
        Integer idx = !curr.isEmpty() ? windowIdxByCode.get(curr) : null;
        if (idx != null) return idx;
        LivePlacement mapped = locateLiveTrainInWindow(warm, windowStops, windowIdxByCode, +1, nowMin);
        if (mapped == null) mapped = locateLiveTrainInWindow(warm, windowStops, windowIdxByCode, -1, nowMin);
        return mapped != null ? (int) Math.round(mapped.pos()) : null;
    }

    private static int hubBoardRowPriority(StationBoardTrainDto r) {
        String st = normalizeStatus(r.currentStatus());
        if ("AT_STATION".equals(st) || "ARRIVED".equals(st)) return 3;
        if ("DEPARTED".equals(st)) return 2;
        if ("CANCELLED".equals(st)) return 0;
        return 1;
    }

    private static Integer computeHubBoardSignedDiffMin(StationBoardTrainDto row, int nowMin) {
        if (row == null) return null;
        LocalTime tActual = firstNonNull(row.actualDeparture(), row.actualArrival());
        LocalTime tSched = firstNonNull(row.scheduledDeparture(), row.scheduledArrival());
        int d = row.delayMinutes() != null ? row.delayMinutes() : 0;
        LocalTime tRef = tActual != null ? tActual : (tSched != null && d != 0 ? tSched.plusMinutes(d) : tSched);
        if (tRef == null) return null;
        int diff = (tRef.getHour() * 60 + tRef.getMinute()) - nowMin;
        if (diff < -720) diff += 1440;
        if (diff > 720) diff -= 1440;
        return diff;
    }

    /**
     * Direction-agnostic tie-breaker when merging multiple hub boards:
     * keeps the most recent DEPARTED event (works for both same-dir AHEAD and OPPOSITE trains),
     * or the closest-to-now AT_STATION/UPCOMING event.
     */
    private static boolean shouldReplaceHubRow(StationBoardTrainDto prevRow, StationBoardTrainDto nextRow, int nowMin) {
        int prevPrio = hubBoardRowPriority(prevRow);
        int nextPrio = hubBoardRowPriority(nextRow);
        if (nextPrio != prevPrio) return nextPrio > prevPrio;
        Integer prevDiff = computeHubBoardSignedDiffMin(prevRow, nowMin);
        Integer nextDiff = computeHubBoardSignedDiffMin(nextRow, nowMin);
        if (prevDiff == null || nextDiff == null) return false;
        if (nextPrio == 2) { // Both DEPARTED: pick the most recent departure relative to now
            if (prevDiff <= 2 && nextDiff <= 2) return nextDiff > prevDiff;
            return Math.abs(nextDiff) < Math.abs(prevDiff);
        }
        return Math.abs(nextDiff) < Math.abs(prevDiff);
    }

    private static boolean isStaleDepartedHubRow(StationBoardTrainDto hubRow, int nowMin) {
        if (hubRow == null || !"DEPARTED".equals(normalizeStatus(hubRow.currentStatus()))) return false;
        Integer diff = computeHubBoardSignedDiffMin(hubRow, nowMin);
        return diff == null || diff < -HUB_DEPARTED_MAX_MINS;
    }

    private static int resolveEffectiveHubShiftMinutes(StationBoardTrainDto hubRow) {
        if (hubRow == null || hubRow.delayMinutes() == null || hubRow.delayMinutes() <= 0) return 0;
        return hubRow.delayMinutes();
    }

    private record ProbeTarget(String trainNumber, String originDateOrNull) {
        String label() {
            return originDateOrNull != null ? (trainNumber + "@" + originDateOrNull) : trainNumber;
        }
    }

    private record ScoredProbe(String num, String originDateOrNull, boolean onCorridor, boolean isAhead,
                               boolean isOpposite, boolean alreadyAtHub, int timeAbsDiff) {}

    private List<ProbeTarget> selectProbeCandidates(
            Set<String> allCandidates,
            Map<String, List<TrainStation>> rowsByTrain,
            Map<String, StationBoardTrainDto> hubRowByTrain,
            Map<String, String> hubCodeByTrain,
            Map<String, TrainLiveStatusDto> alreadyWarm,
            Map<String, Integer> windowIdxByCode,
            int currentLocalIdx,
            String centerCode,
            LocalDate todayIst,
            LocalTime nowIst,
            int nowMin,
            String ownSourceCode,
            String ownDestCode,
            Map<String, double[]> coordByCode,
            double[] winVec,
            Map<String, List<TrainExceptionDTO>> activeDisIdx
    ) {
        List<ScoredProbe> aheadCorridor = new ArrayList<>();
        List<ScoredProbe> behindCorridor = new ArrayList<>();
        List<ScoredProbe> aheadOther = new ArrayList<>();
        List<ScoredProbe> behindOther = new ArrayList<>();
        List<ScoredProbe> delayedCorridorFallback = new ArrayList<>();
        java.time.LocalDateTime nowDt = todayIst.atTime(nowIst);

        for (String candNum : allCandidates) {
            if (alreadyWarm.containsKey(candNum)) continue;
            StationBoardTrainDto hubRow = hubRowByTrain.get(candNum);
            if (hubRow != null && "CANCELLED".equals(normalizeStatus(hubRow.currentStatus()))) continue;

            List<TrainStation> sharedStops = rowsByTrain.getOrDefault(candNum, List.of());
            boolean onCorridor = sharedStops.size() >= 2;
            boolean alreadyAtHub = false;
            Integer bestAbs = null;
            int bestIdx = currentLocalIdx;
            String bestOriginDate = null;
            Integer delayedAbs = null;
            int delayedIdx = currentLocalIdx;
            String delayedOriginDate = null;

            Integer staleHubAbs = null;
            Integer staleHubIdx = null;
            int dirSignForCand = inferDirectionSign(sharedStops, windowIdxByCode, null, hubRow,
                    ownSourceCode, ownDestCode, coordByCode, winVec);
            if (hubRow != null) {
                String hubNormStatus = normalizeStatus(hubRow.currentStatus());
                alreadyAtHub = "AT_STATION".equals(hubNormStatus) || "ARRIVED".equals(hubNormStatus);
                Integer diff = computeHubBoardSignedDiffMin(hubRow, nowMin);
                if (diff != null && diff >= -PROBE_LOOKBACK_MINS && diff <= PROBE_LOOKAHEAD_MINS) {
                    String rowHubCode = hubCodeByTrain.get(candNum);
                    Integer hubW = rowHubCode != null ? windowIdxByCode.get(rowHubCode) : null;
                    if (isStaleDepartedHubRow(hubRow, nowMin) && onCorridor && hubW != null) {
                        // Do not lock a stale DEPARTED hub row (e.g. PDPL 22m ago); check sharedStops ahead along dirSign first
                        staleHubAbs = Math.abs(diff);
                        staleHubIdx = hubW;
                    } else {
                        bestAbs = Math.abs(diff);
                        if (hubW != null) bestIdx = hubW;
                    }
                }
            }

            if (bestAbs == null && !sharedStops.isEmpty()) {
                Train trainEntity = sharedStops.get(0).getTrain();
                String runningDays = trainEntity != null ? trainEntity.getRunningDays() : null;
                int hubDelayShift = resolveEffectiveHubShiftMinutes(hubRow);
                LocalDate[] candDates = new LocalDate[]{
                        todayIst.minusDays(2), todayIst.minusDays(1), todayIst, todayIst.plusDays(1)
                };
                boolean bestIsReschedPrior = false;
                for (TrainStation ts : sharedStops) {
                    LocalTime ref = ts.getArrivalTime() != null ? ts.getArrivalTime() : ts.getDepartureTime();
                    if (ref == null) continue;
                    Integer w = ts.getStation() != null ? windowIdxByCode.get(norm(ts.getStation().getStationCode())) : null;
                    if (staleHubIdx != null && w != null
                            && ((dirSignForCand > 0 && w < staleHubIdx) || (dirSignForCand < 0 && w > staleHubIdx))) {
                        continue;
                    }
                    int dayOffset = ts.getArrivalDay() != null && ts.getArrivalDay() > 0 ? ts.getArrivalDay() : 1;
                    for (LocalDate candDate : candDates) {
                        if (!runsForBoardingDate(runningDays, candDate, dayOffset)) continue;
                        LocalDate originDate = candDate.minusDays(Math.max(0, dayOffset - 1));
                        DisruptionLookupHelper.ResolvedDisruption dis =
                                (disruptionLookupHelper != null && !activeDisIdx.isEmpty())
                                        ? disruptionLookupHelper.resolve(activeDisIdx, candNum, originDate.toString(), false)
                                        : null;
                        if (dis != null && dis.status() != null) {
                            String ds = dis.status().toUpperCase(Locale.ROOT);
                            if (ds.contains("CANCEL") && !ds.contains("PARTIAL")) {
                                continue; // Never waste a probe slot on a confirmed full-cancelled rake
                            }
                        }
                        Integer reschedDelay = dis != null
                                ? DisruptionLookupHelper.resolveRescheduledDelayMinutes(dis, ref)
                                : null;
                        Integer knownObservedDelay = getObservedDelayMinutes(candNum, originDate.toString());
                        int reschedShift = (reschedDelay != null && reschedDelay > 0) ? reschedDelay : 0;
                        int obsShift = (knownObservedDelay != null && knownObservedDelay >= 30) ? knownObservedDelay : 0;
                        int shiftMins = Math.max(Math.max(reschedShift, obsShift), hubDelayShift);
                        // Only scan dates >= 2 days back when a known reschedule or observed delay shifts it into view
                        if (candDate.isBefore(todayIst.minusDays(1)) && reschedShift <= 0 && obsShift <= 0) {
                            continue;
                        }
                        java.time.LocalDateTime effPassage = candDate.atTime(ref).plusMinutes(shiftMins);
                        long diffMins = java.time.Duration.between(nowDt, effPassage).toMinutes();
                        // Only widen lookback to 48h and prioritize prior-day origin dates for confirmed RESCHEDULED
                        // disruptions — never let a 30m-53m observed hub delay hijacked yesterday's completed daily rake!
                        long effectiveLookback = reschedShift > 0 ? 48L * 60L : PROBE_LOOKBACK_MINS;
                        if (diffMins >= -effectiveLookback && diffMins <= PROBE_LOOKAHEAD_MINS) {
                            int abs = (int) Math.abs(diffMins);
                            boolean isReschedPrior = reschedShift > 0 && candDate.isBefore(todayIst);
                            boolean beatsCurrent = bestAbs == null
                                    || (isReschedPrior && !bestIsReschedPrior)
                                    || (isReschedPrior == bestIsReschedPrior && abs < bestAbs);
                            if (beatsCurrent) {
                                bestAbs = abs;
                                bestIsReschedPrior = isReschedPrior;
                                if (w != null) bestIdx = w;
                                bestOriginDate = (reschedShift > 0 && (candDate.isBefore(todayIst) || reschedShift >= 720 || diffMins < -PROBE_LOOKBACK_MINS))
                                        ? originDate.toString()
                                        : ((obsShift > 0 && candDate.isBefore(todayIst)) ? originDate.toString() : null);
                            }
                        } else if (reschedShift == 0
                                && obsShift == 0
                                && hubDelayShift == 0
                                && onCorridor
                                && !Boolean.FALSE.equals(ts.getIsHalt())
                                && diffMins < -PROBE_LOOKBACK_MINS
                                && diffMins >= -DELAYED_FALLBACK_MAX_MINS
                                && !isProbeCleared(candNum, centerCode)) {
                            int abs = (int) Math.abs(diffMins);
                            if (delayedAbs == null || abs < delayedAbs) {
                                delayedAbs = abs;
                                if (w != null) delayedIdx = w;
                                delayedOriginDate = candDate.isBefore(todayIst) ? originDate.toString() : null;
                            }
                        }
                    }
                }
            }
            if (bestAbs == null && staleHubAbs != null) {
                bestAbs = staleHubAbs;
                if (staleHubIdx != null) bestIdx = staleHubIdx;
            }
            if (bestAbs == null) {
                if (delayedAbs != null) {
                    delayedCorridorFallback.add(new ScoredProbe(
                            candNum, delayedOriginDate, true, delayedIdx >= currentLocalIdx, dirSignForCand < 0, false, delayedAbs));
                }
                continue;
            }

            boolean isOpposite = dirSignForCand < 0;
            boolean isAhead = bestIdx >= currentLocalIdx;
            ScoredProbe sp = new ScoredProbe(candNum, bestOriginDate, onCorridor, isAhead, isOpposite, alreadyAtHub, bestAbs);
            if (onCorridor) {
                if (isAhead) aheadCorridor.add(sp); else behindCorridor.add(sp);
            } else {
                if (isAhead) aheadOther.add(sp); else behindOther.add(sp);
            }
        }

        // Probe in-transit/unconfirmed trains before trains already confirmed AT_STATION on a board.
        // Separate into 3 independent buckets: AHEAD same-dir, BEHIND same-dir, and OPPOSITE (1st CROSSING + 1st CROSSED).
        Comparator<ScoredProbe> cmp = Comparator.comparing(ScoredProbe::alreadyAtHub)
                .thenComparingInt(ScoredProbe::timeAbsDiff);
        List<ScoredProbe> aheadSameCorridor = new ArrayList<>();
        List<ScoredProbe> behindSameCorridor = new ArrayList<>();
        List<ScoredProbe> oppAheadCorridor = new ArrayList<>();
        List<ScoredProbe> oppBehindCorridor = new ArrayList<>();
        for (ScoredProbe sp : aheadCorridor) {
            if (sp.isOpposite()) oppAheadCorridor.add(sp); else aheadSameCorridor.add(sp);
        }
        for (ScoredProbe sp : behindCorridor) {
            if (sp.isOpposite()) oppBehindCorridor.add(sp); else behindSameCorridor.add(sp);
        }
        aheadSameCorridor.sort(cmp);
        behindSameCorridor.sort(cmp);
        oppAheadCorridor.sort(cmp);
        oppBehindCorridor.sort(cmp);
        aheadOther.sort(cmp);
        behindOther.sort(cmp);

        List<ScoredProbe> oppCorridor = new ArrayList<>(oppAheadCorridor.size() + oppBehindCorridor.size());
        int oa = 0, ob = 0;
        while (oa < oppAheadCorridor.size() || ob < oppBehindCorridor.size()) {
            if (oa < oppAheadCorridor.size()) oppCorridor.add(oppAheadCorridor.get(oa++));
            if (ob < oppBehindCorridor.size()) oppCorridor.add(oppBehindCorridor.get(ob++));
        }

        // Pass 1: Reserve up to 2 AHEAD same-dir + 2 BEHIND same-dir + 2 OPPOSITE (<= 6 slots)
        int maxProbes = resolveMaxLiveTrainProbes();
        int dedicatedDelayedCap = Math.min(MAX_DEDICATED_DELAYED_PROBES, Math.max(1, maxProbes - 6));
        List<ProbeTarget> selected = new ArrayList<>(maxProbes);
        Set<String> seen = new HashSet<>();
        int a = 0, b = 0, o = 0;
        while (selected.size() < maxProbes
                && (a < Math.min(MIN_BUCKET_TRAINS, aheadSameCorridor.size())
                || b < Math.min(MIN_BUCKET_TRAINS, behindSameCorridor.size())
                || o < Math.min(MIN_BUCKET_TRAINS, oppCorridor.size()))) {
            if (a < Math.min(MIN_BUCKET_TRAINS, aheadSameCorridor.size()) && seen.add(aheadSameCorridor.get(a).num())) {
                selected.add(new ProbeTarget(aheadSameCorridor.get(a).num(), aheadSameCorridor.get(a).originDateOrNull()));
            }
            a++;
            if (selected.size() >= maxProbes) break;
            if (b < Math.min(MIN_BUCKET_TRAINS, behindSameCorridor.size()) && seen.add(behindSameCorridor.get(b).num())) {
                selected.add(new ProbeTarget(behindSameCorridor.get(b).num(), behindSameCorridor.get(b).originDateOrNull()));
            }
            b++;
            if (selected.size() >= maxProbes) break;
            if (o < Math.min(MIN_BUCKET_TRAINS, oppCorridor.size()) && seen.add(oppCorridor.get(o).num())) {
                selected.add(new ProbeTarget(oppCorridor.get(o).num(), oppCorridor.get(o).originDateOrNull()));
            }
            o++;
        }

        // Pass 1B: Reserve dedicated slots (1..5 scaled to maxProbes) for closest >90m..15h overdue stopping trains
        int delayedAdded = 0;
        if (!delayedCorridorFallback.isEmpty()) {
            delayedCorridorFallback.sort(Comparator.comparingInt(ScoredProbe::timeAbsDiff));
            for (ScoredProbe dp : delayedCorridorFallback) {
                if (selected.size() >= maxProbes || delayedAdded >= dedicatedDelayedCap) break;
                if (seen.add(dp.num())) {
                    selected.add(new ProbeTarget(dp.num(), dp.originDateOrNull()));
                    delayedAdded++;
                }
            }
        }

        // Pass 2: Fill remaining probe slots round-robin across extra corridor trains (total still <= maxProbes)
        while (selected.size() < maxProbes
                && (a < aheadSameCorridor.size() || b < behindSameCorridor.size() || o < oppCorridor.size())) {
            if (a < aheadSameCorridor.size() && seen.add(aheadSameCorridor.get(a).num())) {
                selected.add(new ProbeTarget(aheadSameCorridor.get(a).num(), aheadSameCorridor.get(a).originDateOrNull()));
            }
            a++;
            if (selected.size() >= maxProbes) break;
            if (b < behindSameCorridor.size() && seen.add(behindSameCorridor.get(b).num())) {
                selected.add(new ProbeTarget(behindSameCorridor.get(b).num(), behindSameCorridor.get(b).originDateOrNull()));
            }
            b++;
            if (selected.size() >= maxProbes) break;
            if (o < oppCorridor.size() && seen.add(oppCorridor.get(o).num())) {
                selected.add(new ProbeTarget(oppCorridor.get(o).num(), oppCorridor.get(o).originDateOrNull()));
            }
            o++;
        }
        int ao = 0, bo = 0;
        while (selected.size() < maxProbes && (ao < aheadOther.size() || bo < behindOther.size())) {
            if (ao < aheadOther.size() && seen.add(aheadOther.get(ao).num())) {
                selected.add(new ProbeTarget(aheadOther.get(ao).num(), aheadOther.get(ao).originDateOrNull()));
            }
            ao++;
            if (selected.size() >= maxProbes) break;
            if (bo < behindOther.size() && seen.add(behindOther.get(bo).num())) {
                selected.add(new ProbeTarget(behindOther.get(bo).num(), behindOther.get(bo).originDateOrNull()));
            }
            bo++;
        }
        // Pass 2C spare-slot lane: add extra un-rescheduled heavily delayed corridor trains when slots remain
        if (selected.size() < maxProbes && !delayedCorridorFallback.isEmpty()) {
            for (ScoredProbe dp : delayedCorridorFallback) {
                if (selected.size() >= maxProbes || delayedAdded >= MAX_SPARE_DELAYED_PROBES) break;
                if (seen.add(dp.num())) {
                    selected.add(new ProbeTarget(dp.num(), dp.originDateOrNull()));
                    delayedAdded++;
                }
            }
        }
        return selected;
    }

    private boolean isProbedTrainDoneOrOutside(
            TrainLiveStatusDto live,
            List<RouteStationDto> windowStops,
            Map<String, Integer> windowIdxByCode,
            int nowMin
    ) {
        if (live == null) return false;
        String runU = live.runStatus() != null ? live.runStatus().trim().toUpperCase().replace('-', '_').replace(' ', '_') : "";
        if (Boolean.TRUE.equals(live.isCancelled())
                || runU.contains("CANCEL")
                || runU.equals("COMPLETED") || runU.equals("REACHED") || runU.equals("REACHED_DESTINATION")
                || runU.equals("TERMINATED") || runU.equals("FINISHED")) {
            return true;
        }
        if (live.stations() != null && !live.stations().isEmpty()) {
            LivePlacement p = locateLiveTrainInWindow(live, windowStops, windowIdxByCode, +1, nowMin);
            LivePlacement pRev = locateLiveTrainInWindow(live, windowStops, windowIdxByCode, -1, nowMin);
            return p == null && pRev == null && hasAnyConfirmedStopOutsideWindow(live, windowIdxByCode);
        }
        return false;
    }

    private static void promoteFirstOpposite(List<ScoredProbe> sorted) {
        if (sorted.size() <= 1) return;
        for (int i = 0; i < sorted.size(); i++) {
            ScoredProbe item = sorted.get(i);
            if (item.isOpposite()) {
                if (i > 0) {
                    sorted.remove(i);
                    sorted.add(0, item);
                }
                return;
            }
        }
    }

    private Map<String, TrainLiveStatusDto> fetchLiveProbesParallel(List<ProbeTarget> probeTargets) {
        Map<String, TrainLiveStatusDto> out = new ConcurrentHashMap<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>(probeTargets.size());
        for (ProbeTarget target : probeTargets) {
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    TrainLiveStatusDto live = target.originDateOrNull() != null
                            ? trainService.getTrainLiveStatus(target.trainNumber(), target.originDateOrNull())
                            : trainService.getTrainLiveStatus(target.trainNumber());
                    if (live != null) {
                        out.put(target.trainNumber(), live);
                    }
                } catch (Exception e) {
                    logger.debug("[TrainCorridor] Live probe skipped for {}: {}", target.label(), e.getMessage());
                }
            }, corridorProbeExecutor));
        }
        for (CompletableFuture<Void> f : futures) {
            try {
                f.get(LIVE_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                f.cancel(true);
            }
        }
        return out;
    }

    private TrainLiveStatusDto peekLiveCache(String trainNumber, String journeyDate, LocalDate todayIst) {
        if (cacheManager == null) return null;
        Cache cache = cacheManager.getCache("train:live");
        if (cache == null) return null;
        try {
            if (journeyDate != null && !journeyDate.isBlank()) {
                TrainLiveStatusDto exact = cache.get(trainNumber + "_" + journeyDate.trim(), TrainLiveStatusDto.class);
                if (exact != null) return exact;
            }
            // Check today + multi-day origin dates (yesterday / 2 / 3 days ago) so 24h-48h+ late rakes are hit (0 API calls)
            for (int d = 0; d <= 3; d++) {
                TrainLiveStatusDto hit = cache.get(trainNumber + "_" + todayIst.minusDays(d), TrainLiveStatusDto.class);
                if (hit != null) return hit;
            }
            return cache.get(trainNumber + "_current", TrainLiveStatusDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isTrainOnCorridor(
            List<TrainStation> sharedStops,
            TrainLiveStatusDto cachedLive,
            Map<String, Integer> windowIdxByCode
    ) {
        Set<String> matched = new HashSet<>();
        if (sharedStops != null) {
            for (TrainStation ts : sharedStops) {
                if (ts != null && ts.getStation() != null && ts.getStation().getStationCode() != null) {
                    String c = norm(ts.getStation().getStationCode());
                    if (windowIdxByCode.containsKey(c)) matched.add(c);
                }
            }
        }
        if (matched.size() < 2 && cachedLive != null && cachedLive.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : cachedLive.stations()) {
                String c = norm(ls.stationCode());
                if (windowIdxByCode.containsKey(c)) matched.add(c);
            }
        }
        return matched.size() >= 2;
    }

    private static List<CorridorTrainDto> balanceAheadAndBehind(List<CorridorTrainDto> list, double ownPos) {
        if (list.size() <= 1) return list;
        List<CorridorTrainDto> ahead = new ArrayList<>();
        List<CorridorTrainDto> behind = new ArrayList<>();
        for (CorridorTrainDto t : list) {
            if (t.corridorPos() >= ownPos) ahead.add(t);
            else behind.add(t);
        }
        Comparator<CorridorTrainDto> byDist = Comparator.comparingDouble(t -> Math.abs(t.corridorPos() - ownPos));
        ahead.sort(byDist);
        behind.sort(byDist);
        List<CorridorTrainDto> out = new ArrayList<>(list.size());
        int i = 0, j = 0;
        while (i < ahead.size() || j < behind.size()) {
            if (i < ahead.size()) out.add(ahead.get(i++));
            if (j < behind.size()) out.add(behind.get(j++));
        }
        return out;
    }

    private static void appendUpTo(List<CorridorTrainDto> target, List<CorridorTrainDto> source, int cap) {
        if (target.size() >= cap || source == null) return;
        Set<String> seen = new HashSet<>();
        for (CorridorTrainDto t : target) seen.add(t.trainNumber());
        for (CorridorTrainDto t : source) {
            if (target.size() >= cap) break;
            if (seen.add(t.trainNumber())) target.add(t);
        }
    }

    private String buildOwnLocationLabel(
            TrainLiveStatusDto.StationStatusDto currentLs,
            RouteStationDto currentStop,
            List<RouteStationDto> windowStops,
            int currentLocalIdx
    ) {
        String name = stationLabel(currentStop);
        if (currentLs != null && "DEPARTED".equals(normalizeStatus(currentLs.status()))
                && currentLocalIdx + 1 < windowStops.size()) {
            return name + " – " + stationLabel(windowStops.get(currentLocalIdx + 1));
        }
        return "At " + name;
    }

    private static String resolveRelation(int dirSign, double otherPos, double ownPos) {
        if (dirSign < 0) {
            return otherPos >= ownPos - 0.5 ? "CROSSING" : "CROSSED";
        }
        return otherPos >= ownPos - 0.05 ? "AHEAD" : "BEHIND";
    }

    private static boolean runsForBoardingDate(String runningDays, LocalDate boardingDate, int dayOffsetAtStation) {
        if (runningDays == null || runningDays.isBlank()) return true;
        String rd = runningDays.trim().toUpperCase();
        if (rd.contains("DAILY") || rd.contains("ALL")) return true;
        LocalDate originDate = boardingDate.minusDays(Math.max(0, dayOffsetAtStation - 1));
        DayOfWeek dow = originDate.getDayOfWeek();
        String abbrev = switch (dow) {
            case MONDAY -> "MON";
            case TUESDAY -> "TUE";
            case WEDNESDAY -> "WED";
            case THURSDAY -> "THU";
            case FRIDAY -> "FRI";
            case SATURDAY -> "SAT";
            case SUNDAY -> "SUN";
        };
        if (rd.contains(abbrev)) return true;
        String digitsOnly = rd.replaceAll("[^01]", "");
        if (digitsOnly.length() == 7) {
            return digitsOnly.charAt(dow.getValue() - 1) == '1';
        }
        return false;
    }

    private static int sourcePriority(String source) {
        return switch (source) {
            case "LIVE_CACHE" -> 1;
            case "HUB_LIVE" -> 2;
            default -> 3;
        };
    }

    private static int hubTierRank(String cat) {
        if (cat == null) return 6;
        return switch (cat.trim().toUpperCase().replace("-", "")) {
            case "NSG1" -> 1;
            case "NSG2" -> 2;
            case "NSG3" -> 3;
            case "NSG4" -> 4;
            case "SG1", "NSG5" -> 5;
            default -> 6;
        };
    }

    private static int effectiveHubTierRank(
            String stationCode,
            String cat,
            Map<String, Integer> maxObservedPlatformByCode
    ) {
        if (!isMissingCategory(cat)) return hubTierRank(cat);
        if (stationCode != null && !stationCode.isBlank()) {
            Integer verifiedPf = StationPlatformCatalog.getVerifiedPlatformCount(stationCode);
            if ((verifiedPf != null && verifiedPf >= 4)
                    || (maxObservedPlatformByCode != null && maxObservedPlatformByCode.getOrDefault(stationCode, 0) >= 4)) {
                return 4;
            }
        }
        return 6;
    }

    public static String toCategoryBadge(String trainType, String trainName) {
        String s = ((trainType != null ? trainType : "") + " " + (trainName != null ? trainName : "")).toUpperCase();
        if (s.contains("VANDE BHARAT")) return "VB";
        if (s.contains("NAMO BHARAT")) return "NB";
        if (s.contains("RAJDHANI")) return "RAJ";
        if (s.contains("SHATABDI")) return "SHT";
        if (s.contains("DURONTO")) return "DUR";
        if (s.contains("TEJAS")) return "TEJ";
        if (s.contains("HUMSAFAR")) return "HUM";
        if (s.contains("GARIB RATH")) return "GAR";
        if (s.contains("AMRIT BHARAT")) return "AMR";
        if (s.contains("MMTS")) return "MMTS";
        if (s.contains("SUBURBAN") || s.contains("LOCAL")) return "SUB";
        if (s.matches(".*\\bMEMU\\b.*")) return "MEMU";
        if (s.matches(".*\\bDEMU\\b.*")) return "DEMU";
        if (s.matches(".*\\bEMU\\b.*")) return "EMU";
        if (s.contains("SUPERFAST") || s.matches(".*\\bSF\\b.*")) return "SUF";
        if (s.contains("PASSENGER")) return "PAS";
        if (s.contains("SPECIAL")) return "SPL";
        return "MEX";
    }

    private static void recordObservedPlatform(Map<String, Integer> map, String stationCode, String platform) {
        Integer n = StationPlatformCatalog.parsePlatformNumber(platform);
        if (n == null || stationCode == null || stationCode.isBlank()) return;
        map.merge(stationCode.trim().toUpperCase(), n, Math::max);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) return "UPCOMING";
        String u = status.trim().toUpperCase().replace('-', '_').replace(' ', '_');
        if (u.contains("CANCEL")) return "CANCELLED";
        if (u.contains("DEPART") || u.contains("PASSED")) return "DEPARTED";
        if (u.contains("AT_STATION")) return "AT_STATION";
        if (u.contains("ARRIV")) return "ARRIVED";
        return u;
    }

    private static String formatLocalTime(LocalTime t) {
        if (t == null) return null;
        String s = t.toString();
        return s.length() >= 5 ? s.substring(0, 5) : s;
    }

    private static String cleanPlatform(String pf) {
        if (pf == null || pf.isBlank() || pf.equalsIgnoreCase("null")) return null;
        return pf.trim();
    }

    private static String stationLabel(RouteStationDto s) {
        return s.stationName() != null && !s.stationName().isBlank() ? s.stationName().toUpperCase() : norm(s.stationCode());
    }

    private static List<RouteStationDto> trimCancelledStops(List<RouteStationDto> originalStops, TrainLiveStatusDto ownLive) {
        if (originalStops == null || originalStops.size() < 2 || ownLive == null
                || ownLive.skippedStations() == null || ownLive.skippedStations().isEmpty()) {
            return originalStops;
        }
        Set<String> skipped = new HashSet<>();
        for (String code : ownLive.skippedStations()) {
            if (code != null && !code.isBlank()) skipped.add(norm(code));
        }
        if (skipped.isEmpty()) return originalStops;
        List<RouteStationDto> active = new ArrayList<>(originalStops.size());
        for (RouteStationDto s : originalStops) {
            if (!skipped.contains(norm(s.stationCode()))) {
                active.add(s);
            }
        }
        return active.size() >= 2 ? active : originalStops;
    }

    private static boolean isOwnTrainNotStartedOrFuture(
            TrainLiveStatusDto ownLive,
            List<RouteStationDto> activeStops,
            String requestedJourneyDate,
            LocalDate todayIst,
            LocalTime nowIst
    ) {
        if (activeStops == null || activeStops.isEmpty()) return false;
        String dateRaw = firstNonBlank(
                ownLive != null ? ownLive.startDate() : null,
                requestedJourneyDate
        );
        LocalDate startDate = null;
        if (dateRaw != null && dateRaw.length() >= 10) {
            try { startDate = LocalDate.parse(dateRaw.substring(0, 10)); } catch (Exception ignored) {}
        }
        if (startDate != null && startDate.isAfter(todayIst)) {
            return true;
        }
        if (ownLive == null) return false;

        // Check whether any active stop has confirmed departure/arrival yet
        boolean anyConfirmed = false;
        if (ownLive.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
                String st = normalizeStatus(ls.status());
                if ("DEPARTED".equals(st) || "AT_STATION".equals(st) || "ARRIVED".equals(st)) {
                    if (!Boolean.TRUE.equals(ls.isPredicted())) {
                        anyConfirmed = true;
                        break;
                    }
                }
            }
        }
        if (anyConfirmed) return false;

        String normRun = ownLive.runStatus() != null
                ? ownLive.runStatus().trim().toUpperCase().replace('-', '_').replace(' ', '_')
                : "";
        if ("NOT_STARTED".equals(normRun) || "YET_TO_START".equals(normRun) || "SCHEDULED".equals(normRun)) {
            // Allow corridor view within 15 min of departure so boarding passengers see live platform traffic
            return isFirstDepartureMoreThan15mAway(ownLive, activeStops.get(0), startDate, todayIst, nowIst, true);
        }
        return isFirstDepartureMoreThan15mAway(ownLive, activeStops.get(0), startDate, todayIst, nowIst, false);
    }

    private static boolean isFirstDepartureMoreThan15mAway(
            TrainLiveStatusDto ownLive,
            RouteStationDto firstActiveStop,
            LocalDate startDate,
            LocalDate todayIst,
            LocalTime nowIst,
            boolean defaultIfUnknown
    ) {
        String firstCode = norm(firstActiveStop.stationCode());
        String expDepStr = null;
        String schDepStr = null;
        if (ownLive.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
                if (norm(ls.stationCode()).equals(firstCode)) {
                    expDepStr = firstNonBlank(ls.expectedDeparture(), ls.expectedArrival());
                    schDepStr = firstNonBlank(ls.scheduledDeparture(), ls.scheduledArrival());
                    break;
                }
            }
        }
        String depStr = firstNonBlank(expDepStr, schDepStr,
                formatLocalTime(firstActiveStop.departureTime()), formatLocalTime(firstActiveStop.arrivalTime()));
        Integer depMin = parseClockMinutes(depStr);
        if (depMin == null) return defaultIfUnknown;

        LocalDate effDate;
        int dayOffset = firstActiveStop.departureDay() != null && firstActiveStop.departureDay() > 1
                ? firstActiveStop.departureDay() - 1
                : 0;
        if (startDate != null) {
            effDate = startDate;
        } else {
            effDate = todayIst;
            // If no startDate is provided and stop was late-night right before midnight rollover,
            // anchor to yesterday instead of falsely claiming departure is ~24h in the future.
            int nowMinOnly = nowIst.getHour() * 60 + nowIst.getMinute();
            if ((depMin - nowMinOnly) > 720) {
                effDate = todayIst.minusDays(1);
            } else if ((nowMinOnly - depMin) > 720) {
                effDate = todayIst.plusDays(1);
            }
            dayOffset = 0;
        }
        LocalDate depDate = effDate.plusDays(dayOffset);
        // Handle overnight reschedule past midnight (e.g., scheduled 23:50, expected 02:50 -> next calendar day)
        Integer schMin = parseClockMinutes(firstNonBlank(schDepStr,
                formatLocalTime(firstActiveStop.departureTime()), formatLocalTime(firstActiveStop.arrivalTime())));
        if (expDepStr != null && schMin != null && depMin < schMin && (schMin - depMin) > 360) {
            depDate = depDate.plusDays(1);
        }
        java.time.LocalDateTime depDt = depDate.atTime(depMin / 60, depMin % 60);
        java.time.LocalDateTime nowDt = todayIst.atTime(nowIst);
        return java.time.Duration.between(nowDt, depDt).toMinutes() > 15;
    }

    private static boolean isOwnTrainCurrentlyDiverted(TrainLiveStatusDto ownLive, List<RouteStationDto> activeStops) {
        if (ownLive == null || !Boolean.TRUE.equals(ownLive.isDiverted()) || activeStops == null || activeStops.isEmpty()) {
            return false;
        }
        String curr = norm(ownLive.currentStationCode());
        if (curr.isEmpty() || curr.equals("-")) return false;
        for (RouteStationDto s : activeStops) {
            if (norm(s.stationCode()).equals(curr)) return false;
        }
        return true;
    }

    private static boolean isOwnTrainCompletedOrCancelled(TrainLiveStatusDto ownLive, List<RouteStationDto> allStops) {
        if (ownLive == null) return false;
        String runUpper = ownLive.runStatus() != null ? ownLive.runStatus().trim().toUpperCase() : "";
        if (Boolean.TRUE.equals(ownLive.isCancelled()) || (runUpper.contains("CANCEL") && !runUpper.contains("PARTIAL"))) {
            return true;
        }
        String normRun = runUpper.replace('-', '_').replace(' ', '_');
        if (normRun.equals("COMPLETED") || normRun.equals("REACHED") || normRun.equals("REACHED_DESTINATION")
                || normRun.equals("TERMINATED") || normRun.equals("FINISHED")) {
            return true;
        }
        if (allStops != null && allStops.size() >= 2 && ownLive.stations() != null && !ownLive.stations().isEmpty()) {
            String destCode = norm(allStops.get(allStops.size() - 1).stationCode());
            if (!destCode.isEmpty()) {
                for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
                    String stNorm = normalizeStatus(ls.status());
                    if (norm(ls.stationCode()).equals(destCode)
                            && !"UPCOMING".equals(stNorm)
                            && !"SCHEDULED".equals(stNorm)
                            && !Boolean.TRUE.equals(ls.isPredicted())
                            && ls.actualArrival() != null && !ls.actualArrival().isBlank()
                            && !ls.actualArrival().equals("-")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String normalizeTrainName(String name) {
        if (name == null) return null;
        return name.trim().replaceFirst("(?i)^da-gama\\b", "Vasco-da-Gama");
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toUpperCase();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static LocalTime firstNonNull(LocalTime... values) {
        for (LocalTime v : values) {
            if (v != null) return v;
        }
        return null;
    }
}
