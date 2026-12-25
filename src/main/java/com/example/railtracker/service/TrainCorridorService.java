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
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quota-safe Corridor & Crossing Schematic Service (RailJournal "Near"-style view).
 * Strategy:
 *   1. Reads corridor route stops & overlapping trains purely from PostgreSQL in ONE batch JOIN FETCH (0 API calls).
 *   2. Peeks existing 2-minute `train:live` cache entries for exact live positions of nearby trains (0 API calls).
 *   3. Fetches at most ONE cached 5-minute live board for the corridor's focal hub (<= 1 RailRadar call).
 *   4. Computes exact direction (`AHEAD`/`BEHIND`/`CROSSING`/`CROSSED`) from sequence ordering on shared stops.
 *   5. Expands station platform counts from verified major-station counts + real observed assigned platforms (never guesses).
 */
@Service
public class TrainCorridorService {

    private static final Logger logger = LoggerFactory.getLogger(TrainCorridorService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final long HUB_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final long ERROR_COOLDOWN_MS = 60 * 1000L;
    private static final int MAX_CORRIDOR_TRAINS = 12;
    private static final int HUB_LOOKBACK_MINS = 35;
    private static final int HUB_LOOKAHEAD_MINS = 75;
    private static final int SCHEDULE_LOOKBACK_MINS = 45;
    private static final int SCHEDULE_LOOKAHEAD_MINS = 90;

    private final TrainService trainService;
    private final StationService stationService;
    private final TrainStationRepository trainStationRepository;
    private final CacheManager cacheManager;
    private final CorridorTrackService corridorTrackService;
    private final StationRepository stationRepository;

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
        String trainNumber = rawTrainNumber != null ? rawTrainNumber.trim().toUpperCase() : "";
        int radius = Math.max(2, Math.min(6, requestedRadius));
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

        // 2. Pick center station index around our train's current position
        String centerCode = resolveCenterStationCode(requestedCenterStation, ownLive, allStops, routeIdxByCode);
        int centerIdx = routeIdxByCode.getOrDefault(centerCode, 0);
        int startIdx = Math.max(0, centerIdx - radius);
        int endIdx = Math.min(allStops.size() - 1, centerIdx + radius);

        List<RouteStationDto> windowStops = allStops.subList(startIdx, endIdx + 1);
        int currentLocalIdx = centerIdx - startIdx;
        List<String> windowCodes = new ArrayList<>(windowStops.size());
        Map<String, Integer> windowIdxByCode = new LinkedHashMap<>();
        for (int i = 0; i < windowStops.size(); i++) {
            String c = norm(windowStops.get(i).stationCode());
            windowCodes.add(c);
            windowIdxByCode.putIfAbsent(c, i);
        }

        Map<String, TrainLiveStatusDto.StationStatusDto> ownLiveByCode = new HashMap<>();
        if (ownLive != null && ownLive.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : ownLive.stations()) {
                String c = norm(ls.stationCode());
                if (!c.isEmpty()) ownLiveByCode.putIfAbsent(c, ls);
            }
        }

        // 3. Batch-query ALL trains touching ANY station in our corridor window (single SQL JOIN FETCH, 0 N+1)
        List<TrainStation> corridorRows = windowCodes.isEmpty()
                ? List.of()
                : trainStationRepository.findByStationCodesWithDetails(windowCodes);

        Map<String, List<TrainStation>> rowsByTrain = new LinkedHashMap<>();
        Map<String, String> dbCategoryByCode = new HashMap<>();
        for (TrainStation ts : corridorRows) {
            if (ts == null || ts.getTrain() == null || ts.getStation() == null) continue;
            String tNum = norm(ts.getTrain().getTrainNumber());
            String sCode = norm(ts.getStation().getStationCode());
            if (tNum.isEmpty() || sCode.isEmpty()) continue;
            if (ts.getStation().getNewCategory() != null) {
                dbCategoryByCode.putIfAbsent(sCode, ts.getStation().getNewCategory());
            }
            rowsByTrain.computeIfAbsent(tNum, k -> new ArrayList<>()).add(ts);
        }

        // 4. Pick single focal hub in corridor (highest NSG tier, tie-break closest to current stop)
        String focalHubCode = chooseFocalHub(windowStops, dbCategoryByCode, currentLocalIdx);
        String focalHubName = focalHubCode;
        for (RouteStationDto s : windowStops) {
            if (norm(s.stationCode()).equals(focalHubCode) && s.stationName() != null) {
                focalHubName = s.stationName();
                break;
            }
        }

        // 5. Fetch at most ONE 5-minute cached live station board for the focal hub
        CachedHubBoard previousHub = hubCache.get(focalHubCode);
        boolean hubCacheHit = previousHub != null && !previousHub.isExpired();
        long fetchedAt = System.currentTimeMillis();
        List<StationBoardTrainDto> hubTrains;
        if (hubCacheHit) {
            hubTrains = previousHub.trains;
            fetchedAt = previousHub.fetchedAtMs;
        } else {
            try {
                logger.info("[TrainCorridor] Fetching single live board for focal hub {} (corridor of {})", focalHubCode, trainNumber);
                List<StationBoardTrainDto> liveList = stationService.getStationLiveBoard(focalHubCode, 2, "ALL");
                hubTrains = liveList != null ? liveList : List.of();
                putBoundedHubCache(focalHubCode, new CachedHubBoard(hubTrains, fetchedAt, false));
            } catch (Exception e) {
                logger.warn("[TrainCorridor] Hub board failed for {}: {}", focalHubCode, e.getMessage());
                hubTrains = previousHub != null ? previousHub.trains : List.of();
                putBoundedHubCache(focalHubCode, new CachedHubBoard(hubTrains, fetchedAt, true));
            }
        }

        Map<String, StationBoardTrainDto> hubRowByTrain = new HashMap<>();
        Map<String, Integer> maxObservedPlatformByCode = new HashMap<>();
        for (StationBoardTrainDto ht : hubTrains) {
            if (ht == null || ht.trainNumber() == null) continue;
            hubRowByTrain.putIfAbsent(norm(ht.trainNumber()), ht);
            recordObservedPlatform(maxObservedPlatformByCode, focalHubCode, ht.platform());
        }
        // Also observe real assigned platforms from our own train's live status AND any warm nearby train:live entries (0 API calls)
        for (String sCode : windowCodes) {
            TrainLiveStatusDto.StationStatusDto ls = ownLiveByCode.get(sCode);
            if (ls != null) recordObservedPlatform(maxObservedPlatformByCode, sCode, ls.platform());
        }
        Set<String> warmScanNums = new LinkedHashSet<>(rowsByTrain.keySet());
        warmScanNums.addAll(hubRowByTrain.keySet());
        warmScanNums.remove(trainNumber);
        Map<String, TrainLiveStatusDto> warmLiveByTrain = new HashMap<>();
        for (String candNum : warmScanNums) {
            TrainLiveStatusDto warm = peekLiveCache(candNum, null, todayIst);
            if (warm == null) continue;
            warmLiveByTrain.put(candNum, warm);
            if (warm.stations() != null) {
                for (TrainLiveStatusDto.StationStatusDto ls : warm.stations()) {
                    String c = norm(ls.stationCode());
                    if (windowIdxByCode.containsKey(c)) {
                        recordObservedPlatform(maxObservedPlatformByCode, c, ls.platform());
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

        // 1 batch Station lookup for geographic direction vectors when a HUB_LIVE train only shares 1 corridor stop
        Map<String, double[]> coordByCode = loadCandidateEndpointCoords(hubRowByTrain.values(), windowStops);
        double[] winVec = computeWindowDirectionVector(windowStops);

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
                    allStops.get(0).stationCode(), allStops.get(allStops.size() - 1).stationCode(),
                    coordByCode, winVec);

            // Must have either warm live cache, focal hub live row, or >=2 shared corridor stops running now
            if (cachedLive == null && hubRow == null && sharedStops.size() < 2) continue;

            CorridorTrainDto built = buildNearbyTrainDto(
                    candNum, sharedStops, hubRow, cachedLive, dirSign, ownPos,
                    windowStops, windowIdxByCode, focalHubCode, todayIst, nowMin
            );
            if (built == null) continue;

            boolean isOnCorridor = isTrainOnCorridor(sharedStops, cachedLive, windowIdxByCode);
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

        // Balanced corridor-first selection: never let perpendicular MMTS locals at 1 mega-hub
        // crowd out trains actually running ahead/behind along our corridor!
        List<CorridorTrainDto> chosen = new ArrayList<>(MAX_CORRIDOR_TRAINS);
        appendUpTo(chosen, liveCacheOnCorridor, MAX_CORRIDOR_TRAINS);
        appendUpTo(chosen, hubLiveOnCorridor, MAX_CORRIDOR_TRAINS);
        appendUpTo(chosen, liveCacheHubOnly, MAX_CORRIDOR_TRAINS);

        int reservedForHubOnly = Math.min(3, hubLiveHubOnly.size());
        int schedCap = Math.max(chosen.size(), MAX_CORRIDOR_TRAINS - reservedForHubOnly);
        appendUpTo(chosen, schedBalanced, schedCap);
        appendUpTo(chosen, hubLiveHubOnly, MAX_CORRIDOR_TRAINS);
        // If hub-only didn't fill the remaining slots, top up with more corridor schedule trains
        appendUpTo(chosen, schedBalanced, MAX_CORRIDOR_TRAINS);

        resultTrains.addAll(chosen);

        // 8. Resolve India-wide real block-section track counts (OSM permanently cached in DB) + live-evidence floor
        List<TrainCorridorDto.CorridorSegmentDto> segments = resolveCorridorSegments(windowStops, resultTrains);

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
                segments
        );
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
            LivePlacement place = locateLiveTrainInWindow(cachedLive, windowStops, windowIdxByCode, dirSign);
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

        // Priority 2: focal hub 5-min cached live board row
        if (hubRow != null) {
            Integer hubLocalIdx = windowIdxByCode.get(focalHubCode);
            if (hubLocalIdx == null) return null;
            String normStatus = normalizeStatus(hubRow.currentStatus());
            if ("CANCELLED".equals(normStatus)) return null;

            String candSrc = norm(hubRow.sourceStation());
            String candDst = norm(hubRow.destinationStation());
            boolean startsAtHub = !candSrc.isEmpty() && candSrc.equals(focalHubCode);
            boolean endsAtHub = !candDst.isEmpty() && candDst.equals(focalHubCode);

            // Confirm whether this train actually shares an adjacent stop along our corridor before using "PREV – HUB"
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
            // Shift scheduled time by reported delay when no actual stamp exists so a delayed train
            // still waiting at the hub (e.g. 22692 delayed 1h 24m) is NEVER mislabeled DEPARTED.
            LocalTime tRef = tActual != null
                    ? tActual
                    : (tSched != null && hubDelayMin != 0 ? tSched.plusMinutes(hubDelayMin) : tSched);
            String tLabel = formatLocalTime(tRef);
            int refMin = tRef != null ? (tRef.getHour() * 60 + tRef.getMinute()) : nowMin;
            int signedDiffMin = refMin - nowMin;
            if (signedDiffMin < -720) signedDiffMin += 1440;
            if (signedDiffMin > 720) signedDiffMin -= 1440;

            // Strict near-now horizon on HUB_LIVE (RailRadar /live omits hours= cap, so 10:40 PM / 3:50 AM / 8:40 AM
            // trains can appear on a hub board hours early even though they are hundreds of km away!).
            boolean currentlyAtHub = "AT_STATION".equals(normStatus) || "ARRIVED".equals(normStatus);
            if (!currentlyAtHub && tRef != null) {
                if ("DEPARTED".equals(normStatus)) {
                    if (signedDiffMin < -HUB_LOOKBACK_MINS) return null;
                } else if (signedDiffMin < -HUB_LOOKBACK_MINS || signedDiffMin > HUB_LOOKAHEAD_MINS) {
                    return null;
                }
            }

            double offset = 0.0;
            String nextCode = null;
            String locLabel;
            String hubName = stationLabel(windowStops.get(hubLocalIdx));
            if (startsAtHub && !"DEPARTED".equals(normStatus)) {
                offset = 0.0;
                locLabel = "Starting at " + hubName;
            } else if (endsAtHub && ("AT_STATION".equals(normStatus) || "ARRIVED".equals(normStatus) || "DEPARTED".equals(normStatus))) {
                offset = 0.0;
                locLabel = "Terminating at " + hubName;
            } else if ("DEPARTED".equals(normStatus) || (tActual != null && signedDiffMin < -8 && "UPCOMING".equals(normStatus))) {
                normStatus = "DEPARTED";
                int minsAgo = Math.max(2, -signedDiffMin);
                double spread = Math.min(0.62, Math.max(0.14, minsAgo / 45.0));
                int nextIdx = hubLocalIdx + dirSign;
                boolean touchesNext = nextIdx >= 0 && nextIdx < windowStops.size()
                        && confirmedStops.contains(norm(windowStops.get(nextIdx).stationCode()));
                if (touchesNext) {
                    offset = dirSign * spread;
                    nextCode = norm(windowStops.get(nextIdx).stationCode());
                    locLabel = hubName + " – " + stationLabel(windowStops.get(nextIdx));
                } else {
                    offset = dirSign * Math.min(0.45, spread);
                    locLabel = "Departed " + hubName;
                }
            } else if ("AT_STATION".equals(normStatus) || "ARRIVED".equals(normStatus)) {
                offset = 0.0;
                locLabel = "At " + hubName;
            } else {
                int minsUntil = Math.max(4, signedDiffMin);
                double spread = Math.min(0.75, Math.max(0.10, minsUntil / 120.0));
                int prevIdx = hubLocalIdx - dirSign;
                boolean touchesPrev = prevIdx >= 0 && prevIdx < windowStops.size()
                        && confirmedStops.contains(norm(windowStops.get(prevIdx).stationCode()));
                if (touchesPrev) {
                    offset = -dirSign * spread;
                    nextCode = focalHubCode;
                    locLabel = stationLabel(windowStops.get(prevIdx)) + " – " + hubName;
                } else {
                    offset = -dirSign * Math.min(0.55, spread);
                    locLabel = (tLabel != null ? "Exp " + format12hLabel(tRef) + " • " : "Approaching ") + hubName;
                }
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

        // Priority 3: PostgreSQL scheduled timetable estimate (only if running today & within [-45m .. +90m])
        if (trainEntity == null || sharedStops.isEmpty()) return null;
        TrainStation bestStop = null;
        int bestAbsDiff = Integer.MAX_VALUE;
        int bestSignedDiff = 0;
        for (TrainStation ts : sharedStops) {
            LocalTime ref = ts.getArrivalTime() != null ? ts.getArrivalTime() : ts.getDepartureTime();
            if (ref == null) continue;
            int dayOffset = ts.getArrivalDay() != null && ts.getArrivalDay() > 0 ? ts.getArrivalDay() : 1;

            int rawDiff = (ref.getHour() * 60 + ref.getMinute()) - nowMin;
            int diff = rawDiff;
            LocalDate boardingDate = todayIst;
            if (rawDiff < -720) {
                diff = rawDiff + 1440;
                boardingDate = todayIst.plusDays(1);
            } else if (rawDiff > 720) {
                diff = rawDiff - 1440;
                boardingDate = todayIst.minusDays(1);
            }
            if (!runsForBoardingDate(trainEntity.getRunningDays(), boardingDate, dayOffset)) continue;

            if (diff >= -SCHEDULE_LOOKBACK_MINS && diff <= SCHEDULE_LOOKAHEAD_MINS) {
                int abs = Math.abs(diff);
                if (abs < bestAbsDiff) {
                    bestAbsDiff = abs;
                    bestSignedDiff = diff;
                    bestStop = ts;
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
        LocalTime ref = bestStop.getArrivalTime() != null ? bestStop.getArrivalTime() : bestStop.getDepartureTime();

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
            int dirSign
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
                    || (ls.actualArrival() != null && !ls.actualArrival().isBlank())
                    || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank());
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
        // Train already moved past our corridor window — do not pin it at the exit station!
        if (latestConfirmedWindowIdx < 0 || latestLs == null || latestConfirmedGlobalIdx > latestWindowGlobalIdx) {
            return null;
        }
        // Also guard if live.currentStationCode points outside our window
        if (live.currentStationCode() != null && !live.currentStationCode().isBlank()
                && !live.currentStationCode().equals("-")
                && !windowIdxByCode.containsKey(norm(live.currentStationCode()))) {
            return null;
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
                pos = latestConfirmedWindowIdx + dirSign * 0.45;
                nextCode = norm(windowStops.get(nextIdx).stationCode());
                locLabel = sName + " – " + stationLabel(windowStops.get(nextIdx));
            } else {
                locLabel = "last@" + sName;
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
            if (firstW != null && lastW != null && !firstW.equals(lastW)) {
                return lastW > firstW ? +1 : -1;
            }
        }
        if (cachedLive != null && cachedLive.stations() != null && cachedLive.stations().size() >= 2) {
            Integer firstW = null, lastW = null;
            for (TrainLiveStatusDto.StationStatusDto ls : cachedLive.stations()) {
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

    private static double[] computeWindowDirectionVector(List<RouteStationDto> windowStops) {
        if (windowStops == null || windowStops.size() < 2) return null;
        RouteStationDto a = windowStops.get(0);
        RouteStationDto b = windowStops.get(windowStops.size() - 1);
        if (a.latitude() == null || a.longitude() == null || b.latitude() == null || b.longitude() == null) return null;
        if ((a.latitude() == 0.0 && a.longitude() == 0.0) || (b.latitude() == 0.0 && b.longitude() == 0.0)) return null;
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
                    || (ls.actualArrival() != null && !ls.actualArrival().isBlank())
                    || (ls.actualDeparture() != null && !ls.actualDeparture().isBlank());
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
        Integer depMin = parseClockMinutes(firstNonBlank(currentLs.actualDeparture(), currentLs.expectedDeparture(),
                formatLocalTime(currentStop.departureTime()), formatLocalTime(currentStop.arrivalTime())));
        String nextCode = norm(nextStop.stationCode());
        String nextArrStr = null;
        for (TrainLiveStatusDto.StationStatusDto ls : allLiveStops) {
            if (norm(ls.stationCode()).equals(nextCode)) {
                nextArrStr = firstNonBlank(ls.expectedArrival(), ls.actualArrival(),
                        formatLocalTime(nextStop.arrivalTime()), formatLocalTime(nextStop.departureTime()));
                break;
            }
        }
        if (nextArrStr == null) {
            nextArrStr = firstNonBlank(formatLocalTime(nextStop.arrivalTime()), formatLocalTime(nextStop.departureTime()));
        }
        Integer arrMin = parseClockMinutes(nextArrStr);
        if (depMin == null || arrMin == null) return 0.35;

        int span = arrMin - depMin;
        if (span < 0) span += 1440;
        if (span <= 0 || span > 720) return 0.35;

        // Guard against impossible speed (> 130 km/h) when crossing midnight without date metadata
        if (currentStop.distance() != null && nextStop.distance() != null) {
            double segKm = nextStop.distance() - currentStop.distance();
            if (segKm > 0 && (segKm / (span / 60.0)) > 130.0) return 0.35;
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

    private String chooseFocalHub(
            List<RouteStationDto> windowStops,
            Map<String, String> dbCategoryByCode,
            int currentLocalIdx
    ) {
        String bestCode = norm(windowStops.get(currentLocalIdx).stationCode());
        int bestScore = Integer.MAX_VALUE;
        for (int i = 0; i < windowStops.size(); i++) {
            String code = norm(windowStops.get(i).stationCode());
            int tier = hubTierRank(dbCategoryByCode.get(code));
            int dist = Math.abs(i - currentLocalIdx);
            int score = tier * 10 + dist;
            if (score < bestScore) {
                bestScore = score;
                bestCode = code;
            }
        }
        return bestCode;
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
            // Check today + multi-day origin dates (yesterday / 2 days ago) so rakes like 22692 are hit (0 API calls)
            for (int d = 0; d <= 2; d++) {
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
