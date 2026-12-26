package com.example.railtracker.service.impl;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.*;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.exception.ResourceNotFoundException;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.TrainDisruptionService;
import com.example.railtracker.service.TrainService;
import com.example.railtracker.util.TrainCategoryHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.cache.annotation.Cacheable;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class TrainServiceImpl implements TrainService {

    private static final Logger logger = LoggerFactory.getLogger(TrainServiceImpl.class);

    private final TrainRepository trainRepository;
    private final StationRepository stationRepository;
    private final TrainStationRepository trainStationRepository;
    private final RailwayDataProvider railwayDataProvider;
    private final CacheManager cacheManager;
    private final ObjectMapper coachObjectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final int MAX_COOLDOWN_ENTRIES = 1000;

    private void putBoundedCooldown(Map<String, Long> map, String key, long timestampMs, long maxAgeMs) {
        if (map.size() >= MAX_COOLDOWN_ENTRIES) {
            long now = System.currentTimeMillis();
            map.entrySet().removeIf(e -> (now - e.getValue()) >= maxAgeMs);
            if (map.size() >= MAX_COOLDOWN_ENTRIES) {
                map.clear();
            }
        }
        map.put(key, timestampMs);
    }

    private void putBoundedRetryAfter(Map<String, Long> map, String key, long retryAfterMs) {
        if (map.size() >= MAX_COOLDOWN_ENTRIES) {
            long now = System.currentTimeMillis();
            map.entrySet().removeIf(e -> now >= e.getValue());
            if (map.size() >= MAX_COOLDOWN_ENTRIES) {
                map.clear();
            }
        }
        map.put(key, retryAfterMs);
    }

    private final ConcurrentHashMap<String, Long> missingCoachesCooldownMs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> missingStationCoachesCooldownMs = new ConcurrentHashMap<>();

    @Value("${app.railradar.coach-refresh-days:30}")
    private long coachRefreshDays = 30L;

    @Value("${app.railradar.coach-missing-cooldown-ms:21600000}")
    private long coachMissingCooldownMs = 6 * 60 * 60 * 1000L;

    @Autowired(required = false)
    @Lazy
    private TrainDisruptionService trainDisruptionService;

    @PersistenceContext
    private EntityManager entityManager;

    public TrainServiceImpl(
            TrainRepository trainRepository,
            StationRepository stationRepository,
            TrainStationRepository trainStationRepository,
            RailwayDataProvider railwayDataProvider) {
        this(trainRepository, stationRepository, trainStationRepository, railwayDataProvider, null);
    }

    public TrainServiceImpl(
            TrainRepository trainRepository,
            StationRepository stationRepository,
            TrainStationRepository trainStationRepository,
            RailwayDataProvider railwayDataProvider,
            CacheManager cacheManager,
            TrainDisruptionService trainDisruptionService) {
        this(trainRepository, stationRepository, trainStationRepository, railwayDataProvider, cacheManager);
        this.trainDisruptionService = trainDisruptionService;
    }

    @Autowired
    public TrainServiceImpl(
            TrainRepository trainRepository,
            StationRepository stationRepository,
            TrainStationRepository trainStationRepository,
            RailwayDataProvider railwayDataProvider,
            @Autowired(required = false) CacheManager cacheManager) {
        this.trainRepository = trainRepository;
        this.stationRepository = stationRepository;
        this.trainStationRepository = trainStationRepository;
        this.railwayDataProvider = railwayDataProvider;
        this.cacheManager = cacheManager;
    }

    @Override
    @Transactional
    @Cacheable(
            value = "trains:search",
            key = "#query != null ? #query.trim().toLowerCase() : ''",
            unless = "#result == null || #result.isEmpty()"
    )
    public List<TrainDto> searchTrains(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        String cleanQuery = query.trim();
        logger.debug("Searching trains with query: {}", cleanQuery);

        boolean isNumeric = cleanQuery.matches("\\d+");

        if (isNumeric) {
            // Exact 5-digit lookup: check local DB first (kept fresh by 24h compressed catalog sync)
            if (cleanQuery.length() >= 5) {
                Optional<Train> exactOpt = trainRepository.findByTrainNumber(cleanQuery);
                if (exactOpt.isPresent()) {
                    return List.of(mapToDto(exactOpt.get()));
                }

                // Brand-new special train not yet in DB: query RailRadar live, persist, and return immediately
                if (cleanQuery.length() == 5) {
                    try {
                        logger.info("Train {} not found locally during search. Fetching live from RailRadar...", cleanQuery);
                        TrainDto extTrain = railwayDataProvider.getTrainDetails(cleanQuery);
                        if (extTrain != null && extTrain.trainNumber() != null && !extTrain.trainNumber().isBlank()) {
                            saveTrainIfMissing(extTrain);
                            return List.of(
                                    trainRepository.findByTrainNumber(cleanQuery)
                                            .map(this::mapToDto)
                                            .orElseGet(() -> enrichDtoStations(extTrain))
                            );
                        }
                    } catch (Exception e) {
                        logger.debug("External lookup for train {} returned no result: {}", cleanQuery, e.getMessage());
                    }
                }
            }

            // Prefix matches in local DB (for 1-4 digit partial typing)
            List<Train> prefixMatches = trainRepository.findByTrainNumberStartingWith(cleanQuery);
            if (!prefixMatches.isEmpty()) {
                Train exactMatch = prefixMatches.stream()
                        .filter(t -> t.getTrainNumber().equals(cleanQuery))
                        .findFirst()
                        .orElse(null);

                if (exactMatch != null && cleanQuery.length() >= 5) {
                    return List.of(mapToDto(exactMatch));
                }
                if (prefixMatches.size() <= 5) {
                    return mapToDtos(prefixMatches);
                }

                List<Train> selected = new ArrayList<>();
                if (exactMatch != null) {
                    selected.add(exactMatch);
                }
                double step = (double) prefixMatches.size() / 5.0;
                for (int i = 0; i < 5 && selected.size() < 5; i++) {
                    int idx = (int) (i * step);
                    Train candidate = prefixMatches.get(idx);
                    if (!selected.contains(candidate)) {
                        selected.add(candidate);
                    }
                }
                for (Train t : prefixMatches) {
                    if (selected.size() >= 5) break;
                    if (!selected.contains(t)) {
                        selected.add(t);
                    }
                }
                return mapToDtos(selected);
            }

            List<Train> containsMatches = trainRepository.searchTrains(cleanQuery);
            if (!containsMatches.isEmpty()) {
                return mapToDtos(containsMatches.stream().limit(5).collect(Collectors.toList()));
            }

            // Fallback to external lookup for partial numbers instead of synthesizing fake trains
            try {
                List<TrainDto> extMatches = railwayDataProvider.searchTrains(cleanQuery);
                if (extMatches != null && !extMatches.isEmpty()) {
                    saveTrainsIfMissingBatch(extMatches);
                    return enrichDtoStationsBatch(extMatches.stream().limit(5).collect(Collectors.toList()));
                }
            } catch (Exception e) {
                logger.debug("External numeric search for '{}' failed: {}", cleanQuery, e.getMessage());
            }

            return List.of();
        } else {
            // Train Name search: prioritize local DB, supplement from RailRadar if fewer than 5 matches
            List<Train> localCandidates = new ArrayList<>();
            Set<String> seenLocalNums = new LinkedHashSet<>();

            List<Train> nameMatches = trainRepository.searchByTrainName(
                    cleanQuery,
                    org.springframework.data.domain.PageRequest.of(0, 15)
            );
            for (Train t : nameMatches) {
                if (seenLocalNums.add(t.getTrainNumber())) {
                    localCandidates.add(t);
                }
            }

            if (localCandidates.size() < 5) {
                List<Train> localTrains = trainRepository.searchTrains(cleanQuery);
                for (Train t : localTrains) {
                    if (localCandidates.size() >= 15) break;
                    if (seenLocalNums.add(t.getTrainNumber())) {
                        localCandidates.add(t);
                    }
                }
            }

            Map<String, TrainDto> merged = new LinkedHashMap<>();
            for (TrainDto dto : mapToDtos(localCandidates)) {
                merged.putIfAbsent(dto.trainNumber(), dto);
            }

            if (merged.size() < 5) {
                try {
                    logger.info("Supplementing train name search '{}' from external provider...", cleanQuery);
                    List<TrainDto> extMatches = railwayDataProvider.searchTrains(cleanQuery);
                    if (extMatches != null) {
                        List<TrainDto> toAdd = new ArrayList<>();
                        int projectedSize = merged.size();
                        for (TrainDto ext : extMatches) {
                            if (ext == null || ext.trainNumber() == null || ext.trainNumber().isBlank()) continue;
                            toAdd.add(ext);
                            String num = ext.trainNumber().trim();
                            if (!merged.containsKey(num)) {
                                projectedSize++;
                                if (projectedSize >= 15) break;
                            }
                        }
                        if (!toAdd.isEmpty()) {
                            saveTrainsIfMissingBatch(toAdd);
                            for (TrainDto enriched : enrichDtoStationsBatch(toAdd)) {
                                merged.putIfAbsent(enriched.trainNumber().trim(), enriched);
                                if (merged.size() >= 15) break;
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.debug("External train search for '{}' failed: {}", cleanQuery, e.getMessage());
                }
            }

            return new ArrayList<>(merged.values());
        }
    }

    private TrainDto enrichDtoStations(TrainDto dto) {
        return enrichDtoStations(dto, null);
    }

    private TrainDto enrichDtoStations(TrainDto dto, Map<String, String> preloadedStationNames) {
        return new TrainDto(
                dto.trainNumber(),
                dto.trainName(),
                dto.trainType(),
                dto.category(),
                resolveStationName(dto.sourceStation(), preloadedStationNames),
                resolveStationName(dto.destinationStation(), preloadedStationNames),
                dto.distance(),
                dto.duration(),
                dto.runningDays(),
                dto.active(),
                dto.coachPosition()
        );
    }

    private List<TrainDto> enrichDtoStationsBatch(List<TrainDto> dtos) {
        if (dtos == null || dtos.isEmpty()) return List.of();
        List<String> tokens = new ArrayList<>(dtos.size() * 2);
        for (TrainDto dto : dtos) {
            if (dto != null) {
                tokens.add(dto.sourceStation());
                tokens.add(dto.destinationStation());
            }
        }
        Map<String, String> preloaded = preloadStationDisplayNames(tokens);
        List<TrainDto> result = new ArrayList<>(dtos.size());
        for (TrainDto dto : dtos) {
            if (dto != null) {
                result.add(enrichDtoStations(dto, preloaded));
            }
        }
        return result;
    }

    private void saveTrainsIfMissingBatch(List<TrainDto> externalTrains) {
        if (externalTrains == null || externalTrains.isEmpty()) return;
        try {
            Map<String, TrainDto> uniqueExternal = new LinkedHashMap<>();
            for (TrainDto dto : externalTrains) {
                if (dto != null && dto.trainNumber() != null && !dto.trainNumber().isBlank()) {
                    uniqueExternal.putIfAbsent(dto.trainNumber().trim(), dto);
                }
            }
            if (uniqueExternal.isEmpty()) return;

            Map<String, Train> existingByNum = new HashMap<>();
            if (uniqueExternal.size() == 1) {
                String onlyNum = uniqueExternal.keySet().iterator().next();
                trainRepository.findByTrainNumber(onlyNum).ifPresent(t -> existingByNum.put(onlyNum, t));
            } else {
                for (Train t : trainRepository.findByTrainNumberIn(uniqueExternal.keySet())) {
                    if (t != null && t.getTrainNumber() != null) {
                        existingByNum.put(t.getTrainNumber().trim(), t);
                    }
                }
            }

            List<Train> toPersist = new ArrayList<>();
            for (Map.Entry<String, TrainDto> entry : uniqueExternal.entrySet()) {
                String num = entry.getKey();
                TrainDto externalTrain = entry.getValue();
                Train existing = existingByNum.get(num);
                if (existing == null) {
                    String name = externalTrain.trainName() != null ? externalTrain.trainName().trim() : "Express";
                    String type = externalTrain.trainType() != null ? externalTrain.trainType().trim() : "Express";
                    String cat = externalTrain.category() != null ? externalTrain.category() : determineCategory(name, type);
                    toPersist.add(new Train(
                            num,
                            name,
                            type,
                            cat,
                            externalTrain.sourceStation(),
                            externalTrain.destinationStation(),
                            externalTrain.distance(),
                            externalTrain.duration(),
                            externalTrain.runningDays() != null ? externalTrain.runningDays() : "Daily",
                            externalTrain.coachPosition()
                    ));
                } else if (applyTrainAutoHeal(existing, externalTrain)) {
                    toPersist.add(existing);
                }
            }

            if (!toPersist.isEmpty()) {
                trainRepository.saveAll(toPersist);
                evictCatalogCache();
                logger.info("Batch persisted {} external/healed trains", toPersist.size());
            }
        } catch (Exception e) {
            logger.warn("Failed to batch save external trains: {}", e.getMessage());
        }
    }

    private boolean applyTrainAutoHeal(Train train, TrainDto externalTrain) {
        boolean changed = false;
        if (externalTrain.trainName() != null && !externalTrain.trainName().isBlank()
                && !externalTrain.trainName().trim().equalsIgnoreCase(train.getTrainName())) {
            train.setTrainName(externalTrain.trainName().trim());
            changed = true;
        }
        if (externalTrain.trainType() != null && !externalTrain.trainType().isBlank()
                && !externalTrain.trainType().trim().equalsIgnoreCase(train.getTrainType())) {
            train.setTrainType(externalTrain.trainType().trim());
            train.setCategory(determineCategory(train.getTrainName(), train.getTrainType()));
            changed = true;
        }
        if (externalTrain.coachPosition() != null && !externalTrain.coachPosition().equals(train.getCoachPosition())) {
            train.setCoachPosition(externalTrain.coachPosition());
            changed = true;
        }
        if (externalTrain.sourceStation() != null && !externalTrain.sourceStation().isBlank()
                && !externalTrain.sourceStation().equalsIgnoreCase(train.getSourceStation())) {
            train.setSourceStation(externalTrain.sourceStation());
            changed = true;
        }
        if (externalTrain.destinationStation() != null && !externalTrain.destinationStation().isBlank()
                && !externalTrain.destinationStation().equalsIgnoreCase(train.getDestinationStation())) {
            train.setDestinationStation(externalTrain.destinationStation());
            changed = true;
        }
        if (externalTrain.distance() != null && !externalTrain.distance().equals(train.getDistance())) {
            train.setDistance(externalTrain.distance());
            changed = true;
        }
        if (externalTrain.duration() != null && !externalTrain.duration().equals(train.getDuration())) {
            train.setDuration(externalTrain.duration());
            changed = true;
        }
        if (externalTrain.runningDays() != null && !externalTrain.runningDays().isBlank()
                && !externalTrain.runningDays().equalsIgnoreCase(train.getRunningDays())) {
            train.setRunningDays(externalTrain.runningDays());
            changed = true;
        }
        return changed;
    }

    private void evictCatalogCache() {
        if (cacheManager == null) return;
        try {
            Cache catalog = cacheManager.getCache("trains:catalog");
            if (catalog != null) {
                catalog.clear();
            }
        } catch (RuntimeException e) {
            logger.warn("Skipped evicting trains:catalog cache (cache unavailable): {}", e.getMessage());
        }
    }

    private void saveTrainIfMissing(TrainDto externalTrain) {
        if (externalTrain == null) return;
        saveTrainsIfMissingBatch(List.of(externalTrain));
    }

    private void saveTrainIfMissing(TrainRouteDto routeDto) {
        if (routeDto == null || routeDto.trainNumber() == null || routeDto.trainNumber().isBlank()) return;
        try {
            String num = routeDto.trainNumber().trim();
            var existingOpt = trainRepository.findByTrainNumber(num);
            if (existingOpt.isEmpty()) {
                String name = routeDto.trainName() != null ? routeDto.trainName().trim() : "Express";
                String type = routeDto.trainType() != null ? routeDto.trainType().trim() : "Express";
                Train train = new Train(
                        num,
                        name,
                        type,
                        determineCategory(name, type),
                        routeDto.sourceStation(),
                        routeDto.destinationStation(),
                        routeDto.distance(),
                        routeDto.duration(),
                        routeDto.runningDays() != null ? routeDto.runningDays() : "Daily",
                        routeDto.coachPosition()
                );
                trainRepository.save(train);
                logger.info("Auto-populated new train {} ({}) locally from route schedule", num, name);
            } else {
                Train train = existingOpt.get();
                boolean changed = false;

                // Auto-sync train name and type with RailRadar route schedule
                if (routeDto.trainName() != null && !routeDto.trainName().isBlank()
                        && !routeDto.trainName().trim().equalsIgnoreCase(train.getTrainName())) {
                    logger.info("Auto-updating train name for {} from route: '{}' -> '{}'",
                            num, train.getTrainName(), routeDto.trainName().trim());
                    train.setTrainName(routeDto.trainName().trim());
                    changed = true;
                }
                if (routeDto.trainType() != null && !routeDto.trainType().isBlank()
                        && !routeDto.trainType().trim().equalsIgnoreCase(train.getTrainType())) {
                    train.setTrainType(routeDto.trainType().trim());
                    train.setCategory(determineCategory(train.getTrainName(), train.getTrainType()));
                    changed = true;
                }

                if (routeDto.sourceStation() != null && !routeDto.sourceStation().isBlank()
                        && !routeDto.sourceStation().equalsIgnoreCase(train.getSourceStation())) {
                    logger.info("Auto-updating source station for train {} from route: '{}' -> '{}'",
                            num, train.getSourceStation(), routeDto.sourceStation());
                    train.setSourceStation(routeDto.sourceStation());
                    changed = true;
                }
                if (routeDto.destinationStation() != null && !routeDto.destinationStation().isBlank()
                        && !routeDto.destinationStation().equalsIgnoreCase(train.getDestinationStation())) {
                    logger.info("Auto-updating destination station for train {} from route: '{}' -> '{}'",
                            num, train.getDestinationStation(), routeDto.destinationStation());
                    train.setDestinationStation(routeDto.destinationStation());
                    changed = true;
                }
                if (routeDto.distance() != null && !routeDto.distance().equals(train.getDistance())) {
                    train.setDistance(routeDto.distance());
                    changed = true;
                }
                if (routeDto.duration() != null && !routeDto.duration().equals(train.getDuration())) {
                    train.setDuration(routeDto.duration());
                    changed = true;
                }
                if (routeDto.coachPosition() != null && !routeDto.coachPosition().equals(train.getCoachPosition())) {
                    train.setCoachPosition(routeDto.coachPosition());
                    changed = true;
                }
                if (changed) {
                    trainRepository.save(train);
                    evictCatalogCache();
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to auto-populate train from route: {}", e.getMessage());
        }
    }

    private void saveTrainIfMissingFromLive(TrainLiveStatusDto live) {
        if (live == null || live.trainNumber() == null || live.trainNumber().isBlank()) return;
        try {
            String num = live.trainNumber().trim();
            if (!trainRepository.existsByTrainNumber(num)) {
                String name = live.trainName() != null ? live.trainName().trim() : "Express";
                Train train = new Train(
                        num,
                        name,
                        "Express",
                        determineCategory(name, "Express"),
                        "",
                        "",
                        null,
                        null,
                        "Daily"
                );
                trainRepository.save(train);
                logger.info("Auto-populated new train {} ({}) locally from live status", num, name);
            }
        } catch (Exception e) {
            logger.warn("Failed to auto-populate train from live status: {}", e.getMessage());
        }
    }

    private String determineCategory(String trainName, String trainType) {
        return TrainCategoryHelper.determineCategory(null, trainName, trainType);
    }

    @Override
    @Cacheable(
            value = "train:details",
            key = "#trainNumber + '_' + (#journeyDate != null && !#journeyDate.isBlank() ? #journeyDate.trim() : 'default')",
            unless = "#result == null"
    )
    public TrainDto getTrainDetails(String trainNumber, String journeyDate) {
        if (journeyDate == null || journeyDate.isBlank()) {
            return loadTrainDetails(trainNumber);
        }
        logger.info("Retrieving details for train: {} with journeyDate: {}", trainNumber, journeyDate);
        TrainDto dto = railwayDataProvider.getTrainDetails(trainNumber, journeyDate);
        saveTrainIfMissing(dto);
        return dto;
    }

    @Override
    @Transactional
    @Cacheable(value = "train:details", key = "#trainNumber")
    public TrainDto getTrainDetails(String trainNumber) {
        return loadTrainDetails(trainNumber);
    }

    private TrainDto loadTrainDetails(String trainNumber) {
        logger.debug("Retrieving details for train: {}", trainNumber);
        TrainDto ext = null;
        // Verify with live RailRadar provider to heal any outdated train names or routes
        try {
            ext = railwayDataProvider.getTrainDetails(trainNumber);
            if (ext != null && ext.trainNumber() != null && !ext.trainNumber().isBlank()) {
                saveTrainIfMissing(ext);
            }
        } catch (Exception e) {
            logger.debug("Live RailRadar check for {} skipped: {}", trainNumber, e.getMessage());
        }

        final TrainDto alreadyFetched = (ext != null && ext.trainNumber() != null && !ext.trainNumber().isBlank()) ? ext : null;

        return trainRepository.findByTrainNumber(trainNumber)
                .map(this::mapToDto)
                .orElseGet(() -> {
                    if (alreadyFetched != null) {
                        return alreadyFetched;
                    }
                    logger.info("Train {} not found locally. Searching externally.", trainNumber);
                    TrainDto foundDto = railwayDataProvider.getTrainDetails(trainNumber);
                    saveTrainIfMissing(foundDto);
                    return foundDto;
                });
    }

    @Override
    @Cacheable(
            value = "train:route",
            key = "#trainNumber + '_' + (#journeyDate != null && !#journeyDate.isBlank() ? #journeyDate.trim() : 'default')",
            unless = "#result == null"
    )
    public TrainRouteDto getTrainRoute(String trainNumber, String journeyDate) {
        if (journeyDate == null || journeyDate.isBlank()) {
            return loadTrainRoute(trainNumber);
        }
        logger.info("Retrieving dynamic route for train: {} on date: {}", trainNumber, journeyDate);
        TrainRouteDto routeDto = railwayDataProvider.getTrainRoute(trainNumber, journeyDate);
        saveTrainIfMissing(routeDto);

        // Enrich halts and stop types from the local database using a single JOIN FETCH query
        if (routeDto != null && routeDto.stations() != null) {
            List<TrainStation> localStations = trainStationRepository.findByTrainNumberWithStationsOrderBySequenceNumberAsc(trainNumber);
            if (localStations != null && !localStations.isEmpty()) {
                Map<String, TrainStation> localByCode = new HashMap<>();
                for (TrainStation lh : localStations) {
                    if (lh.getStation() != null && lh.getStation().getStationCode() != null) {
                        localByCode.putIfAbsent(lh.getStation().getStationCode().trim().toUpperCase(), lh);
                    }
                }
                List<RouteStationDto> enrichedStations = routeDto.stations().stream()
                        .map(s -> {
                            String code = s.stationCode() != null ? s.stationCode().trim().toUpperCase() : "";
                            TrainStation localHalt = localByCode.get(code);
                            if (localHalt != null) {
                                boolean isHalt = Boolean.TRUE.equals(localHalt.getIsHalt());
                                String stopType = isHalt ? "STOPPING" : "PASS_THROUGH";
                                return new RouteStationDto(
                                        s.stationCode(),
                                        s.stationName(),
                                        s.sequenceNumber(),
                                        s.arrivalTime(),
                                        s.departureTime(),
                                        s.arrivalDay(),
                                        s.departureDay(),
                                        s.haltMinutes(),
                                        stopType,
                                        isHalt,
                                        s.latitude(),
                                        s.longitude(),
                                        s.distance(),
                                        s.speedToNextStationKmph()
                                );
                            }
                            return s;
                        })
                        .collect(Collectors.toList());

                return new TrainRouteDto(
                        routeDto.trainNumber(),
                        routeDto.trainName(),
                        routeDto.trainType(),
                        routeDto.sourceStation(),
                        routeDto.destinationStation(),
                        routeDto.distance(),
                        routeDto.duration(),
                        routeDto.runningDays(),
                        routeDto.coachPosition(),
                        enrichedStations
                );
            }
        }
        return routeDto;
    }

    @Override
    @Transactional
    @Cacheable(value = "train:route", key = "#trainNumber")
    public TrainRouteDto getTrainRoute(String trainNumber) {
        return loadTrainRoute(trainNumber);
    }

    private static final long CORRUPT_ROUTE_RETRY_COOLDOWN_MS = 60 * 60 * 1000L;
    private final Map<String, Long> corruptRouteRetryAfterMs = new ConcurrentHashMap<>();

    private TrainRouteDto loadTrainRoute(String trainNumber) {
        logger.debug("Retrieving route for train: {}", trainNumber);

        // Ensure the Train entity exists locally first
        Train train = trainRepository.findByTrainNumber(trainNumber)
                .orElseGet(() -> {
                    TrainDto details = loadTrainDetails(trainNumber);
                    return trainRepository.findByTrainNumber(details.trainNumber())
                            .orElseThrow(() -> new ResourceNotFoundException("Train not found: " + trainNumber));
                });

        List<TrainStation> cachedRoute = trainStationRepository.findByTrainNumberWithStationsOrderBySequenceNumberAsc(trainNumber);

        if (!cachedRoute.isEmpty()) {
            boolean corrupted = isCorruptedOrStubRoute(train, cachedRoute);
            long now = System.currentTimeMillis();
            if (corrupted && now >= corruptRouteRetryAfterMs.getOrDefault(trainNumber, 0L)) {
                putBoundedRetryAfter(corruptRouteRetryAfterMs, trainNumber, now + CORRUPT_ROUTE_RETRY_COOLDOWN_MS);
                try {
                    logger.info("Detected stale/stub DB route for {} ({} stops, dest={}); refreshing from provider.",
                            trainNumber, cachedRoute.size(), train.getDestinationStation());
                    TrainRouteDto refreshed = railwayDataProvider.getTrainRoute(trainNumber);
                    if (refreshed != null && refreshed.stations() != null && !refreshed.stations().isEmpty()) {
                        double newLastDist = refreshed.stations().get(refreshed.stations().size() - 1).distance() != null
                                ? refreshed.stations().get(refreshed.stations().size() - 1).distance() : 0.0;
                        if (refreshed.stations().size() > cachedRoute.size() || newLastDist > 0.0) {
                            trainStationRepository.deleteAll(cachedRoute);
                            if (entityManager != null) entityManager.flush();
                            persistRouteStationsBatched(train, refreshed.stations());
                            if (newLastDist > 0.0 && (train.getDistance() == null || train.getDistance() <= 0)) {
                                train.setDistance((int) Math.round(newLastDist));
                                trainRepository.save(train);
                            }
                            return refreshed;
                        }
                    }
                } catch (Exception e) {
                    logger.warn("Failed refreshing stub DB route for {}: {}", trainNumber, e.getMessage());
                }
            }

            logger.debug("Serving cached route for train {}", trainNumber);
            List<RouteStationDto> stations = cachedRoute.stream()
                    .map(ts -> new RouteStationDto(
                            ts.getStation().getStationCode(),
                            ts.getStation().getStationName(),
                            ts.getSequenceNumber(),
                            ts.getArrivalTime(),
                            ts.getDepartureTime(),
                            ts.getArrivalDay(),
                            ts.getDepartureDay(),
                            ts.getHaltMinutes(),
                            ts.getStopType(),
                            ts.getIsHalt(),
                            ts.getStation().getLatitude(),
                            ts.getStation().getLongitude(),
                            ts.getDistance(),
                            ts.getSpeedToNextStationKmph()
                    ))
                    .collect(Collectors.toList());

            return new TrainRouteDto(
                    train.getTrainNumber(),
                    normalizeTrainName(train.getTrainName()),
                    train.getTrainType(),
                    train.getSourceStation(),
                    train.getDestinationStation(),
                    train.getDistance(),
                    train.getDuration(),
                    train.getRunningDays(),
                    train.getCoachPosition(),
                    stations
            );
        }

        logger.info("Route cache miss for train {}. Loading route externally.", trainNumber);
        TrainRouteDto externalRoute = railwayDataProvider.getTrainRoute(trainNumber);
        if (externalRoute != null && externalRoute.stations() != null && !externalRoute.stations().isEmpty()) {
            persistRouteStationsBatched(train, externalRoute.stations());
        }
        return externalRoute;
    }

    private static boolean isCorruptedOrStubRoute(Train train, List<TrainStation> cachedRoute) {
        if (cachedRoute == null || cachedRoute.size() < 2) return true;
        TrainStation last = cachedRoute.get(cachedRoute.size() - 1);
        double lastDist = last.getDistance() != null ? last.getDistance() : 0.0;
        if (lastDist <= 0.0) return true;
        String destCode = train.getDestinationStation() != null ? train.getDestinationStation().trim().toUpperCase() : "";
        String lastCode = (last.getStation() != null && last.getStation().getStationCode() != null)
                ? last.getStation().getStationCode().trim().toUpperCase() : "";
        return cachedRoute.size() <= 15 && !destCode.isEmpty() && !destCode.contains(" ")
                && !lastCode.isEmpty() && !destCode.equals(lastCode);
    }

    private static String normalizeTrainName(String name) {
        if (name == null) return null;
        return name.trim().replaceFirst("(?i)^da-gama\\b", "Vasco-da-Gama");
    }

    private void persistRouteStationsBatched(Train train, List<RouteStationDto> stationDtos) {
        Set<String> codes = new LinkedHashSet<>();
        for (RouteStationDto dto : stationDtos) {
            if (dto.stationCode() != null && !dto.stationCode().isBlank()) {
                codes.add(dto.stationCode().trim().toUpperCase());
            }
        }
        if (codes.isEmpty()) {
            return;
        }

        // 1 SQL SELECT for all stations on the route
        Map<String, Station> stationByCode = new HashMap<>();
        List<Station> existingStations = stationRepository.findByStationCodeIn(codes);
        if (existingStations != null) {
            for (Station st : existingStations) {
                if (st.getStationCode() != null) {
                    stationByCode.put(st.getStationCode().trim().toUpperCase(), st);
                }
            }
        }

        List<Station> stationsToSave = new ArrayList<>();
        Map<String, Station> pendingNewByCode = new HashMap<>();
        for (RouteStationDto stationDto : stationDtos) {
            if (stationDto.stationCode() == null || stationDto.stationCode().isBlank()) continue;
            String code = stationDto.stationCode().trim().toUpperCase();
            Station station = stationByCode.get(code);
            if (station == null) {
                station = new Station(
                        code,
                        stationDto.stationName() != null ? stationDto.stationName() : code,
                        "", "", stationDto.latitude(), stationDto.longitude()
                );
                stationByCode.put(code, station);
                pendingNewByCode.put(code, station);
                stationsToSave.add(station);
            } else if (hasRealCoordinates(stationDto.latitude(), stationDto.longitude())
                    && !hasRealCoordinates(station.getLatitude(), station.getLongitude())) {
                station.setLatitude(stationDto.latitude());
                station.setLongitude(stationDto.longitude());
                if (pendingNewByCode.get(code) == null) {
                    stationsToSave.add(station);
                }
            }
        }

        if (!stationsToSave.isEmpty()) {
            List<Station> saved = stationRepository.saveAll(stationsToSave);
            if (saved != null) {
                for (Station st : saved) {
                    if (st.getStationCode() != null) {
                        stationByCode.put(st.getStationCode().trim().toUpperCase(), st);
                    }
                }
            }
        }

        List<TrainStation> trainStations = new ArrayList<>(stationDtos.size());
        for (RouteStationDto stationDto : stationDtos) {
            if (stationDto.stationCode() == null || stationDto.stationCode().isBlank()) continue;
            Station station = stationByCode.get(stationDto.stationCode().trim().toUpperCase());
            if (station == null) continue;
            trainStations.add(new TrainStation(
                    train,
                    station,
                    stationDto.sequenceNumber() != null ? stationDto.sequenceNumber() : 0,
                    stationDto.arrivalTime(),
                    stationDto.departureTime(),
                    stationDto.arrivalDay() != null ? stationDto.arrivalDay() : 0,
                    stationDto.departureDay() != null ? stationDto.departureDay() : 0,
                    stationDto.haltMinutes() != null ? stationDto.haltMinutes() : 0,
                    stationDto.stopType() != null ? stationDto.stopType() : "STOPPING",
                    stationDto.isHalt() != null ? stationDto.isHalt() : true,
                    stationDto.distance() != null ? stationDto.distance() : 0.0,
                    stationDto.speedToNextStationKmph() != null ? stationDto.speedToNextStationKmph() : 0.0
            ));
        }

        if (trainStations.isEmpty()) {
            return;
        }

        if (entityManager != null && train.getId() != null && trainStations.stream().allMatch(ts -> ts.getStation().getId() != null)) {
            insertTrainStationsMultiRow(trainStations);
        } else {
            trainStationRepository.saveAll(trainStations);
        }
    }

    private void insertTrainStationsMultiRow(List<TrainStation> rows) {
        final int chunkSize = 100;
        for (int start = 0; start < rows.size(); start += chunkSize) {
            int end = Math.min(start + chunkSize, rows.size());
            List<TrainStation> chunk = rows.subList(start, end);

            StringBuilder sql = new StringBuilder(
                    "INSERT INTO train_stations " +
                    "(train_id, station_id, sequence_number, arrival_time, departure_time, " +
                    "arrival_day, departure_day, halt_minutes, stop_type, is_halt, distance, speed_to_next_station_kmph) VALUES "
            );
            List<Object> params = new ArrayList<>(chunk.size() * 12);
            int p = 1;
            for (int i = 0; i < chunk.size(); i++) {
                TrainStation ts = chunk.get(i);
                if (i > 0) sql.append(", ");
                sql.append('(');
                sql.append('?').append(p++).append(", ");
                params.add(ts.getTrain().getId());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getStation().getId());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getSequenceNumber());
                if (ts.getArrivalTime() != null) {
                    sql.append('?').append(p++).append(", ");
                    params.add(java.sql.Time.valueOf(ts.getArrivalTime()));
                } else {
                    sql.append("NULL, ");
                }
                if (ts.getDepartureTime() != null) {
                    sql.append('?').append(p++).append(", ");
                    params.add(java.sql.Time.valueOf(ts.getDepartureTime()));
                } else {
                    sql.append("NULL, ");
                }
                sql.append('?').append(p++).append(", ");
                params.add(ts.getArrivalDay());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getDepartureDay());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getHaltMinutes());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getStopType());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getIsHalt());
                sql.append('?').append(p++).append(", ");
                params.add(ts.getDistance());
                sql.append('?').append(p++);
                params.add(ts.getSpeedToNextStationKmph());
                sql.append(')');
            }

            Query query = entityManager.createNativeQuery(sql.toString());
            for (int i = 0; i < params.size(); i++) {
                query.setParameter(i + 1, params.get(i));
            }
            query.executeUpdate();
        }
    }

    @Override
    @Cacheable(value = "train:live", key = "#trainNumber + '_' + (#journeyDate != null && !#journeyDate.isBlank() ? #journeyDate.trim() : 'current')", sync = true)
    public TrainLiveStatusDto getTrainLiveStatus(String trainNumber, String journeyDate) {
        if (journeyDate == null || journeyDate.isBlank()) {
            return getTrainLiveStatus(trainNumber);
        }
        TrainLiveStatusDto status = railwayDataProvider.getTrainLiveStatus(trainNumber, journeyDate.trim());
        if (status != null && status.startDate() != null && !status.startDate().isBlank()) {
            String normReq = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(journeyDate);
            String normResp = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(status.startDate());
            if (normReq != null && normResp != null && !normReq.equals(normResp)) {
                logger.warn("Live status startDate mismatch for train {}: requested journeyDate {}, but provider returned rake starting on {}",
                        trainNumber, journeyDate, status.startDate());
                throw new ResourceNotFoundException("No running rake found for train " + trainNumber + " with journey date " + journeyDate
                        + " (provider returned active rake for " + status.startDate() + ")");
            }
        }
        status = enrichLiveStatusWithDisruptions(status, trainNumber, journeyDate.trim());
        saveTrainIfMissingFromLive(status);
        crossWarmLiveCache(journeyDate.trim(), status);
        return status;
    }

    @Override
    @Cacheable(value = "train:live", key = "#trainNumber + '_current'", sync = true)
    public TrainLiveStatusDto getTrainLiveStatus(String trainNumber) {
        logger.debug("Retrieving live status for train: {}", trainNumber);
        TrainLiveStatusDto status = railwayDataProvider.getTrainLiveStatus(trainNumber);
        status = enrichLiveStatusWithDisruptions(status, trainNumber, null);
        saveTrainIfMissingFromLive(status);
        crossWarmLiveCache(null, status);
        return status;
    }

    @Override
    public TrainLiveStatusDto getTrainLiveStatus(String trainNumber, String journeyDate, boolean forceRefresh) {
        String cleanDate = (journeyDate != null && !journeyDate.isBlank()) ? journeyDate.trim() : null;
        if (!forceRefresh) {
            return cleanDate == null
                    ? getTrainLiveStatus(trainNumber)
                    : getTrainLiveStatus(trainNumber, cleanDate);
        }
        logger.debug("Force-refreshing live status for train: {} (journeyDate={})", trainNumber, cleanDate);
        TrainLiveStatusDto status = cleanDate == null
                ? railwayDataProvider.getTrainLiveStatus(trainNumber)
                : railwayDataProvider.getTrainLiveStatus(trainNumber, cleanDate);
        if (cleanDate != null && status != null && status.startDate() != null && !status.startDate().isBlank()) {
            String normReq = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(cleanDate);
            String normResp = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(status.startDate());
            if (normReq != null && normResp != null && !normReq.equals(normResp)) {
                logger.warn("Live status startDate mismatch for train {}: requested journeyDate {}, but provider returned rake starting on {}",
                        trainNumber, cleanDate, status.startDate());
                throw new ResourceNotFoundException("No running rake found for train " + trainNumber + " with journey date " + cleanDate
                        + " (provider returned active rake for " + status.startDate() + ")");
            }
        }
        status = enrichLiveStatusWithDisruptions(status, trainNumber, cleanDate);
        saveTrainIfMissingFromLive(status);
        if (cacheManager != null && status != null) {
            try {
                var cache = cacheManager.getCache("train:live");
                if (cache != null) {
                    String key = trainNumber + "_" + (cleanDate != null ? cleanDate : "current");
                    cache.put(key, status);
                }
            } catch (Exception e) {
                logger.debug("Failed updating train:live cache on forceRefresh for {}: {}", trainNumber, e.getMessage());
            }
        }
        crossWarmLiveCache(cleanDate, status);
        return status;
    }

    /**
     * Shares a fresh upstream RailRadar live response between <train>_current and today's
     * <train>_<startDate> cache entries via putIfAbsent so mobile alarms and schedulers avoid duplicate fetches
     * without overwriting distinct multi-rake start dates.
     */
    private void crossWarmLiveCache(String requestedJourneyDate, TrainLiveStatusDto status) {
        if (cacheManager == null || status == null || status.trainNumber() == null || status.trainNumber().isBlank()) {
            return;
        }
        try {
            Cache liveCache = cacheManager.getCache("train:live");
            if (liveCache == null) {
                return;
            }
            String trainNum = status.trainNumber().trim();
            String startDate = status.startDate() != null ? status.startDate().trim() : "";
            if (requestedJourneyDate == null) {
                if (!startDate.isEmpty()) {
                    liveCache.putIfAbsent(trainNum + "_" + startDate, status);
                }
            } else {
                String todayIst = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
                if (!startDate.isEmpty() && todayIst.equals(startDate) && todayIst.equals(requestedJourneyDate)) {
                    liveCache.putIfAbsent(trainNum + "_current", status);
                }
            }
        } catch (RuntimeException e) {
            logger.debug("Skipped live cache cross-warming for {}: {}", status.trainNumber(), e.getMessage());
        }
    }

    TrainLiveStatusDto enrichLiveStatusWithDisruptions(
            TrainLiveStatusDto status,
            String trainNumber,
            String requestedJourneyDate) {
        if (status == null || trainDisruptionService == null || trainNumber == null || trainNumber.isBlank()) {
            return status;
        }
        try {
            String normTargetNum = trainNumber.trim();
            String refDate = (requestedJourneyDate != null && !requestedJourneyDate.isBlank())
                    ? requestedJourneyDate
                    : status.startDate();

            TrainExceptionDTO matched = trainDisruptionService
                    .findDisruptionForTrainOnDate(normTargetNum, refDate)
                    .orElse(null);

            if (matched == null) {
                List<TrainExceptionDTO> allExceptions = trainDisruptionService.getExceptions("ALL");
                if (allExceptions != null && !allExceptions.isEmpty()) {
                    String targetIso = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(refDate);
                    for (TrainExceptionDTO ex : allExceptions) {
                        if (ex == null || ex.trainNumber() == null || !ex.trainNumber().trim().equalsIgnoreCase(normTargetNum)) {
                            continue;
                        }
                        String exIso = com.example.railtracker.service.DisruptionLookupHelper.normalizeIsoDate(ex.startDate());
                        if (targetIso == null || exIso == null || !targetIso.equals(exIso)) {
                            continue;
                        }
                        matched = ex;
                        break;
                    }
                }
            }

            if (matched == null) {
                return status;
            }

            String typeRaw = (matched.primaryType() != null ? matched.primaryType()
                    : (matched.status() != null ? matched.status() : "")).toUpperCase();
            String msgRaw = matched.message() != null ? matched.message() : "";
            String msgUpper = msgRaw.toUpperCase();

            String fullDisText = typeRaw + " " + msgUpper;
            boolean exPartial = fullDisText.contains("PARTIAL")
                    || fullDisText.contains("SHORT TERMINAT")
                    || fullDisText.contains("SHORT-TERMINAT")
                    || fullDisText.contains("SHORT ORIGINAT")
                    || fullDisText.contains("SHORT-ORIGINAT");
            boolean exCancelled = !exPartial && fullDisText.contains("CANCEL");
            boolean exDiverted = typeRaw.contains("DIVERT") || msgUpper.contains("DIVERT");
            boolean exRescheduled = typeRaw.contains("RESCHED") || msgUpper.contains("RESCHED");

            if (exCancelled && hasConfirmedLiveMovement(status)) {
                boolean cleared = trainDisruptionService.clearStaleCancellationIfReinstated(normTargetNum, matched.startDate());
                if (cleared) {
                    logger.info("Reinstated active train {} ({}) confirmed by live telemetry; ignoring stale CANCELLED record",
                            normTargetNum, matched.startDate());
                    return status;
                }
            }

            boolean mergedCancelled = Boolean.TRUE.equals(status.isCancelled()) || exCancelled;
            boolean mergedDiverted = Boolean.TRUE.equals(status.isDiverted()) || exDiverted;
            boolean mergedRescheduled = Boolean.TRUE.equals(status.isRescheduled()) || exRescheduled;

            String mergedMessage = (status.disruptionMessage() != null && !status.disruptionMessage().isBlank())
                    ? status.disruptionMessage()
                    : (!msgRaw.isBlank() ? msgRaw : status.disruptionMessage());

            if (mergedCancelled == Boolean.TRUE.equals(status.isCancelled())
                    && mergedDiverted == Boolean.TRUE.equals(status.isDiverted())
                    && mergedRescheduled == Boolean.TRUE.equals(status.isRescheduled())
                    && Objects.equals(mergedMessage, status.disruptionMessage())) {
                return status;
            }

            return new TrainLiveStatusDto(
                    status.trainNumber(),
                    status.trainName(),
                    status.runStatus(),
                    status.currentStationCode(),
                    status.currentStationName(),
                    status.nextStationCode(),
                    status.nextStationName(),
                    status.delayMinutes(),
                    status.latitude(),
                    status.longitude(),
                    status.speed(),
                    status.bearing(),
                    status.routeProgress(),
                    status.lastLocationInfo(),
                    status.lastUpdatedAt(),
                    status.stations(),
                    mergedCancelled,
                    mergedDiverted,
                    mergedRescheduled,
                    mergedMessage,
                    status.skippedStations(),
                    status.startDate()
            );
        } catch (Exception e) {
            logger.debug("Disruption cross-check skipped for {}: {}", trainNumber, e.getMessage());
            return status;
        }
    }

    /**
     * Returns true only when authoritative live telemetry proves the train actually started running
     * on this rake date (never true for "not-started" or cancelled responses), so stale CANCELLED
     * archive entries self-heal safely when Indian Railways reinstates a train.
     */
    private static boolean hasConfirmedLiveMovement(TrainLiveStatusDto status) {
        if (status == null || Boolean.TRUE.equals(status.isCancelled())) {
            return false;
        }
        String runUpper = status.runStatus() != null
                ? status.runStatus().trim().toUpperCase().replace('-', '_').replace(' ', '_')
                : "";
        if (!runUpper.contains("CANCEL") && !runUpper.contains("NOT_START") && !runUpper.contains("YET_TO_START")
                && (runUpper.contains("RUNNING") || runUpper.contains("AT_STATION") || runUpper.contains("ARRIV")
                || runUpper.contains("DEPART") || runUpper.contains("COMPLET") || runUpper.contains("REACH"))) {
            return true;
        }
        if (status.stations() != null) {
            for (TrainLiveStatusDto.StationStatusDto ls : status.stations()) {
                if (ls == null || Boolean.TRUE.equals(ls.isPredicted())) continue;
                String st = ls.status() != null ? ls.status().trim().toUpperCase().replace('-', '_').replace(' ', '_') : "";
                if (!st.contains("CANCEL") && ("ARRIVED".equals(st) || "DEPARTED".equals(st) || "AT_STATION".equals(st))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasRealCoordinates(Double latitude, Double longitude) {
        return latitude != null && longitude != null && (latitude != 0.0 || longitude != 0.0);
    }
    private List<TrainDto> mapToDtos(List<Train> trains) {
        if (trains == null || trains.isEmpty()) return List.of();
        List<String> tokens = new ArrayList<>(trains.size() * 2);
        for (Train t : trains) {
            if (t != null) {
                tokens.add(t.getSourceStation());
                tokens.add(t.getDestinationStation());
            }
        }
        Map<String, String> preloaded = preloadStationDisplayNames(tokens);
        List<TrainDto> result = new ArrayList<>(trains.size());
        for (Train t : trains) {
            if (t != null) {
                result.add(mapToDto(t, preloaded));
            }
        }
        return result;
    }

    private Map<String, String> preloadStationDisplayNames(Collection<String> rawTokens) {
        if (rawTokens == null || rawTokens.isEmpty()) return Map.of();
        Set<String> codes = new LinkedHashSet<>();
        for (String token : rawTokens) {
            if (token != null) {
                String clean = token.trim();
                if (clean.matches("^[A-Za-z0-9]{1,6}$")) {
                    codes.add(clean.toUpperCase());
                }
            }
        }
        if (codes.isEmpty()) return Map.of();

        Map<String, String> map = new HashMap<>();
        if (codes.size() == 1) {
            String onlyCode = codes.iterator().next();
            stationRepository.findByStationCode(onlyCode)
                    .ifPresent(s -> map.put(onlyCode, formatStationDisplayName(s.getStationName(), s.getStationCode())));
            return map;
        }

        List<Station> matched = stationRepository.findByStationCodeIn(codes);
        if (matched != null) {
            for (Station s : matched) {
                if (s != null && s.getStationCode() != null) {
                    String upper = s.getStationCode().trim().toUpperCase();
                    map.put(upper, formatStationDisplayName(s.getStationName(), s.getStationCode()));
                }
            }
        }
        return map;
    }

    private TrainDto mapToDto(Train train) {
        return mapToDto(train, null);
    }

    private TrainDto mapToDto(Train train, Map<String, String> preloadedStationNames) {
        String effectiveRake = normalizeExplicitRakeType(train.getRakeType());
        if (effectiveRake == null) {
            effectiveRake = inferRakeType(null, train.getCoachPosition(), List.of(), train.getTrainName(), train.getTrainType());
        }
        return new TrainDto(
                train.getTrainNumber(),
                train.getTrainName(),
                train.getTrainType(),
                train.getCategory(),
                resolveStationName(train.getSourceStation(), preloadedStationNames),
                resolveStationName(train.getDestinationStation(), preloadedStationNames),
                train.getDistance(),
                train.getDuration(),
                train.getRunningDays(),
                train.getActive(),
                train.getCoachPosition(),
                effectiveRake
        );
    }

    private String resolveStationName(String codeOrName) {
        return resolveStationName(codeOrName, null);
    }

    private String resolveStationName(String codeOrName, Map<String, String> preloadedStationNames) {
        if (codeOrName == null || codeOrName.isBlank()) {
            return codeOrName;
        }
        String clean = codeOrName.trim();
        // If it's a 1-6 letter station code like SC, R, COA, LPI, NDLS, MAS, BZA
        if (clean.matches("^[A-Za-z0-9]{1,6}$")) {
            String upper = clean.toUpperCase();
            if (preloadedStationNames != null) {
                return preloadedStationNames.getOrDefault(upper, clean);
            }
            return stationRepository.findByStationCode(upper)
                    .map(s -> formatStationDisplayName(s.getStationName(), s.getStationCode()))
                    .orElse(clean);
        }
        return clean;
    }

    private String formatStationDisplayName(String rawName, String code) {
        if (rawName == null || rawName.isBlank()) return code;
        String titleCased = toTitleCase(rawName.trim());
        if (titleCased.toUpperCase().endsWith("(" + code.toUpperCase() + ")")) {
            return titleCased;
        }
        return titleCased + " (" + code.toUpperCase() + ")";
    }

    private String toTitleCase(String text) {
        if (text == null || text.isBlank()) return text;
        String[] words = text.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String word = words[i];
            if (word.isEmpty()) continue;
            if (word.equalsIgnoreCase("JN") || word.equalsIgnoreCase("JN.")) {
                sb.append("Jn");
            } else if (word.equalsIgnoreCase("CANTT") || word.equalsIgnoreCase("CANTT.")) {
                sb.append("Cantt");
            } else if (word.equalsIgnoreCase("SF") || word.equalsIgnoreCase("EXP")) {
                sb.append(word.toUpperCase());
            } else {
                sb.append(Character.toUpperCase(word.charAt(0)));
                if (word.length() > 1) {
                    sb.append(word.substring(1).toLowerCase());
                }
            }
            if (i < words.length - 1) {
                sb.append(" ");
            }
        }
        return sb.toString();
    }

    @Override
    @Cacheable(value = "train:delay", key = "#trainNumber")
    public TrainDelayReportDTO getTrainDelayReport(String trainNumber) {
        logger.debug("Retrieving delay report for train: {}", trainNumber);
        return railwayDataProvider.getTrainDelayReport(trainNumber);
    }

    @Override
    @Cacheable(value = "train:fare", key = "#trainNumber + '_' + #source + '_' + #destination")
    public TrainFareDTO getTrainFare(String trainNumber, String source, String destination) {
        logger.debug("Retrieving fare for train: {} from {} to {}", trainNumber, source, destination);
        return railwayDataProvider.getTrainFare(trainNumber, source, destination);
    }

    @Override
    @Cacheable(value = "trains:between", key = "#from + '_' + #to + '_' + (#date != null ? #date : 'today')")
    public List<TrainBetweenStationsDto> getTrainsBetween(String from, String to, String date) {
        logger.debug("Retrieving trains between {} and {} on date {}", from, to, date);
        return railwayDataProvider.getTrainsBetweenStations(from, to, date);
    }

    @Override
    @Transactional
    public CoachCompositionDto getTrainCoaches(String trainNumber, boolean forceRefresh) {
        String cleanNum = trainNumber != null ? trainNumber.trim() : "";
        if (cleanNum.isEmpty()) {
            return null;
        }
        Train train = trainRepository.findByTrainNumber(cleanNum).orElse(null);

        if (!forceRefresh && train != null && isDbCoachSnapshotFresh(train)) {
            CoachCompositionDto fromDb = deserializeCoachesFromDb(train, null, null, null, null, "database");
            if (fromDb != null) {
                return fromDb;
            }
        }

        if (!forceRefresh) {
            Long lastMiss = missingCoachesCooldownMs.get(cleanNum);
            if (lastMiss != null && (System.currentTimeMillis() - lastMiss) < coachMissingCooldownMs) {
                if (train != null) {
                    CoachCompositionDto staleDb = deserializeCoachesFromDb(train, null, null, null, null, "database-fallback");
                    if (staleDb != null) return staleDb;
                }
                return buildEmptyCoachFallback(cleanNum, train, null, null);
            }
        }

        CoachCompositionDto upstream = railwayDataProvider.getTrainCoaches(cleanNum);
        if (upstream != null && hasUsableCoachData(upstream)) {
            missingCoachesCooldownMs.remove(cleanNum);
            CoachCompositionDto normalized = enrichAndNormalizeComposition(upstream, train, "railradar");
            persistCoachCompositionToTrain(train, cleanNum, normalized);
            return normalized;
        }

        putBoundedCooldown(missingCoachesCooldownMs, cleanNum, System.currentTimeMillis(), coachMissingCooldownMs);
        if (train != null) {
            CoachCompositionDto staleDb = deserializeCoachesFromDb(train, null, null, null, null, "database-fallback");
            if (staleDb != null) {
                return staleDb;
            }
        }
        return buildEmptyCoachFallback(cleanNum, train, null, null);
    }

    @Override
    @Transactional
    @Cacheable(
            value = "train:coaches:station",
            key = "#trainNumber.trim() + '_' + #stationCode.trim().toUpperCase()",
            condition = "!#forceRefresh",
            unless = "#result == null"
    )
    public CoachCompositionDto getTrainCoachesAtStation(String trainNumber, String stationCode, boolean forceRefresh) {
        String cleanNum = trainNumber != null ? trainNumber.trim() : "";
        String cleanStn = stationCode != null ? stationCode.trim().toUpperCase() : "";
        if (cleanNum.isEmpty()) return null;
        if (cleanStn.isEmpty()) return getTrainCoaches(cleanNum, forceRefresh);

        Train train = trainRepository.findByTrainNumber(cleanNum).orElse(null);

        // 1. Check 30-day per-(train + station) snapshot in PostgreSQL first (0 RailRadar calls)
        if (!forceRefresh && train != null) {
            CoachCompositionDto fromStationDb = findStationCoachesInDb(train, cleanStn, true, "database-station");
            if (fromStationDb != null) {
                return fromStationDb;
            }
        }

        // 2. Avoid repeated upstream retries on stations without upstream reversal/platform data
        String stationCooldownKey = cleanNum + "_" + cleanStn;
        if (!forceRefresh) {
            Long lastMiss = missingStationCoachesCooldownMs.get(stationCooldownKey);
            if (lastMiss != null && (System.currentTimeMillis() - lastMiss) < coachMissingCooldownMs) {
                return fallbackToStaleStationOrBase(train, cleanNum, cleanStn);
            }
        }

        // 3. First fetch (or >30d / manual forceRefresh): query RailRadar once and persist in DB
        CoachCompositionDto upstream = railwayDataProvider.getTrainCoachesAtStation(cleanNum, cleanStn);
        if (upstream != null && hasUsableCoachData(upstream)) {
            missingStationCoachesCooldownMs.remove(stationCooldownKey);
            CoachCompositionDto normalized = enrichAndNormalizeComposition(upstream, train, "railradar");
            persistStationCoachCompositionToTrain(train, cleanNum, cleanStn, normalized);
            return normalized;
        }

        putBoundedCooldown(missingStationCoachesCooldownMs, stationCooldownKey, System.currentTimeMillis(), coachMissingCooldownMs);
        return fallbackToStaleStationOrBase(train, cleanNum, cleanStn);
    }

    private CoachCompositionDto fallbackToStaleStationOrBase(Train train, String trainNumber, String stationCode) {
        if (train != null) {
            CoachCompositionDto staleStation = findStationCoachesInDb(train, stationCode, false, "database-station-fallback");
            if (staleStation != null) {
                return staleStation;
            }
        }
        CoachCompositionDto base = getTrainCoaches(trainNumber, false);
        if (base == null) return null;
        return new CoachCompositionDto(
                base.trainNumber(),
                base.trainName(),
                base.rakeType(),
                base.rakeTypeInferred(),
                base.totalCoaches(),
                base.coachPosition(),
                base.summary(),
                base.coaches(),
                stationCode,
                base.stationName(),
                base.platform(),
                false,
                base.updatedAt(),
                base.source() + "-fallback"
        );
    }

    private boolean isTimestampFreshWithinCoachWindow(Instant updatedAt) {
        if (updatedAt == null) return false;
        Instant cutoff = Instant.now().minus(Math.max(1L, coachRefreshDays), ChronoUnit.DAYS);
        return updatedAt.isAfter(cutoff);
    }

    private boolean isDbCoachSnapshotFresh(Train train) {
        if (train.getCoachUpdatedAt() == null) return false;
        boolean hasContent = (train.getCoachesJson() != null && !train.getCoachesJson().isBlank())
                || (train.getCoachPosition() != null && !train.getCoachPosition().isBlank());
        if (!hasContent) return false;
        return isTimestampFreshWithinCoachWindow(train.getCoachUpdatedAt());
    }

    private boolean hasUsableCoachData(CoachCompositionDto dto) {
        if (dto == null) return false;
        boolean hasList = dto.coaches() != null && !dto.coaches().isEmpty();
        boolean hasStr = dto.coachPosition() != null && !dto.coachPosition().isBlank();
        return hasList || hasStr;
    }

    private CoachCompositionDto enrichAndNormalizeComposition(CoachCompositionDto raw, Train train, String source) {
        String tName = (raw.trainName() != null && !raw.trainName().isBlank())
                ? raw.trainName()
                : (train != null ? train.getTrainName() : null);
        String tType = train != null ? train.getTrainType() : null;

        String explicit = normalizeExplicitRakeType(raw.rakeType());
        boolean inferred = false;
        String effectiveRake = explicit;
        if (effectiveRake == null) {
            effectiveRake = inferRakeType(raw.rakeType(), raw.coachPosition(), raw.coaches(), tName, tType);
            inferred = (effectiveRake != null);
        }

        List<CoachCompositionDto.CoachItemDto> items = raw.coaches();
        if ((items == null || items.isEmpty()) && raw.coachPosition() != null && !raw.coachPosition().isBlank()) {
            items = buildCoachItemsFromPositionString(raw.coachPosition(), effectiveRake);
        }

        String posStr = raw.coachPosition();
        if ((posStr == null || posStr.isBlank()) && items != null && !items.isEmpty()) {
            posStr = items.stream().map(CoachCompositionDto.CoachItemDto::code).collect(Collectors.joining("-"));
        }

        Integer total = raw.totalCoaches() != null ? raw.totalCoaches() : (items != null ? items.size() : 0);

        return new CoachCompositionDto(
                raw.trainNumber(),
                tName,
                effectiveRake,
                inferred,
                total,
                posStr,
                raw.summary() != null ? raw.summary() : Map.of(),
                items != null ? items : List.of(),
                raw.stationCode(),
                raw.stationName(),
                raw.platform(),
                raw.reversal(),
                raw.updatedAt() != null ? raw.updatedAt() : Instant.now(),
                source
        );
    }

    private void persistCoachCompositionToTrain(Train train, String trainNumber, CoachCompositionDto dto) {
        if (train == null || dto == null) return;
        try {
            applyBaseCoachFieldsToTrain(train, dto);
            trainRepository.save(train);
            evictTrainDetailsCache(trainNumber);
        } catch (Exception e) {
            logger.warn("Failed saving coach composition to PostgreSQL for train {}: {}", trainNumber, e.getMessage());
        }
    }

    private void applyBaseCoachFieldsToTrain(Train train, CoachCompositionDto dto) throws Exception {
        if (dto.coachPosition() != null && !dto.coachPosition().isBlank()) {
            String trimmedPos = dto.coachPosition().length() > 500
                    ? dto.coachPosition().substring(0, 500)
                    : dto.coachPosition();
            train.setCoachPosition(trimmedPos);
        }
        if (dto.rakeType() != null && !dto.rakeType().isBlank()) {
            train.setRakeType(dto.rakeType());
        }
        train.setCoachesJson(coachObjectMapper.writeValueAsString(dto));
        train.setCoachUpdatedAt(Instant.now());
    }

    private Map<String, CoachCompositionDto> parseStationCoachesMap(Train train) {
        if (train == null || train.getStationCoachesJson() == null || train.getStationCoachesJson().isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, CoachCompositionDto> parsed = coachObjectMapper.readValue(
                    train.getStationCoachesJson(),
                    new TypeReference<Map<String, CoachCompositionDto>>() {}
            );
            return parsed != null ? new LinkedHashMap<>(parsed) : new LinkedHashMap<>();
        } catch (Exception e) {
            logger.debug("Could not deserialize stationCoachesJson for {}: {}", train.getTrainNumber(), e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    private CoachCompositionDto findStationCoachesInDb(
            Train train, String stationCode, boolean requireFresh, String source) {
        Map<String, CoachCompositionDto> map = parseStationCoachesMap(train);
        CoachCompositionDto stored = map.get(stationCode);
        if (stored == null || !hasUsableCoachData(stored)) {
            return null;
        }
        if (requireFresh && !isTimestampFreshWithinCoachWindow(stored.updatedAt())) {
            return null;
        }
        String rake = normalizeExplicitRakeType(train.getRakeType() != null ? train.getRakeType() : stored.rakeType());
        boolean inferred = stored.rakeTypeInferred();
        if (rake == null) {
            rake = inferRakeType(null, stored.coachPosition(), stored.coaches(), train.getTrainName(), train.getTrainType());
            inferred = rake != null;
        }
        return new CoachCompositionDto(
                train.getTrainNumber(),
                train.getTrainName(),
                rake,
                inferred,
                stored.totalCoaches(),
                stored.coachPosition(),
                stored.summary() != null ? stored.summary() : Map.of(),
                stored.coaches() != null ? stored.coaches() : List.of(),
                stationCode,
                stored.stationName(),
                stored.platform(),
                stored.reversal(),
                stored.updatedAt(),
                source
        );
    }

    private void persistStationCoachCompositionToTrain(
            Train train, String trainNumber, String stationCode, CoachCompositionDto dto) {
        if (train == null || dto == null || stationCode == null || stationCode.isBlank()) return;
        try {
            Map<String, CoachCompositionDto> stationMap = parseStationCoachesMap(train);
            Instant now = Instant.now();
            CoachCompositionDto toStore = new CoachCompositionDto(
                    trainNumber,
                    dto.trainName(),
                    dto.rakeType(),
                    dto.rakeTypeInferred(),
                    dto.totalCoaches(),
                    dto.coachPosition(),
                    dto.summary(),
                    dto.coaches(),
                    stationCode,
                    dto.stationName(),
                    dto.platform(),
                    dto.reversal(),
                    now,
                    "database-station"
            );
            stationMap.put(stationCode, toStore);

            // Cap stored stations per train at 25 to keep JSON compact
            while (stationMap.size() > 25) {
                String oldestKey = stationMap.entrySet().stream()
                        .min(Comparator.comparing(e -> e.getValue().updatedAt() != null ? e.getValue().updatedAt() : Instant.EPOCH))
                        .map(Map.Entry::getKey)
                        .orElse(null);
                if (oldestKey == null) break;
                stationMap.remove(oldestKey);
            }
            train.setStationCoachesJson(coachObjectMapper.writeValueAsString(stationMap));

            // Lazily seed base Train coach snapshot if empty (avoid overwriting origin order with a reversed sequence)
            if (!Boolean.TRUE.equals(dto.reversal()) && (train.getRakeType() == null || train.getCoachUpdatedAt() == null)) {
                applyBaseCoachFieldsToTrain(train, dto);
            } else if (train.getRakeType() == null && dto.rakeType() != null && !dto.rakeType().isBlank()) {
                train.setRakeType(dto.rakeType());
            }

            trainRepository.save(train);
            evictTrainDetailsCache(trainNumber);
        } catch (Exception e) {
            logger.warn("Failed saving station coach composition for {} at {}: {}", trainNumber, stationCode, e.getMessage());
        }
    }

    private void evictTrainDetailsCache(String trainNumber) {
        if (cacheManager == null || trainNumber == null) return;
        try {
            Cache details = cacheManager.getCache("train:details");
            if (details != null) {
                details.evict(trainNumber);
                details.evict(trainNumber + "_default");
            }
        } catch (Exception ignored) {}
    }

    private CoachCompositionDto deserializeCoachesFromDb(
            Train train, String stnCode, String stnName, String platform, Boolean reversal, String source) {
        if (train == null) return null;
        if (train.getCoachesJson() != null && !train.getCoachesJson().isBlank()) {
            try {
                CoachCompositionDto stored = coachObjectMapper.readValue(train.getCoachesJson(), CoachCompositionDto.class);
                String rake = normalizeExplicitRakeType(train.getRakeType() != null ? train.getRakeType() : stored.rakeType());
                boolean inferred = stored.rakeTypeInferred();
                if (rake == null) {
                    rake = inferRakeType(null, stored.coachPosition(), stored.coaches(), train.getTrainName(), train.getTrainType());
                    inferred = rake != null;
                }
                return new CoachCompositionDto(
                        train.getTrainNumber(),
                        train.getTrainName(),
                        rake,
                        inferred,
                        stored.totalCoaches(),
                        stored.coachPosition(),
                        stored.summary(),
                        stored.coaches(),
                        stnCode,
                        stnName,
                        platform,
                        reversal,
                        train.getCoachUpdatedAt() != null ? train.getCoachUpdatedAt() : stored.updatedAt(),
                        source
                );
            } catch (Exception e) {
                logger.debug("Could not deserialize stored coachesJson for {}: {}", train.getTrainNumber(), e.getMessage());
            }
        }
        if (train.getCoachPosition() != null && !train.getCoachPosition().isBlank()) {
            String rake = normalizeExplicitRakeType(train.getRakeType());
            boolean inferred = false;
            if (rake == null) {
                rake = inferRakeType(null, train.getCoachPosition(), List.of(), train.getTrainName(), train.getTrainType());
                inferred = rake != null;
            }
            List<CoachCompositionDto.CoachItemDto> items = buildCoachItemsFromPositionString(train.getCoachPosition(), rake);
            return new CoachCompositionDto(
                    train.getTrainNumber(),
                    train.getTrainName(),
                    rake,
                    inferred,
                    items.size(),
                    train.getCoachPosition(),
                    Map.of(),
                    items,
                    stnCode,
                    stnName,
                    platform,
                    reversal,
                    train.getCoachUpdatedAt(),
                    source
            );
        }
        return null;
    }

    private CoachCompositionDto buildEmptyCoachFallback(String trainNumber, Train train, String stnCode, String stnName) {
        String name = train != null ? train.getTrainName() : ("Train " + trainNumber);
        String type = train != null ? train.getTrainType() : null;
        String rake = train != null ? normalizeExplicitRakeType(train.getRakeType()) : null;
        boolean inferred = false;
        if (rake == null) {
            rake = inferRakeType(null, train != null ? train.getCoachPosition() : null, List.of(), name, type);
            inferred = rake != null;
        }
        return new CoachCompositionDto(
                trainNumber,
                name,
                rake,
                inferred,
                0,
                train != null ? train.getCoachPosition() : null,
                Map.of(),
                List.of(),
                stnCode,
                stnName,
                null,
                false,
                train != null ? train.getCoachUpdatedAt() : null,
                "fallback"
        );
    }

    private List<CoachCompositionDto.CoachItemDto> buildCoachItemsFromPositionString(String coachPosition, String rakeType) {
        if (coachPosition == null || coachPosition.isBlank()) return List.of();
        String[] parts = coachPosition.split("-");
        List<CoachCompositionDto.CoachItemDto> items = new ArrayList<>();
        int pos = 1;
        for (String rawPart : parts) {
            String code = rawPart != null ? rawPart.trim().toUpperCase() : "";
            if (code.isEmpty()) continue;
            items.add(new CoachCompositionDto.CoachItemDto(
                    pos++,
                    code,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    rakeType
            ));
        }
        return items;
    }

    private String normalizeExplicitRakeType(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String up = raw.trim().toUpperCase();
        if (up.contains("LHB")) return "LHB";
        if (up.contains("ICF")) return "ICF";
        if (up.contains("VANDE") || up.contains("TRAINSET") || up.contains("EMU") || up.contains("MEMU") || up.contains("DEMU")) {
            return up.contains("MEMU") ? "MEMU" : (up.contains("DEMU") ? "DEMU" : "TRAINSET");
        }
        return null;
    }

    private String inferRakeType(
            String rawRakeType,
            String coachPosition,
            List<CoachCompositionDto.CoachItemDto> items,
            String trainName,
            String trainType) {
        String explicit = normalizeExplicitRakeType(rawRakeType);
        if (explicit != null) return explicit;

        if (items != null) {
            for (CoachCompositionDto.CoachItemDto item : items) {
                String compat = normalizeExplicitRakeType(item.rakeCompatibility());
                if (compat != null) return compat;
                String build = item.coachBuildType() != null ? item.coachBuildType().trim().toUpperCase() : "";
                if (build.startsWith("LW") || build.equals("EOG") || build.equals("LSLRD") || build.equals("LPR") || build.equals("LGS")) {
                    return "LHB";
                }
            }
        }

        if (coachPosition != null && !coachPosition.isBlank()) {
            String[] tokens = coachPosition.toUpperCase().split("-");
            boolean hasEogOrLpr = false;
            boolean has3E = false;
            boolean hasConventionalSlr = false;
            for (String tok : tokens) {
                String t = tok.trim();
                if (t.isEmpty()) continue;
                if (t.equals("EOG") || t.equals("LPR") || t.equals("LWLRRM") || t.equals("WLRRM") || t.equals("LSLRD") || t.startsWith("DL")) {
                    hasEogOrLpr = true;
                } else if (t.matches("M\\d+") || t.equals("3E")) {
                    has3E = true;
                } else if (t.equals("SLR") || t.equals("SLRD")) {
                    hasConventionalSlr = true;
                }
            }
            if (hasEogOrLpr || has3E) return "LHB";
            if (hasConventionalSlr) return "ICF";
        }

        String guaranteed = com.example.railtracker.util.TrainCategoryHelper.inferGuaranteedBoardRakeType(trainName, trainType);
        if (guaranteed != null) return guaranteed;
        String combined = ((trainName != null ? trainName : "") + " " + (trainType != null ? trainType : "")).toUpperCase();
        if (combined.contains("MEMU")) return "MEMU";
        if (combined.contains("DEMU")) return "DEMU";
        return null;
    }
}




