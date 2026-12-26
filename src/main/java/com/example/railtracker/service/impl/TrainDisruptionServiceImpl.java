package com.example.railtracker.service.impl;

import com.example.railtracker.client.RailRadarClient;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainExceptionSummaryDTO;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainDisruptionRecord;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainDisruptionRecordRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.TrainDisruptionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class TrainDisruptionServiceImpl implements TrainDisruptionService {

    private static final Logger logger = LoggerFactory.getLogger(TrainDisruptionServiceImpl.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final long DB_FRESHNESS_HOURS = 2L;
    private static final long CARRIED_FORWARD_MAX_AGE_HOURS = 36L;
    private static final long EXCEPTIONS_FAST_CACHE_TTL_MS = 3 * 60 * 1000L;
    private static final long DATES_FAST_CACHE_TTL_MS = 15 * 60 * 1000L;
    private static final int MAX_EXCEPTIONS_CACHE_KEYS = 16;

    private record CachedExceptionsList(List<TrainExceptionDTO> items, long loadedAtMs) {
        boolean isFresh(long ttlMs) {
            return (System.currentTimeMillis() - loadedAtMs) < ttlMs;
        }
    }

    private record CachedDatesList(List<String> dates, long loadedAtMs) {
        boolean isFresh() {
            return (System.currentTimeMillis() - loadedAtMs) < DATES_FAST_CACHE_TTL_MS;
        }
    }

    private final Map<String, CachedExceptionsList> exceptionsFastCache = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile CachedDatesList datesFastCache;
    private volatile long lastMutationMs = 0L;
    private static final Pattern DIVERSION_SPAN_PATTERN = Pattern.compile(
            "(?:between|from)\\s*:?\\s*([^(|;]+?(?:\\([A-Z0-9]{1,6}\\))?)\\s+(?:to|-|and)\\s+([^(|;]+?(?:\\([A-Z0-9]{1,6}\\))?)(?:\\s+via|\\s*$|\\.|,|\\]|\\|)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern STATION_CODE_PARENS_PATTERN = Pattern.compile("\\(([A-Z0-9]{1,6})\\)", Pattern.CASE_INSENSITIVE);

    private static final double MAX_CABIN_SNAP_KM = 100.0;

    private final RailRadarClient railRadarClient;
    private final TrainRepository trainRepository;
    private final TrainDisruptionRecordRepository recordRepository;
    private final TrainStationRepository trainStationRepository;
    private final StationRepository stationRepository;
    private final ObjectMapper objectMapper;

    @Value("${app.railradar.disruption-sync.enabled:true}")
    private boolean disruptionSyncEnabled = true;

    @Autowired(required = false)
    private org.springframework.cache.CacheManager cacheManager;

    public TrainDisruptionServiceImpl(RailRadarClient railRadarClient, TrainRepository trainRepository) {
        this(railRadarClient, trainRepository, null, null, null);
    }

    public TrainDisruptionServiceImpl(
            RailRadarClient railRadarClient,
            TrainRepository trainRepository,
            TrainDisruptionRecordRepository recordRepository) {
        this(railRadarClient, trainRepository, recordRepository, null, null);
    }

    public TrainDisruptionServiceImpl(
            RailRadarClient railRadarClient,
            TrainRepository trainRepository,
            TrainDisruptionRecordRepository recordRepository,
            TrainStationRepository trainStationRepository) {
        this(railRadarClient, trainRepository, recordRepository, trainStationRepository, null);
    }

    @Autowired
    public TrainDisruptionServiceImpl(
            RailRadarClient railRadarClient,
            TrainRepository trainRepository,
            @Autowired(required = false) TrainDisruptionRecordRepository recordRepository,
            @Autowired(required = false) TrainStationRepository trainStationRepository,
            @Autowired(required = false) StationRepository stationRepository) {
        this.railRadarClient = railRadarClient;
        this.trainRepository = trainRepository;
        this.recordRepository = recordRepository;
        this.trainStationRepository = trainStationRepository;
        this.stationRepository = stationRepository;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * Daily 24h automated disruption snapshot job (persisted by date into PostgreSQL).
     * Checks Postgres freshness first so restarts do not waste API quota.
     */
    @Scheduled(fixedRate = 24 * 60 * 60 * 1000L, initialDelay = 20_000L)
    public void scheduledDailyDisruptionSync() {
        if (!disruptionSyncEnabled || recordRepository == null) {
            return;
        }
        String todayIst = LocalDate.now(IST_ZONE).toString();
        try {
            if (isDbSnapshotFresh(todayIst)) {
                logger.debug("Skipping scheduled disruption sync; PostgreSQL already holds a fresh snapshot for {}", todayIst);
                return;
            }
            logger.info("Running scheduled disruption sync into PostgreSQL for {}", todayIst);
            getExceptions("ALL", todayIst, true);
        } catch (Exception e) {
            logger.warn("Scheduled disruption sync skipped due to error: {}", e.getMessage());
        }
    }

    @Override
    @Cacheable(value = "train:exceptions", key = "#type != null && !#type.equalsIgnoreCase('ALL') ? #type : 'ALL'", sync = true)
    public List<TrainExceptionDTO> getExceptions(String type) {
        return getExceptions(type, null, false);
    }

    @Override
    public List<TrainExceptionDTO> getExceptions(String type, String date, boolean forceRefresh) {
        String todayIst = LocalDate.now(IST_ZONE).toString();
        boolean isActiveTodayMode = (date == null || date.isBlank());
        String targetDate = normalizeDateOrDefault(date, todayIst);
        logger.debug("Retrieving train exceptions type={} targetDate={} activeToday={} forceRefresh={}", type, targetDate, isActiveTodayMode, forceRefresh);

        String fastKey = isActiveTodayMode ? ("ACTIVE::" + todayIst) : targetDate;
        if (!forceRefresh) {
            CachedExceptionsList hit = exceptionsFastCache.get(fastKey);
            if (hit != null && hit.isFresh(EXCEPTIONS_FAST_CACHE_TTL_MS)) {
                return filterByType(hit.items(), type);
            }
        }

        // 1. "Today (All Active Now)" (no specific date filter) -> return ALL trains from today's latest sync batch
        //    including multi-day trains that started yesterday or 2 days ago and are still running/disrupted today.
        if (!forceRefresh && isActiveTodayMode && recordRepository != null) {
            List<TrainExceptionDTO> latestBatch = loadFreshLatestSyncBatch();
            if (!latestBatch.isEmpty()) {
                putFastExceptionsCache(fastKey, latestBatch);
                return filterByType(latestBatch, type);
            }
        }

        // 2. Specific historical / past date -> read directly from PostgreSQL (0 RailRadar API calls)
        if (!forceRefresh && !isActiveTodayMode && !targetDate.equals(todayIst) && recordRepository != null) {
            List<TrainExceptionDTO> storedPast = loadFromDbByDate(targetDate);
            putFastExceptionsCache(fastKey, storedPast);
            return filterByType(storedPast, type);
        }

        // 3. Explicit today date (e.g. "2026-12-14") -> serve warm PostgreSQL snapshot of trains starting on that date
        if (!forceRefresh && !isActiveTodayMode && recordRepository != null && isDbSnapshotFresh(targetDate)) {
            List<TrainExceptionDTO> freshDbList = loadFromDbByDate(targetDate);
            if (!freshDbList.isEmpty()) {
                putFastExceptionsCache(fastKey, freshDbList);
                return filterByType(freshDbList, type);
            }
        }

        // 4. Fetch live exceptions from RailRadar, persist to PostgreSQL by date, fallback cleanly to Postgres on 429/errors
        List<TrainExceptionDTO> rawList;
        try {
            rawList = railRadarClient.getTrainExceptions(null);
        } catch (Exception upstreamErr) {
            logger.warn("RailRadar /trains/exceptions failed ({}). Falling back to PostgreSQL archive.", upstreamErr.getMessage());
            List<TrainExceptionDTO> dbFallback = isActiveTodayMode ? loadLatestSyncBatchOrFallback(targetDate) : loadFromDbDateOrLatest(targetDate);
            return filterByType(dbFallback, type);
        }

        if (rawList == null || rawList.isEmpty()) {
            List<TrainExceptionDTO> dbFallback = isActiveTodayMode ? loadLatestSyncBatchOrFallback(targetDate) : loadFromDbByDate(targetDate);
            return filterByType(dbFallback, type);
        }

        java.util.Set<String> trainNumbers = new java.util.HashSet<>();
        for (TrainExceptionDTO dto : rawList) {
            if (dto.trainNumber() != null && !dto.trainNumber().isBlank()) {
                trainNumbers.add(dto.trainNumber().trim());
            }
        }
        java.util.Map<String, Train> existingByNum = new java.util.HashMap<>();
        if (!trainNumbers.isEmpty()) {
            try {
                for (Train tr : trainRepository.findByTrainNumberIn(trainNumbers)) {
                    if (tr != null && tr.getTrainNumber() != null) {
                        existingByNum.put(tr.getTrainNumber().trim(), tr);
                    }
                }
            } catch (Exception e) {
                logger.warn("Batch disruption train lookup failed: {}", e.getMessage());
            }
        }

        List<DiversionRequest> diversionRequests = new ArrayList<>();
        for (TrainExceptionDTO dto : rawList) {
            if (dto != null && dto.trainNumber() != null && !dto.trainNumber().isBlank()) {
                extractDiversionRequest(dto.trainNumber().trim(), dto.primaryType(), dto.status(), dto.message(), dto.exceptions(), dto.skippedStations())
                        .ifPresent(diversionRequests::add);
            }
        }
        DiversionBatchCache diversionBatch = preloadDiversionBatch(diversionRequests);

        List<Train> trainsToInsert = new ArrayList<>();
        java.util.Set<String> pendingInsertNums = new java.util.HashSet<>();
        List<TrainExceptionDTO> enrichedList = new ArrayList<>(rawList.size());
        for (TrainExceptionDTO dto : rawList) {
            if (dto.trainNumber() == null || dto.trainNumber().isBlank()) {
                enrichedList.add(dto);
                continue;
            }

            try {
                String normNum = dto.trainNumber().trim();
                Train existing = existingByNum.get(normNum);
                if (existing != null) {
                    String finalSrcCode = dto.sourceStationCode() != null && !dto.sourceStationCode().isBlank()
                            ? dto.sourceStationCode() : existing.getSourceStation();
                    String finalSrcName = dto.sourceStationName() != null && !dto.sourceStationName().isBlank()
                            ? dto.sourceStationName() : existing.getSourceStation();
                    String finalDstCode = dto.destinationStationCode() != null && !dto.destinationStationCode().isBlank()
                            ? dto.destinationStationCode() : existing.getDestinationStation();
                    String finalDstName = dto.destinationStationName() != null && !dto.destinationStationName().isBlank()
                            ? dto.destinationStationName() : existing.getDestinationStation();
                    String finalType = dto.trainType() != null && !dto.trainType().isBlank()
                            ? dto.trainType() : existing.getTrainType();
                    String finalDays = dto.runningDays() != null && !dto.runningDays().isBlank()
                            ? dto.runningDays() : existing.getRunningDays();
                    Integer finalDist = dto.distance() != null ? dto.distance() : existing.getDistance();
                    Integer finalDur = dto.duration() != null ? dto.duration() : existing.getDuration();

                    enrichedList.add(new TrainExceptionDTO(
                            dto.trainNumber(),
                            dto.trainName() != null && !dto.trainName().isBlank() ? dto.trainName() : existing.getTrainName(),
                            finalType,
                            dto.startDate(),
                            finalSrcCode,
                            finalSrcName,
                            finalDstCode,
                            finalDstName,
                            dto.status(),
                            dto.primaryType(),
                            dto.message(),
                            dto.exceptions(),
                            dto.lastUpdatedAt(),
                            finalDays,
                            finalDist,
                            finalDur,
                            resolveDivertedSkippedStations(normNum, dto.primaryType(), dto.status(), dto.message(), dto.exceptions(), dto.skippedStations(), diversionBatch)
                    ));
                } else {
                    String days = dto.runningDays() != null && !dto.runningDays().isBlank()
                            ? dto.runningDays() : "Mon,Tue,Wed,Thu,Fri,Sat,Sun";
                    String src = dto.sourceStationCode() != null && !dto.sourceStationCode().isBlank()
                            ? dto.sourceStationCode() : (dto.sourceStationName() != null ? dto.sourceStationName() : "-");
                    String dst = dto.destinationStationCode() != null && !dto.destinationStationCode().isBlank()
                            ? dto.destinationStationCode() : (dto.destinationStationName() != null ? dto.destinationStationName() : "-");
                    String typeStr = dto.trainType() != null && !dto.trainType().isBlank() ? dto.trainType() : "Express";

                    if (pendingInsertNums.add(normNum)) {
                        trainsToInsert.add(new Train(
                                normNum,
                                dto.trainName() != null && !dto.trainName().isBlank() ? dto.trainName() : "Train " + normNum,
                                typeStr,
                                "DISRUPTED",
                                src,
                                dst,
                                dto.distance() != null ? dto.distance() : 0,
                                dto.duration() != null ? dto.duration() : 0,
                                days
                        ));
                    }

                    enrichedList.add(new TrainExceptionDTO(
                            dto.trainNumber(),
                            dto.trainName(),
                            typeStr,
                            dto.startDate(),
                            src,
                            dto.sourceStationName() != null ? dto.sourceStationName() : src,
                            dst,
                            dto.destinationStationName() != null ? dto.destinationStationName() : dst,
                            dto.status(),
                            dto.primaryType(),
                            dto.message(),
                            dto.exceptions(),
                            dto.lastUpdatedAt(),
                            days,
                            dto.distance(),
                            dto.duration(),
                            resolveDivertedSkippedStations(normNum, dto.primaryType(), dto.status(), dto.message(), dto.exceptions(), dto.skippedStations(), diversionBatch)
                    ));
                }
            } catch (Exception e) {
                logger.warn("Failed to check or enrich disrupted train {}: {}", dto.trainNumber(), e.getMessage());
                enrichedList.add(dto);
            }
        }
        if (!trainsToInsert.isEmpty()) {
            try {
                trainRepository.saveAll(trainsToInsert);
                logger.info("Batch auto-injected {} missing disrupted trains into Neon DB", trainsToInsert.size());
            } catch (Exception e) {
                logger.warn("Batch save of disrupted trains failed: {}", e.getMessage());
            }
        }

        persistExceptionsByDate(enrichedList, todayIst);
        evictDisruptionCaches();

        List<TrainExceptionDTO> merged = mergeWithPersistedActiveDates(enrichedList, todayIst);
        putFastExceptionsCache("ACTIVE::" + todayIst, merged);
        return filterByType(merged, type);
    }

    private void putFastExceptionsCache(String key, List<TrainExceptionDTO> items) {
        if (key == null || items == null) return;
        if (exceptionsFastCache.size() >= MAX_EXCEPTIONS_CACHE_KEYS) {
            exceptionsFastCache.entrySet().removeIf(e -> !e.getValue().isFresh(EXCEPTIONS_FAST_CACHE_TTL_MS));
            if (exceptionsFastCache.size() >= MAX_EXCEPTIONS_CACHE_KEYS) {
                exceptionsFastCache.entrySet().stream()
                        .min(Comparator.comparingLong(e -> e.getValue().loadedAtMs()))
                        .map(Map.Entry::getKey)
                        .ifPresent(exceptionsFastCache::remove);
            }
        }
        exceptionsFastCache.put(key, new CachedExceptionsList(items, System.currentTimeMillis()));
    }

    private void evictDisruptionCaches() {
        this.lastMutationMs = System.currentTimeMillis();
        this.exceptionsFastCache.clear();
        this.datesFastCache = null;
        if (cacheManager == null) {
            return;
        }
        for (String name : List.of("train:exceptions", "train:exceptions:summary")) {
            try {
                org.springframework.cache.Cache c = cacheManager.getCache(name);
                if (c != null) {
                    c.clear();
                }
            } catch (Exception e) {
                logger.debug("Could not evict cache {}: {}", name, e.getMessage());
            }
        }
    }

    private List<TrainExceptionDTO> filterByType(List<TrainExceptionDTO> list, String type) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        if (type != null && !type.isBlank() && !type.equalsIgnoreCase("ALL")) {
            String norm = type.trim().toUpperCase();
            return list.stream()
                    .filter(dto -> {
                        StringBuilder sb = new StringBuilder();
                        if (dto.primaryType() != null) sb.append(dto.primaryType()).append(' ');
                        if (dto.status() != null) sb.append(dto.status()).append(' ');
                        if (dto.message() != null) sb.append(dto.message()).append(' ');
                        if (dto.exceptions() != null) {
                            for (TrainExceptionDTO.ExceptionDetail d : dto.exceptions()) {
                                if (d.type() != null) sb.append(d.type()).append(' ');
                                if (d.message() != null) sb.append(d.message()).append(' ');
                            }
                        }
                        String full = sb.toString().toUpperCase();
                        boolean isPartial = full.contains("PARTIAL") || full.contains("SHORT TERMINAT") || full.contains("SHORT ORIGINAT")
                                || full.contains("SHORT-TERMINAT") || full.contains("SHORT-ORIGINAT");
                        if (norm.contains("PARTIAL") || norm.contains("SHORT")) return isPartial;
                        if (norm.contains("CANCEL")) return !isPartial && full.contains("CANCEL");
                        if (norm.contains("DIVERT")) return full.contains("DIVERT");
                        if (norm.contains("RESCHED")) return full.contains("RESCHED");
                        return full.contains(norm);
                    })
                    .collect(java.util.stream.Collectors.toList());
        }
        return list;
    }

    @Override
    public Optional<TrainExceptionDTO> findDisruptionForTrainOnDate(String trainNumber, String date) {
        if (trainNumber == null || trainNumber.isBlank()) {
            return Optional.empty();
        }
        String normNum = trainNumber.trim();
        String todayIst = LocalDate.now(IST_ZONE).toString();
        String targetDate = normalizeDateOrDefault(date, todayIst);

        if (recordRepository != null) {
            Optional<TrainDisruptionRecord> stored = recordRepository
                    .findFirstByTrainNumberAndEffectiveDateOrderByFetchedAtDesc(normNum, targetDate);
            if (stored.isPresent()) {
                return Optional.of(mapRecordToDto(stored.get()));
            }
            // If querying a past date (< today) that is not in Postgres, return empty cleanly (do NOT trigger today's live feed)
            if (!targetDate.equals(todayIst)) {
                return Optional.empty();
            }
        }

        // For today, if not yet persisted, check today's cached/live exceptions list
        try {
            List<TrainExceptionDTO> todayList = getExceptions("ALL", targetDate, false);
            for (TrainExceptionDTO dto : todayList) {
                if (dto.trainNumber() != null && dto.trainNumber().trim().equalsIgnoreCase(normNum)) {
                    String dtoDate = normalizeDateOrDefault(dto.startDate(), todayIst);
                    if (dtoDate.equals(targetDate)) {
                        return Optional.of(dto);
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Disruption lookup fallback failed for {} on {}: {}", normNum, targetDate, e.getMessage());
        }
        return Optional.empty();
    }

    @Override
    public List<String> getAvailableDisruptionDates() {
        if (recordRepository == null) {
            return List.of(LocalDate.now(IST_ZONE).toString());
        }
        CachedDatesList cached = this.datesFastCache;
        if (cached != null && cached.isFresh()) {
            return cached.dates();
        }
        try {
            List<String> dates = recordRepository.findDistinctEffectiveDatesDesc();
            if (dates != null && !dates.isEmpty()) {
                this.datesFastCache = new CachedDatesList(dates, System.currentTimeMillis());
                return dates;
            }
        } catch (Exception e) {
            logger.warn("Failed to list archived disruption dates: {}", e.getMessage());
        }
        return List.of(LocalDate.now(IST_ZONE).toString());
    }

    private boolean isDbSnapshotFresh(String effectiveDate) {
        if (recordRepository == null) return false;
        try {
            Optional<LocalDateTime> latest = recordRepository.findLatestFetchedAtByEffectiveDate(effectiveDate);
            if (latest.isEmpty() || latest.get() == null) return false;
            LocalDateTime cutoff = LocalDateTime.now(IST_ZONE).minusHours(DB_FRESHNESS_HOURS);
            return latest.get().isAfter(cutoff);
        } catch (Exception e) {
            return false;
        }
    }

    private List<TrainExceptionDTO> loadFromDbDateOrLatest(String effectiveDate) {
        List<TrainExceptionDTO> rows = loadFromDbByDate(effectiveDate);
        if (!rows.isEmpty() || recordRepository == null) {
            return rows;
        }
        try {
            Optional<String> latestDate = recordRepository.findLatestEffectiveDate();
            if (latestDate.isPresent() && !latestDate.get().equals(effectiveDate)) {
                return loadFromDbByDate(latestDate.get());
            }
        } catch (Exception e) {
            logger.warn("Fallback latest disruption lookup failed: {}", e.getMessage());
        }
        return List.of();
    }

    private List<TrainExceptionDTO> loadFreshLatestSyncBatch() {
        if (recordRepository == null) return List.of();
        try {
            Optional<LocalDateTime> latestOpt = recordRepository.findLatestFetchedAt();
            if (latestOpt.isEmpty() || latestOpt.get() == null) return List.of();
            LocalDateTime latest = latestOpt.get();
            LocalDateTime freshnessCutoff = LocalDateTime.now(IST_ZONE).minusHours(DB_FRESHNESS_HOURS);
            if (!latest.isAfter(freshnessCutoff)) {
                return List.of();
            }
            List<TrainDisruptionRecord> records = recordRepository
                    .findByFetchedAtGreaterThanEqualOrderByPrimaryTypeAscTrainNumberAsc(latest.minusMinutes(5));
            List<TrainExceptionDTO> latestBatch = mapRecordsToDtos(records);
            return mergeWithPersistedActiveDates(latestBatch, LocalDate.now(IST_ZONE).toString());
        } catch (Exception e) {
            logger.warn("Failed to read fresh active disruption batch: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Merges the newest RailRadar /exceptions batch with earlier PostgreSQL records whose
     * effectiveDate is today or tomorrow (fetched within the last 36h). The newest batch always
     * wins on matching (trainNumber, effectiveDate) keys so real status changes overwrite old rows,
     * while trains silently omitted by RailRadar's rotating summary feed (e.g., 17035) are preserved.
     */
    private List<TrainExceptionDTO> mergeWithPersistedActiveDates(List<TrainExceptionDTO> latestBatch, String todayIst) {
        if (recordRepository == null) {
            return latestBatch != null ? latestBatch : List.of();
        }
        Map<String, TrainExceptionDTO> mergedByKey = new LinkedHashMap<>();
        if (latestBatch != null) {
            for (TrainExceptionDTO dto : latestBatch) {
                if (dto == null || dto.trainNumber() == null || dto.trainNumber().isBlank()) continue;
                String key = dto.trainNumber().trim().toUpperCase() + "::" + normalizeDateOrDefault(dto.startDate(), todayIst);
                mergedByKey.putIfAbsent(key, dto);
            }
        }
        try {
            LocalDate today = LocalDate.parse(todayIst);
            List<String> activeDates = List.of(today.toString(), today.plusDays(1).toString());
            LocalDateTime maxAgeCutoff = LocalDateTime.now(IST_ZONE).minusHours(CARRIED_FORWARD_MAX_AGE_HOURS);
            List<TrainDisruptionRecord> stored = recordRepository.findByEffectiveDateIn(activeDates);
            if (stored != null && !stored.isEmpty()) {
                List<TrainDisruptionRecord> missingRecent = new ArrayList<>();
                for (TrainDisruptionRecord rec : stored) {
                    if (rec == null || rec.getTrainNumber() == null || rec.getTrainNumber().isBlank()) continue;
                    if (rec.getFetchedAt() != null && rec.getFetchedAt().isBefore(maxAgeCutoff)) continue;
                    String key = rec.getTrainNumber().trim().toUpperCase() + "::" + normalizeDateOrDefault(rec.getEffectiveDate(), todayIst);
                    if (!mergedByKey.containsKey(key)) {
                        missingRecent.add(rec);
                    }
                }
                if (!missingRecent.isEmpty()) {
                    for (TrainExceptionDTO dto : mapRecordsToDtos(missingRecent)) {
                        if (dto == null || dto.trainNumber() == null || dto.trainNumber().isBlank()) continue;
                        String key = dto.trainNumber().trim().toUpperCase() + "::" + normalizeDateOrDefault(dto.startDate(), todayIst);
                        mergedByKey.putIfAbsent(key, dto);
                    }
                    logger.debug("Carried forward {} persisted active-date disruption records omitted from latest feed", missingRecent.size());
                }
            }
        } catch (Exception e) {
            logger.debug("Skipped merging persisted active-date disruptions: {}", e.getMessage());
        }
        return new ArrayList<>(mergedByKey.values());
    }

    @Override
    public long getLastMutationMs() {
        return this.lastMutationMs;
    }

    @Override
    public boolean clearStaleCancellationIfReinstated(String trainNumber, String effectiveDate) {
        if (recordRepository == null || trainNumber == null || trainNumber.isBlank()) {
            return false;
        }
        String normNum = trainNumber.trim();
        String todayIst = LocalDate.now(IST_ZONE).toString();
        String normDate = normalizeDateOrDefault(effectiveDate, todayIst);
        try {
            Optional<TrainDisruptionRecord> opt = recordRepository
                    .findFirstByTrainNumberAndEffectiveDateOrderByFetchedAtDesc(normNum, normDate);
            if (opt.isEmpty()) return false;
            TrainDisruptionRecord rec = opt.get();
            String combined = ((rec.getPrimaryType() != null ? rec.getPrimaryType() : "") + " "
                    + (rec.getStatus() != null ? rec.getStatus() : "") + " "
                    + (rec.getMessage() != null ? rec.getMessage() : "")).toUpperCase();
            boolean isPartial = combined.contains("PARTIAL") || combined.contains("SHORT TERMINAT")
                    || combined.contains("SHORT-TERMINAT") || combined.contains("SHORT ORIGINAT")
                    || combined.contains("SHORT-ORIGINAT");
            if (isPartial || !combined.contains("CANCEL")) {
                return false;
            }
            recordRepository.delete(rec);
            evictDisruptionCaches();
            logger.info("Removed stale CANCELLED disruption record for reinstated train {} on {}", normNum, normDate);
            return true;
        } catch (Exception e) {
            logger.warn("Failed clearing stale cancellation for {} on {}: {}", normNum, normDate, e.getMessage());
            return false;
        }
    }

    private List<TrainExceptionDTO> loadLatestSyncBatchOrFallback(String targetDate) {
        if (recordRepository != null) {
            try {
                Optional<LocalDateTime> latestOpt = recordRepository.findLatestFetchedAt();
                if (latestOpt.isPresent() && latestOpt.get() != null) {
                    List<TrainExceptionDTO> rows = mapRecordsToDtos(
                            recordRepository.findByFetchedAtGreaterThanEqualOrderByPrimaryTypeAscTrainNumberAsc(latestOpt.get().minusMinutes(5))
                    );
                    if (!rows.isEmpty()) {
                        return rows;
                    }
                }
            } catch (Exception e) {
                logger.warn("Latest batch fallback failed: {}", e.getMessage());
            }
        }
        return loadFromDbDateOrLatest(targetDate);
    }

    private List<TrainExceptionDTO> loadFromDbByDate(String effectiveDate) {
        if (recordRepository == null) return List.of();
        try {
            return mapRecordsToDtos(recordRepository.findByEffectiveDateOrderByPrimaryTypeAscTrainNumberAsc(effectiveDate));
        } catch (Exception e) {
            logger.warn("Failed to read stored disruptions for {}: {}", effectiveDate, e.getMessage());
            return List.of();
        }
    }

    private List<TrainExceptionDTO> mapRecordsToDtos(List<TrainDisruptionRecord> records) {
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<List<TrainExceptionDTO.ExceptionDetail>> parsedDetails = new ArrayList<>(records.size());
        List<List<String>> parsedSkipped = new ArrayList<>(records.size());
        List<DiversionRequest> diversionRequests = new ArrayList<>();

        for (TrainDisruptionRecord rec : records) {
            List<TrainExceptionDTO.ExceptionDetail> details = List.of();
            if (rec.getExceptionsJson() != null && !rec.getExceptionsJson().isBlank()) {
                try {
                    details = objectMapper.readValue(rec.getExceptionsJson(), new TypeReference<>() {});
                } catch (Exception ignored) {}
            }
            List<String> skipped = null;
            if (rec.getSkippedStationsJson() != null && !rec.getSkippedStationsJson().isBlank()) {
                try {
                    skipped = objectMapper.readValue(rec.getSkippedStationsJson(), new TypeReference<>() {});
                } catch (Exception ignored) {}
            }
            parsedDetails.add(details);
            parsedSkipped.add(skipped);
            extractDiversionRequest(rec.getTrainNumber(), rec.getPrimaryType(), rec.getStatus(), rec.getMessage(), details, skipped)
                    .ifPresent(diversionRequests::add);
        }

        DiversionBatchCache batchCache = preloadDiversionBatch(diversionRequests);
        List<TrainExceptionDTO> result = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            result.add(mapRecordToDto(records.get(i), parsedDetails.get(i), parsedSkipped.get(i), batchCache));
        }
        return result;
    }

    private void persistExceptionsByDate(List<TrainExceptionDTO> items, String defaultDate) {
        if (recordRepository == null || items == null || items.isEmpty()) return;
        try {
            Set<String> dates = new HashSet<>();
            Map<String, TrainExceptionDTO> dedupedByKey = new LinkedHashMap<>();
            for (TrainExceptionDTO dto : items) {
                if (dto == null || dto.trainNumber() == null || dto.trainNumber().isBlank()) continue;
                String d = normalizeDateOrDefault(dto.startDate(), defaultDate);
                dates.add(d);
                dedupedByKey.put(dto.trainNumber().trim() + "::" + d, dto);
            }
            if (dates.isEmpty()) return;

            Map<String, TrainDisruptionRecord> existingMap = new HashMap<>();
            for (TrainDisruptionRecord rec : recordRepository.findByEffectiveDateIn(dates)) {
                existingMap.put(rec.getTrainNumber() + "::" + rec.getEffectiveDate(), rec);
            }

            LocalDateTime nowIst = LocalDateTime.now(IST_ZONE);
            List<TrainDisruptionRecord> toSave = new ArrayList<>(dedupedByKey.size());
            for (Map.Entry<String, TrainExceptionDTO> entry : dedupedByKey.entrySet()) {
                TrainExceptionDTO dto = entry.getValue();
                String normNum = dto.trainNumber().trim();
                String effDate = normalizeDateOrDefault(dto.startDate(), defaultDate);
                TrainDisruptionRecord rec = existingMap.getOrDefault(entry.getKey(), new TrainDisruptionRecord());
                rec.setTrainNumber(normNum);
                rec.setEffectiveDate(effDate);
                rec.setTrainName(truncate(dto.trainName(), 220));
                rec.setTrainType(truncate(dto.trainType(), 80));
                rec.setSourceStationCode(truncate(dto.sourceStationCode(), 16));
                rec.setSourceStationName(truncate(dto.sourceStationName(), 160));
                rec.setDestinationStationCode(truncate(dto.destinationStationCode(), 16));
                rec.setDestinationStationName(truncate(dto.destinationStationName(), 160));
                rec.setStatus(truncate(dto.status(), 48));
                rec.setPrimaryType(truncate(dto.primaryType(), 48));
                rec.setMessage(dto.message());
                rec.setLastUpdatedAt(truncate(dto.lastUpdatedAt(), 80));
                rec.setRunningDays(truncate(dto.runningDays(), 100));
                rec.setDistance(dto.distance());
                rec.setDuration(dto.duration());
                rec.setFetchedAt(nowIst);
                try {
                    if (dto.exceptions() != null && !dto.exceptions().isEmpty()) {
                        rec.setExceptionsJson(objectMapper.writeValueAsString(dto.exceptions()));
                    } else {
                        rec.setExceptionsJson(null);
                    }
                    if (dto.skippedStations() != null && !dto.skippedStations().isEmpty()) {
                        rec.setSkippedStationsJson(objectMapper.writeValueAsString(dto.skippedStations()));
                    } else {
                        rec.setSkippedStationsJson(null);
                    }
                } catch (Exception ignored) {}
                toSave.add(rec);
            }
            if (!toSave.isEmpty()) {
                recordRepository.saveAll(toSave);
                logger.info("Persisted {} disruption records into PostgreSQL across dates {}", toSave.size(), dates);
            }
        } catch (Exception e) {
            logger.warn("Failed to persist disruption records into PostgreSQL: {}", e.getMessage());
        }
    }

    private TrainExceptionDTO mapRecordToDto(TrainDisruptionRecord rec) {
        List<TrainExceptionDTO.ExceptionDetail> details = List.of();
        if (rec.getExceptionsJson() != null && !rec.getExceptionsJson().isBlank()) {
            try {
                details = objectMapper.readValue(rec.getExceptionsJson(), new TypeReference<>() {});
            } catch (Exception ignored) {}
        }
        List<String> skipped = null;
        if (rec.getSkippedStationsJson() != null && !rec.getSkippedStationsJson().isBlank()) {
            try {
                skipped = objectMapper.readValue(rec.getSkippedStationsJson(), new TypeReference<>() {});
            } catch (Exception ignored) {}
        }
        return mapRecordToDto(rec, details, skipped, null);
    }

    private TrainExceptionDTO mapRecordToDto(
            TrainDisruptionRecord rec,
            List<TrainExceptionDTO.ExceptionDetail> details,
            List<String> initialSkipped,
            DiversionBatchCache batchCache) {
        List<String> skipped = resolveDivertedSkippedStations(
                rec.getTrainNumber(), rec.getPrimaryType(), rec.getStatus(), rec.getMessage(), details, initialSkipped, batchCache
        );
        return new TrainExceptionDTO(
                rec.getTrainNumber(),
                rec.getTrainName(),
                rec.getTrainType(),
                rec.getEffectiveDate(),
                rec.getSourceStationCode(),
                rec.getSourceStationName(),
                rec.getDestinationStationCode(),
                rec.getDestinationStationName(),
                rec.getStatus(),
                rec.getPrimaryType(),
                rec.getMessage(),
                details,
                rec.getLastUpdatedAt(),
                rec.getRunningDays(),
                rec.getDistance(),
                rec.getDuration(),
                skipped
        );
    }

    private record DiversionRequest(String trainNumber, String fromToken, String toToken) {}

    private record DiversionBatchCache(
            boolean batchStopsLoaded,
            Map<String, List<TrainStation>> stopsByTrain,
            Map<String, Optional<double[]>> cabinCoordCache) {}

    private Optional<DiversionRequest> extractDiversionRequest(
            String trainNumber,
            String primaryType,
            String status,
            String message,
            List<TrainExceptionDTO.ExceptionDetail> details,
            List<String> existingSkipped) {
        if ((existingSkipped != null && !existingSkipped.isEmpty())
                || trainStationRepository == null
                || trainNumber == null
                || trainNumber.isBlank()) {
            return Optional.empty();
        }
        StringBuilder combined = new StringBuilder();
        if (primaryType != null) combined.append(primaryType).append(' ');
        if (status != null) combined.append(status).append(' ');
        if (message != null) combined.append(message).append(' ');
        if (details != null) {
            for (TrainExceptionDTO.ExceptionDetail d : details) {
                if (d.type() != null) combined.append(d.type()).append(' ');
                if (d.message() != null) combined.append(d.message()).append(' ');
            }
        }
        String text = combined.toString();
        if (!text.toUpperCase().contains("DIVERT")) {
            return Optional.empty();
        }
        Matcher spanMatcher = DIVERSION_SPAN_PATTERN.matcher(text);
        if (!spanMatcher.find()) {
            return Optional.empty();
        }
        return Optional.of(new DiversionRequest(trainNumber.trim(), spanMatcher.group(1), spanMatcher.group(2)));
    }

    private DiversionBatchCache preloadDiversionBatch(List<DiversionRequest> requests) {
        if (requests == null || requests.isEmpty() || trainStationRepository == null) {
            return null;
        }
        Set<String> trainNums = new LinkedHashSet<>();
        for (DiversionRequest req : requests) {
            trainNums.add(req.trainNumber());
        }
        boolean batchStopsLoaded = false;
        Map<String, List<TrainStation>> stopsByTrain = new HashMap<>();
        if (trainNums.size() > 1) {
            try {
                List<TrainStation> batchStops = trainStationRepository
                        .findByTrainNumberInWithStationsOrderBySequenceNumberAsc(trainNums);
                if (batchStops != null) {
                    for (TrainStation ts : batchStops) {
                        if (ts != null && ts.getTrain() != null && ts.getTrain().getTrainNumber() != null) {
                            stopsByTrain.computeIfAbsent(ts.getTrain().getTrainNumber().trim(), k -> new ArrayList<>())
                                    .add(ts);
                        }
                    }
                    batchStopsLoaded = true;
                }
            } catch (Exception e) {
                logger.debug("Batch train_stations preload failed: {}", e.getMessage());
            }
        }

        Map<String, Optional<double[]>> coordCache = new HashMap<>();
        if (stationRepository != null) {
            Set<String> parenCodes = new LinkedHashSet<>();
            for (DiversionRequest req : requests) {
                extractParenCode(req.fromToken()).ifPresent(parenCodes::add);
                extractParenCode(req.toToken()).ifPresent(parenCodes::add);
            }
            if (parenCodes.size() > 1) {
                try {
                    List<Station> matched = stationRepository.findByStationCodeIn(parenCodes);
                    if (matched != null) {
                        for (Station s : matched) {
                            if (s != null && s.getStationCode() != null
                                    && s.getLatitude() != null && s.getLongitude() != null) {
                                coordCache.put("CODE:" + s.getStationCode().trim().toUpperCase(),
                                        Optional.of(new double[]{s.getLatitude(), s.getLongitude()}));
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.debug("Batch cabin station lookup failed: {}", e.getMessage());
                }
            }
        }
        return new DiversionBatchCache(batchStopsLoaded, stopsByTrain, coordCache);
    }

    private Optional<String> extractParenCode(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return Optional.empty();
        Matcher m = STATION_CODE_PARENS_PATTERN.matcher(rawToken.trim());
        return m.find() ? Optional.of(m.group(1).trim().toUpperCase()) : Optional.empty();
    }

    /**
     * Resolves skipped intermediate commercial halts for diverted trains with 0 extra API calls
     * using locally stored train_stations sequence when upstream exceptions only provide boundary names.
     */
    private List<String> resolveDivertedSkippedStations(
            String trainNumber,
            String primaryType,
            String status,
            String message,
            List<TrainExceptionDTO.ExceptionDetail> details,
            List<String> existingSkipped,
            DiversionBatchCache batchCache) {
        Optional<DiversionRequest> reqOpt = extractDiversionRequest(
                trainNumber, primaryType, status, message, details, existingSkipped);
        if (reqOpt.isEmpty()) {
            return existingSkipped != null && !existingSkipped.isEmpty() ? existingSkipped : null;
        }
        DiversionRequest req = reqOpt.get();

        List<TrainStation> stops;
        if (batchCache != null && batchCache.batchStopsLoaded()) {
            stops = batchCache.stopsByTrain().getOrDefault(req.trainNumber(), List.of());
        } else {
            try {
                stops = trainStationRepository.findByTrainNumberWithStationsOrderBySequenceNumberAsc(req.trainNumber());
            } catch (Exception e) {
                return null;
            }
        }
        if (stops == null || stops.size() < 3) {
            return null;
        }

        Map<String, Optional<double[]>> coordCache = batchCache != null ? batchCache.cabinCoordCache() : null;
        int fromIdx = findStationStopIndex(stops, req.fromToken());
        int toIdx = findStationStopIndex(stops, req.toToken());
        if (fromIdx < 0 && toIdx >= 1) {
            fromIdx = snapOffRouteCabinToNearestHalt(stops, req.fromToken(), 0, toIdx - 1, coordCache);
        } else if (toIdx < 0 && fromIdx >= 0 && fromIdx < stops.size() - 1) {
            toIdx = snapOffRouteCabinToNearestHalt(stops, req.toToken(), fromIdx + 1, stops.size() - 1, coordCache);
        }
        if (fromIdx < 0 || toIdx < 0 || fromIdx == toIdx) {
            return null;
        }

        int start = Math.min(fromIdx, toIdx);
        int end = Math.max(fromIdx, toIdx);
        List<String> skipped = new ArrayList<>();
        for (int i = start + 1; i < end; i++) {
            TrainStation ts = stops.get(i);
            boolean halt = Boolean.TRUE.equals(ts.getIsHalt())
                    || "STOPPING".equalsIgnoreCase(ts.getStopType())
                    || (ts.getIsHalt() == null && ts.getStopType() == null && ts.getArrivalTime() != null);
            if (!halt || ts.getStation() == null) {
                continue;
            }
            String sName = ts.getStation().getStationName();
            String sCode = ts.getStation().getStationCode();
            String label = (sName != null && !sName.isBlank())
                    ? (sCode != null && !sCode.isBlank() ? sName.trim() + " (" + sCode.trim().toUpperCase() + ")" : sName.trim())
                    : (sCode != null ? sCode.trim().toUpperCase() : null);
            if (label != null && !skipped.contains(label)) {
                skipped.add(label);
            }
        }
        return skipped.isEmpty() ? null : List.copyOf(skipped);
    }

    private int findStationStopIndex(List<TrainStation> stops, String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return -1;
        String clean = rawToken.trim();
        Matcher codeMatcher = STATION_CODE_PARENS_PATTERN.matcher(clean);
        if (codeMatcher.find()) {
            String targetCode = codeMatcher.group(1).trim().toUpperCase();
            for (int i = 0; i < stops.size(); i++) {
                if (stops.get(i).getStation() != null
                        && targetCode.equalsIgnoreCase(stops.get(i).getStation().getStationCode())) {
                    return i;
                }
            }
        }
        String nameClean = clean.replaceAll("\\([^)]*\\)", "")
                .replaceAll("(?i)\\b(?:cabin|cabbin|jn|junction|cantt|city)\\b", "")
                .trim().toLowerCase();
        if (nameClean.length() < 3) return -1;
        for (int i = 0; i < stops.size(); i++) {
            if (stops.get(i).getStation() == null) continue;
            String sName = stops.get(i).getStation().getStationName();
            String sCode = stops.get(i).getStation().getStationCode();
            if (sCode != null && sCode.equalsIgnoreCase(nameClean)) return i;
            if (sName != null && sName.toLowerCase().contains(nameClean)) return i;
        }
        return -1;
    }

    private int snapOffRouteCabinToNearestHalt(
            List<TrainStation> stops,
            String rawToken,
            int minIdx,
            int maxIdx,
            Map<String, Optional<double[]>> coordCache) {
        if (stationRepository == null || rawToken == null || minIdx > maxIdx) {
            return -1;
        }
        double[] cabinCoords = resolveTokenCoordinatesFromDb(rawToken, coordCache);
        if (cabinCoords == null) {
            return -1;
        }
        int bestIdx = -1;
        double bestDistKm = MAX_CABIN_SNAP_KM;
        for (int i = minIdx; i <= maxIdx; i++) {
            TrainStation ts = stops.get(i);
            boolean halt = Boolean.TRUE.equals(ts.getIsHalt())
                    || "STOPPING".equalsIgnoreCase(ts.getStopType())
                    || (ts.getIsHalt() == null && ts.getStopType() == null && ts.getArrivalTime() != null);
            Station st = ts.getStation();
            if (!halt || st == null || st.getLatitude() == null || st.getLongitude() == null) {
                continue;
            }
            double dist = haversineKm(cabinCoords[0], cabinCoords[1], st.getLatitude(), st.getLongitude());
            if (dist <= bestDistKm) {
                bestDistKm = dist;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private double[] resolveTokenCoordinatesFromDb(String rawToken, Map<String, Optional<double[]>> coordCache) {
        String clean = rawToken.trim();
        Matcher codeMatcher = STATION_CODE_PARENS_PATTERN.matcher(clean);
        if (codeMatcher.find()) {
            String code = codeMatcher.group(1).trim().toUpperCase();
            String cacheKey = "CODE:" + code;
            if (coordCache != null && coordCache.containsKey(cacheKey)) {
                Optional<double[]> cached = coordCache.get(cacheKey);
                if (cached.isPresent()) {
                    return cached.get();
                }
            } else {
                Optional<Station> byCode = stationRepository.findByStationCode(code);
                if (byCode.isPresent() && byCode.get().getLatitude() != null && byCode.get().getLongitude() != null) {
                    double[] coords = new double[]{byCode.get().getLatitude(), byCode.get().getLongitude()};
                    if (coordCache != null) coordCache.put(cacheKey, Optional.of(coords));
                    return coords;
                }
                if (coordCache != null) coordCache.put(cacheKey, Optional.empty());
            }
        }
        String nameClean = clean.replaceAll("\\([^)]*\\)", "")
                .replaceAll("(?i)\\b(?:cabin|cabbin)\\b", "cabin")
                .trim();
        if (nameClean.length() >= 3) {
            String nameKey = "NAME:" + nameClean.toUpperCase();
            if (coordCache != null && coordCache.containsKey(nameKey)) {
                return coordCache.get(nameKey).orElse(null);
            }
            List<Station> matches = stationRepository.searchStations(nameClean);
            if (matches != null) {
                for (Station s : matches) {
                    if (s.getLatitude() != null && s.getLongitude() != null) {
                        double[] coords = new double[]{s.getLatitude(), s.getLongitude()};
                        if (coordCache != null) coordCache.put(nameKey, Optional.of(coords));
                        return coords;
                    }
                }
            }
            if (coordCache != null) coordCache.put(nameKey, Optional.empty());
        }
        return null;
    }

    private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        final double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return r * 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private String normalizeDateOrDefault(String rawDate, String defaultDate) {
        if (rawDate == null || rawDate.isBlank()) return defaultDate;
        String trimmed = rawDate.trim();
        if (trimmed.length() >= 10 && trimmed.substring(0, 10).matches("\\d{4}-\\d{2}-\\d{2}")) {
            String cand = trimmed.substring(0, 10);
            try {
                return LocalDate.parse(cand).toString();
            } catch (Exception ignored) {
                return defaultDate;
            }
        }
        String digits = trimmed.replaceAll("[^0-9]", "");
        if (digits.length() == 8) {
            if (digits.startsWith("20")) {
                try {
                    return LocalDate.parse(digits, java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")).toString();
                } catch (Exception ignored) {}
            } else {
                try {
                    return LocalDate.parse(digits, java.time.format.DateTimeFormatter.ofPattern("ddMMyyyy")).toString();
                } catch (Exception ignored) {}
            }
        }
        return defaultDate;
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    @Override
    @Cacheable(value = "train:exceptions:summary", sync = true)
    public TrainExceptionSummaryDTO getExceptionsSummary() {
        logger.debug("Retrieving train exceptions summary");
        try {
            TrainExceptionSummaryDTO summary = railRadarClient.getTrainExceptionsSummary();
            if (summary != null && (summary.total() > 0 || summary.cancelled() > 0)) {
                return summary;
            }
        } catch (Exception e) {
            logger.warn("Could not retrieve summary directly from RailRadar: {}", e.getMessage());
        }

        List<TrainExceptionDTO> all = getExceptions("ALL");
        int total = all.size();
        int cancelled = 0;
        int diverted = 0;
        int rescheduled = 0;
        int partiallyCancelled = 0;

        for (TrainExceptionDTO dto : all) {
            StringBuilder sb = new StringBuilder();
            if (dto.primaryType() != null) sb.append(dto.primaryType()).append(' ');
            if (dto.status() != null) sb.append(dto.status()).append(' ');
            if (dto.message() != null) sb.append(dto.message()).append(' ');
            if (dto.exceptions() != null) {
                for (TrainExceptionDTO.ExceptionDetail d : dto.exceptions()) {
                    if (d.type() != null) sb.append(d.type()).append(' ');
                    if (d.message() != null) sb.append(d.message()).append(' ');
                }
            }
            String full = sb.toString().toUpperCase();
            if (full.contains("PARTIAL") || full.contains("SHORT TERMINAT") || full.contains("SHORT ORIGINAT")
                    || full.contains("SHORT-TERMINAT") || full.contains("SHORT-ORIGINAT")) {
                partiallyCancelled++;
            } else if (full.contains("CANCEL")) {
                cancelled++;
            } else if (full.contains("DIVERT")) {
                diverted++;
            } else if (full.contains("RESCHED")) {
                rescheduled++;
            }
        }

        return new TrainExceptionSummaryDTO(
                total,
                cancelled,
                partiallyCancelled,
                0,
                0,
                diverted,
                rescheduled,
                java.time.Instant.now().toString()
        );
    }
}

