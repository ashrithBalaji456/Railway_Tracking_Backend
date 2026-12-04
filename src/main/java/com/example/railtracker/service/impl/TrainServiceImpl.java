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
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.cache.annotation.Cacheable;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class TrainServiceImpl implements TrainService {

    private static final Logger logger = LoggerFactory.getLogger(TrainServiceImpl.class);

    private final TrainRepository trainRepository;
    private final StationRepository stationRepository;
    private final TrainStationRepository trainStationRepository;
    private final RailwayDataProvider railwayDataProvider;
    private final CacheManager cacheManager;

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
                    return prefixMatches.stream().map(this::mapToDto).collect(Collectors.toList());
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
                return selected.stream().map(this::mapToDto).collect(Collectors.toList());
            }

            List<Train> containsMatches = trainRepository.searchTrains(cleanQuery);
            if (!containsMatches.isEmpty()) {
                return containsMatches.stream().limit(5).map(this::mapToDto).collect(Collectors.toList());
            }

            // Fallback to external lookup for partial numbers instead of synthesizing fake trains
            try {
                List<TrainDto> extMatches = railwayDataProvider.searchTrains(cleanQuery);
                if (extMatches != null && !extMatches.isEmpty()) {
                    for (TrainDto t : extMatches) {
                        saveTrainIfMissing(t);
                    }
                    return extMatches.stream().limit(5).map(this::enrichDtoStations).collect(Collectors.toList());
                }
            } catch (Exception e) {
                logger.debug("External numeric search for '{}' failed: {}", cleanQuery, e.getMessage());
            }

            return List.of();
        } else {
            // Train Name search: prioritize local DB, supplement from RailRadar if fewer than 5 matches
            Map<String, TrainDto> merged = new LinkedHashMap<>();

            List<Train> nameMatches = trainRepository.searchByTrainName(
                    cleanQuery,
                    org.springframework.data.domain.PageRequest.of(0, 15)
            );
            for (Train t : nameMatches) {
                merged.putIfAbsent(t.getTrainNumber(), mapToDto(t));
            }

            if (merged.size() < 5) {
                List<Train> localTrains = trainRepository.searchTrains(cleanQuery);
                for (Train t : localTrains) {
                    if (merged.size() >= 15) break;
                    merged.putIfAbsent(t.getTrainNumber(), mapToDto(t));
                }
            }

            if (merged.size() < 5) {
                try {
                    logger.info("Supplementing train name search '{}' from external provider...", cleanQuery);
                    List<TrainDto> extMatches = railwayDataProvider.searchTrains(cleanQuery);
                    if (extMatches != null) {
                        for (TrainDto ext : extMatches) {
                            if (ext == null || ext.trainNumber() == null || ext.trainNumber().isBlank()) continue;
                            saveTrainIfMissing(ext);
                            merged.putIfAbsent(ext.trainNumber().trim(), enrichDtoStations(ext));
                            if (merged.size() >= 15) break;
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
        return new TrainDto(
                dto.trainNumber(),
                dto.trainName(),
                dto.trainType(),
                dto.category(),
                resolveStationName(dto.sourceStation()),
                resolveStationName(dto.destinationStation()),
                dto.distance(),
                dto.duration(),
                dto.runningDays(),
                dto.active(),
                dto.coachPosition()
        );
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
        if (externalTrain == null || externalTrain.trainNumber() == null || externalTrain.trainNumber().isBlank()) return;
        try {
            var existingOpt = trainRepository.findByTrainNumber(externalTrain.trainNumber());
            if (existingOpt.isEmpty()) {
                String name = externalTrain.trainName() != null ? externalTrain.trainName().trim() : "Express";
                String type = externalTrain.trainType() != null ? externalTrain.trainType().trim() : "Express";
                String cat = externalTrain.category() != null ? externalTrain.category() : determineCategory(name, type);
                Train train = new Train(
                        externalTrain.trainNumber().trim(),
                        name,
                        type,
                        cat,
                        externalTrain.sourceStation(),
                        externalTrain.destinationStation(),
                        externalTrain.distance(),
                        externalTrain.duration(),
                        externalTrain.runningDays() != null ? externalTrain.runningDays() : "Daily",
                        externalTrain.coachPosition()
                );
                trainRepository.save(train);
                evictCatalogCache();
                logger.info("Saved train {} ({}) locally with coachPosition", externalTrain.trainNumber(), name);
            } else {
                Train train = existingOpt.get();
                boolean changed = false;

                // Auto-sync train name and type with RailRadar to auto-heal stale/incorrect local data
                if (externalTrain.trainName() != null && !externalTrain.trainName().isBlank()
                        && !externalTrain.trainName().trim().equalsIgnoreCase(train.getTrainName())) {
                    logger.info("Auto-updating train name for {}: '{}' -> '{}'",
                            train.getTrainNumber(), train.getTrainName(), externalTrain.trainName().trim());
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
                    logger.info("Auto-updating source station for train {}: '{}' -> '{}'",
                            train.getTrainNumber(), train.getSourceStation(), externalTrain.sourceStation());
                    train.setSourceStation(externalTrain.sourceStation());
                    changed = true;
                }
                if (externalTrain.destinationStation() != null && !externalTrain.destinationStation().isBlank()
                        && !externalTrain.destinationStation().equalsIgnoreCase(train.getDestinationStation())) {
                    logger.info("Auto-updating destination station for train {}: '{}' -> '{}'",
                            train.getTrainNumber(), train.getDestinationStation(), externalTrain.destinationStation());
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
                if (changed) {
                    trainRepository.save(train);
                    evictCatalogCache();
                }
            }
        } catch (Exception e) {
            logger.warn("Failed to auto-save train {}: {}", externalTrain.trainNumber(), e.getMessage());
        }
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
                    train.getTrainName(),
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
    @Cacheable(value = "train:live", key = "#trainNumber + '_' + (#journeyDate != null ? #journeyDate.trim() : 'current')")
    public TrainLiveStatusDto getTrainLiveStatus(String trainNumber, String journeyDate) {
        if (journeyDate == null || journeyDate.isBlank()) {
            return getTrainLiveStatus(trainNumber);
        }
        TrainLiveStatusDto status = railwayDataProvider.getTrainLiveStatus(trainNumber, journeyDate.trim());
        if (status != null && status.startDate() != null && !status.startDate().isBlank()) {
            String normReq = journeyDate.replaceAll("[^0-9]", "");
            String normResp = status.startDate().replaceAll("[^0-9]", "");
            if (!normReq.isEmpty() && !normResp.isEmpty() && !normReq.equals(normResp)) {
                logger.warn("Live status startDate mismatch for train {}: requested journeyDate {}, but provider returned rake starting on {}",
                        trainNumber, journeyDate, status.startDate());
                throw new ResourceNotFoundException("No running rake found for train " + trainNumber + " with journey date " + journeyDate
                        + " (provider returned active rake for " + status.startDate() + ")");
            }
        }
        status = enrichLiveStatusWithDisruptions(status, trainNumber, journeyDate.trim());
        saveTrainIfMissingFromLive(status);
        return status;
    }

    @Override
    @Cacheable(value = "train:live", key = "#trainNumber + '_current'")
    public TrainLiveStatusDto getTrainLiveStatus(String trainNumber) {
        logger.debug("Retrieving live status for train: {}", trainNumber);
        TrainLiveStatusDto status = railwayDataProvider.getTrainLiveStatus(trainNumber);
        status = enrichLiveStatusWithDisruptions(status, trainNumber, null);
        saveTrainIfMissingFromLive(status);
        return status;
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
                    String targetDateDigits = (refDate != null && !refDate.isBlank())
                            ? refDate.replaceAll("[^0-9]", "")
                            : "";
                    for (TrainExceptionDTO ex : allExceptions) {
                        if (ex == null || ex.trainNumber() == null || !ex.trainNumber().trim().equalsIgnoreCase(normTargetNum)) {
                            continue;
                        }
                        String exDateDigits = ex.startDate() != null ? ex.startDate().replaceAll("[^0-9]", "") : "";
                        if (!targetDateDigits.isEmpty() && !exDateDigits.isEmpty() && !targetDateDigits.equals(exDateDigits)) {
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

            boolean exPartial = typeRaw.contains("PARTIAL") || msgUpper.contains("PARTIAL");
            boolean exCancelled = !exPartial && (typeRaw.contains("CANCEL") || msgUpper.contains("CANCEL"));
            boolean exDiverted = typeRaw.contains("DIVERT") || msgUpper.contains("DIVERT");
            boolean exRescheduled = typeRaw.contains("RESCHED") || msgUpper.contains("RESCHED");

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

    private boolean hasRealCoordinates(Double latitude, Double longitude) {
        return latitude != null && longitude != null && (latitude != 0.0 || longitude != 0.0);
    }
    private TrainDto mapToDto(Train train) {
        return new TrainDto(
                train.getTrainNumber(),
                train.getTrainName(),
                train.getTrainType(),
                train.getCategory(),
                resolveStationName(train.getSourceStation()),
                resolveStationName(train.getDestinationStation()),
                train.getDistance(),
                train.getDuration(),
                train.getRunningDays(),
                train.getActive(),
                train.getCoachPosition()
        );
    }

    private String resolveStationName(String codeOrName) {
        if (codeOrName == null || codeOrName.isBlank()) {
            return codeOrName;
        }
        String clean = codeOrName.trim();
        // If it's a 1-6 letter station code like SC, R, COA, LPI, NDLS, MAS, BZA
        if (clean.matches("^[A-Za-z0-9]{1,6}$")) {
            return stationRepository.findByStationCode(clean.toUpperCase())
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
}




