package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.StationBoardTrainDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanCityDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainItemDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainsResponseDto;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.entity.Train;
import com.example.railtracker.repository.TrainRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quota-safe Suburban & Pan-India Local/MEMU/DEMU/EMU/Passenger service:
 * 1. Dedicated 4-city RailRadar /v1/lookup/trains/local cache (24h TTL per city).
 * 2. Pan-India local/commuter lookup for ANY of the 10,794 Indian Railways stations
 *    via 24h-cached station board + local catalog MEMU/DEMU/EMU/Passenger filtering.
 */
@Service
public class SuburbanTrainService {

    private static final Logger logger = LoggerFactory.getLogger(SuburbanTrainService.class);
    private static final long CACHE_TTL_MS = 24 * 60 * 60 * 1000L; // 24 hours
    private static final long ERROR_COOLDOWN_MS = 5 * 60 * 1000L; // 5 minutes backoff
    private static final int DEFAULT_LIMIT = 250;
    private static final int MAX_LIMIT = 1000;

    private record CityMetadata(String canonicalName, String networkName, String zones) {}
    private record CachedCities(List<SuburbanCityDto> cities, long fetchedAtMs, boolean errorEntry) {
        boolean isExpired() {
            return System.currentTimeMillis() - fetchedAtMs > (errorEntry ? ERROR_COOLDOWN_MS : CACHE_TTL_MS);
        }
    }
    private record CachedCityTrains(
            String city,
            List<SuburbanTrainItemDto> allTrains,
            long fetchedAtMs,
            boolean errorEntry
    ) {
        boolean isExpired() {
            return System.currentTimeMillis() - fetchedAtMs > (errorEntry ? ERROR_COOLDOWN_MS : CACHE_TTL_MS);
        }
    }

    private static final Map<String, CityMetadata> SUPPORTED_CITIES = new LinkedHashMap<>();
    static {
        SUPPORTED_CITIES.put("mumbai", new CityMetadata("Mumbai", "Mumbai Suburban Railway", "WR • CR • Harbour • Trans-Harbour"));
        SUPPORTED_CITIES.put("kolkata", new CityMetadata("Kolkata", "Kolkata Suburban & Circular Railway", "ER • SER"));
        SUPPORTED_CITIES.put("chennai", new CityMetadata("Chennai", "Chennai Suburban & MRTS", "SR • MAS • MS • TBM"));
        SUPPORTED_CITIES.put("hyderabad", new CityMetadata("Hyderabad", "Hyderabad MMTS", "SCR • SC • HYB • LPI • FM"));
    }

    private final RailwayDataProvider railwayDataProvider;
    private final StationService stationService;
    private final TrainRepository trainRepository;

    private volatile CachedCities cachedCities;
    private final Map<String, CachedCityTrains> cityTrainsCache = new ConcurrentHashMap<>();
    private final Map<String, CachedCityTrains> stationLocalCache = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private DisruptionLookupHelper disruptionLookupHelper;

    public SuburbanTrainService(RailwayDataProvider railwayDataProvider) {
        this(railwayDataProvider, null, null);
    }

    @Autowired
    public SuburbanTrainService(
            RailwayDataProvider railwayDataProvider,
            @Autowired(required = false) StationService stationService,
            @Autowired(required = false) TrainRepository trainRepository
    ) {
        this.railwayDataProvider = railwayDataProvider;
        this.stationService = stationService;
        this.trainRepository = trainRepository;
    }

    public List<SuburbanCityDto> getSupportedCities() {
        CachedCities current = this.cachedCities;
        if (current != null && !current.isExpired()) {
            return current.cities;
        }

        long now = System.currentTimeMillis();
        try {
            Map<String, Integer> remoteCounts = railwayDataProvider.getSuburbanCities();
            Map<String, Integer> normalizedRemote = new HashMap<>();
            if (remoteCounts != null) {
                remoteCounts.forEach((k, v) -> {
                    if (k != null && !k.isBlank()) {
                        normalizedRemote.put(k.trim().toLowerCase(), v != null ? v : 0);
                    }
                });
            }

            List<SuburbanCityDto> result = new ArrayList<>();
            for (Map.Entry<String, CityMetadata> entry : SUPPORTED_CITIES.entrySet()) {
                CityMetadata meta = entry.getValue();
                int count = normalizedRemote.getOrDefault(entry.getKey(), 0);
                result.add(new SuburbanCityDto(meta.canonicalName, meta.networkName, meta.zones, count, true));
            }
            boolean hasLive = !normalizedRemote.isEmpty();
            this.cachedCities = new CachedCities(result, now, !hasLive);
            return result;
        } catch (Exception e) {
            logger.warn("[SuburbanTrainService] Failed loading suburban cities: {}", e.getMessage());
            List<SuburbanCityDto> fallback = buildFallbackCities();
            this.cachedCities = new CachedCities(fallback, now, true);
            return fallback;
        }
    }

    public SuburbanTrainsResponseDto getLocalTrains(String rawCity, String query, Integer limitParam) {
        String key = rawCity == null ? "hyderabad" : rawCity.trim().toLowerCase();
        CityMetadata meta = SUPPORTED_CITIES.get(key);
        if (meta == null) {
            meta = new CityMetadata(
                    rawCity != null && !rawCity.isBlank() ? rawCity.trim() : "Hyderabad",
                    "Suburban Local Network",
                    "IR"
            );
        }

        CachedCityTrains entry = cityTrainsCache.get(key);
        boolean cacheHit = entry != null && !entry.isExpired();
        long fetchedAt = System.currentTimeMillis();

        if (!cacheHit) {
            try {
                logger.info("[SuburbanTrainService] Fetching 24h local train directory for {}", meta.canonicalName);
                Map<String, String> rawMap = railwayDataProvider.getLocalTrainsByCity(meta.canonicalName);
                List<SuburbanTrainItemDto> items = new ArrayList<>();
                if (rawMap != null) {
                    for (Map.Entry<String, String> trainEntry : rawMap.entrySet()) {
                        String num = trainEntry.getKey() != null ? trainEntry.getKey().trim() : "";
                        if (num.isEmpty()) continue;
                        String name = trainEntry.getValue() != null ? trainEntry.getValue().trim() : "Local " + num;
                        items.add(new SuburbanTrainItemDto(
                                num,
                                name,
                                meta.canonicalName,
                                inferLineTag(meta.canonicalName, num, name)
                        ));
                    }
                }
                items.sort(Comparator.comparing(SuburbanTrainItemDto::trainNumber));
                boolean isError = items.isEmpty();
                entry = new CachedCityTrains(meta.canonicalName, items, fetchedAt, isError);
                cityTrainsCache.put(key, entry);
            } catch (Exception e) {
                logger.warn("[SuburbanTrainService] Upstream local train fetch failed for {}: {}", meta.canonicalName, e.getMessage());
                entry = new CachedCityTrains(meta.canonicalName, List.of(), fetchedAt, true);
                cityTrainsCache.put(key, entry);
            }
        } else {
            fetchedAt = entry.fetchedAtMs;
        }

        return buildFilteredResponse(meta.canonicalName, meta.networkName, entry.allTrains, query, limitParam, cacheHit, fetchedAt);
    }

    /**
     * Pan-India quota-safe local/MEMU/DEMU/EMU/Passenger lookup for ANY station code in India.
     * Uses 24h per-station cache wrapping a single StationService.getStationTrains call + local catalog fallback.
     */
    public SuburbanTrainsResponseDto getLocalTrainsForAnyStation(String rawStationCode, String query, Integer limitParam) {
        if (rawStationCode == null || rawStationCode.isBlank()) {
            return new SuburbanTrainsResponseDto("", "All India Local & MEMU Finder", 0, 0, true, System.currentTimeMillis(), List.of());
        }
        String stationCode = rawStationCode.trim().toUpperCase();

        CachedCityTrains entry = stationLocalCache.get(stationCode);
        boolean cacheHit = entry != null && !entry.isExpired();
        long fetchedAt = System.currentTimeMillis();

        if (!cacheHit) {
            Map<String, SuburbanTrainItemDto> byTrainNum = new LinkedHashMap<>();
            boolean hadError = false;

            // 1. Check 24h-synced StationService station trains (single cached call)
            if (stationService != null) {
                try {
                    logger.info("[SuburbanTrainService] Scanning local/MEMU/Passenger trains for station {}", stationCode);
                    List<StationBoardTrainDto> board = stationService.getStationTrains(stationCode, "ALL", false);
                    if (board != null) {
                        for (StationBoardTrainDto t : board) {
                            if (t == null || t.trainNumber() == null || t.trainNumber().isBlank()) continue;
                            String num = t.trainNumber().trim();
                            String name = t.trainName() != null ? t.trainName().trim() : "Train " + num;
                            if (isLocalOrCommuterTrain(num, name, t.trainType(), null)) {
                                String timeStr = t.scheduledDeparture() != null
                                        ? t.scheduledDeparture().toString().substring(0, 5)
                                        : (t.scheduledArrival() != null ? t.scheduledArrival().toString().substring(0, 5) : null);
                                byTrainNum.putIfAbsent(num, new SuburbanTrainItemDto(
                                        num,
                                        name,
                                        stationCode,
                                        inferCommuterTypeLabel(num, name, t.trainType()),
                                        t.sourceStation(),
                                        t.destinationStation(),
                                        timeStr,
                                        t.isHalt()
                                ));
                            }
                        }
                    }
                } catch (Exception e) {
                    hadError = true;
                    logger.warn("[SuburbanTrainService] Station board lookup failed for {}: {}", stationCode, e.getMessage());
                }
            }

            // 2. Supplement with 0-API-call local DB TrainRepository catalog matching station endpoints
            if (trainRepository != null) {
                try {
                    List<Train> matches = trainRepository.searchTrains(stationCode);
                    if (matches != null) {
                        for (Train t : matches) {
                            if (t.getTrainNumber() == null) continue;
                            String num = t.getTrainNumber().trim();
                            if (byTrainNum.containsKey(num)) continue;
                            String name = t.getTrainName() != null ? t.getTrainName() : "";
                            boolean touchesStation = stationCode.equalsIgnoreCase(t.getSourceStation())
                                    || stationCode.equalsIgnoreCase(t.getDestinationStation());
                            if (touchesStation && isLocalOrCommuterTrain(num, name, t.getTrainType(), t.getCategory())) {
                                byTrainNum.put(num, new SuburbanTrainItemDto(
                                        num,
                                        name,
                                        stationCode,
                                        inferCommuterTypeLabel(num, name, t.getTrainType()),
                                        t.getSourceStation(),
                                        t.getDestinationStation(),
                                        null,
                                        true
                                ));
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.debug("[SuburbanTrainService] Local catalog supplement failed for {}: {}", stationCode, e.getMessage());
                }
            }

            List<SuburbanTrainItemDto> combined = new ArrayList<>(byTrainNum.values());
            combined.sort(Comparator
                    .comparing((SuburbanTrainItemDto t) -> t.scheduledTime() != null ? t.scheduledTime() : "99:99")
                    .thenComparing(SuburbanTrainItemDto::trainNumber));
            entry = new CachedCityTrains(stationCode, combined, fetchedAt, hadError && combined.isEmpty());
            stationLocalCache.put(stationCode, entry);
        } else {
            fetchedAt = entry.fetchedAtMs;
        }

        return buildFilteredResponse(
                stationCode,
                "All-India Local, MEMU, DEMU & Passenger Trains at " + stationCode,
                entry.allTrains,
                query,
                limitParam,
                cacheHit,
                fetchedAt
        );
    }

    /**
     * Zero-API-call pan-India local/MEMU/DEMU/EMU/Passenger catalog search across local TrainRepository.
     */
    public SuburbanTrainsResponseDto searchPanIndiaCatalogLocalTrains(String query, Integer limitParam) {
        long now = System.currentTimeMillis();
        if (trainRepository == null || query == null || query.isBlank()) {
            return new SuburbanTrainsResponseDto("India", "All-India Local & MEMU Catalog", 0, 0, true, now, List.of());
        }
        List<Train> found = trainRepository.searchTrains(query.trim());
        List<SuburbanTrainItemDto> items = new ArrayList<>();
        if (found != null) {
            for (Train t : found) {
                if (t.getTrainNumber() == null) continue;
                String num = t.getTrainNumber().trim();
                String name = t.getTrainName() != null ? t.getTrainName() : "";
                if (isLocalOrCommuterTrain(num, name, t.getTrainType(), t.getCategory())) {
                    items.add(new SuburbanTrainItemDto(
                            num,
                            name,
                            "India",
                            inferCommuterTypeLabel(num, name, t.getTrainType()),
                            t.getSourceStation(),
                            t.getDestinationStation(),
                            null,
                            true
                    ));
                }
            }
        }
        int limit = limitParam != null ? Math.max(1, Math.min(limitParam, MAX_LIMIT)) : DEFAULT_LIMIT;
        List<SuburbanTrainItemDto> limited = enrichWithDisruptions(items.stream().limit(limit).toList());
        return new SuburbanTrainsResponseDto("India", "All-India Local & MEMU Catalog", items.size(), limited.size(), true, now, limited);
    }

    private List<SuburbanTrainItemDto> enrichWithDisruptions(List<SuburbanTrainItemDto> items) {
        if (items == null || items.isEmpty() || disruptionLookupHelper == null) {
            return items;
        }
        try {
            Map<String, List<TrainExceptionDTO>> disIdx = disruptionLookupHelper.loadActiveIndex();
            if (disIdx.isEmpty()) {
                return items;
            }
            String todayIst = disruptionLookupHelper.todayIst();
            return items.stream().map(t -> {
                DisruptionLookupHelper.ResolvedDisruption dis =
                        disruptionLookupHelper.resolve(disIdx, t.trainNumber(), todayIst, false);
                if (dis == null) return t;
                return new SuburbanTrainItemDto(
                        t.trainNumber(), t.trainName(), t.city(), t.lineTag(),
                        t.sourceStation(), t.destinationStation(), t.scheduledTime(), t.isHalt(),
                        dis.status(), dis.message());
            }).toList();
        } catch (Exception e) {
            logger.debug("[SuburbanTrainService] Disruption enrichment skipped: {}", e.getMessage());
            return items;
        }
    }

    private SuburbanTrainsResponseDto buildFilteredResponse(
            String cityOrStation,
            String networkName,
            List<SuburbanTrainItemDto> allTrains,
            String query,
            Integer limitParam,
            boolean cacheHit,
            long fetchedAt
    ) {
        int limit = limitParam != null ? Math.max(1, Math.min(limitParam, MAX_LIMIT)) : DEFAULT_LIMIT;
        String cleanQuery = query != null ? query.trim().toLowerCase() : "";

        List<SuburbanTrainItemDto> filtered;
        if (cleanQuery.isEmpty()) {
            filtered = allTrains.stream().limit(limit).toList();
        } else {
            filtered = allTrains.stream()
                    .filter(t -> t.trainNumber().toLowerCase().contains(cleanQuery)
                            || t.trainName().toLowerCase().contains(cleanQuery)
                            || t.lineTag().toLowerCase().contains(cleanQuery)
                            || (t.sourceStation() != null && t.sourceStation().toLowerCase().contains(cleanQuery))
                            || (t.destinationStation() != null && t.destinationStation().toLowerCase().contains(cleanQuery)))
                    .limit(limit)
                    .toList();
        }

        filtered = enrichWithDisruptions(filtered);
        return new SuburbanTrainsResponseDto(
                cityOrStation,
                networkName,
                allTrains.size(),
                filtered.size(),
                cacheHit,
                fetchedAt,
                filtered
        );
    }

    public static boolean isLocalOrCommuterTrain(String num, String name, String trainType, String category) {
        String text = ((name != null ? name : "") + " " + (trainType != null ? trainType : "") + " " + (category != null ? category : "")).toUpperCase();
        if (text.contains("MEMU") || text.contains("DEMU") || text.contains("EMU")
                || text.contains("MMTS") || text.contains("SUBURBAN")
                || text.contains("LOCAL") || text.contains("PASSENGER")
                || text.contains("PASS") || text.contains("MRTS") || text.contains("SHUTTLE")) {
            return true;
        }
        String n = num != null ? num.trim() : "";
        if (n.length() == 5) {
            char first = n.charAt(0);
            return first == '4' || first == '5' || first == '6' || first == '7' || first == '9';
        }
        return false;
    }

    private static String inferCommuterTypeLabel(String num, String name, String trainType) {
        String upper = ((name != null ? name : "") + " " + (trainType != null ? trainType : "")).toUpperCase();
        if (upper.contains("MMTS")) return "MMTS";
        if (upper.contains("MEMU") || (num != null && num.startsWith("6"))) return "MEMU";
        if (upper.contains("DEMU") || (num != null && num.startsWith("7"))) return "DEMU";
        if (upper.contains("EMU") || (num != null && (num.startsWith("3") || num.startsWith("4") || num.startsWith("9")))) return "EMU / Local";
        if (upper.contains("SUBURBAN") || upper.contains("LOCAL")) return "Local";
        return "Passenger";
    }

    private List<SuburbanCityDto> buildFallbackCities() {
        List<SuburbanCityDto> list = new ArrayList<>();
        for (CityMetadata meta : SUPPORTED_CITIES.values()) {
            list.add(new SuburbanCityDto(meta.canonicalName, meta.networkName, meta.zones, 0, true));
        }
        return list;
    }

    private static String inferLineTag(String city, String num, String name) {
        String upper = name.toUpperCase();
        if ("Mumbai".equalsIgnoreCase(city)) {
            if (upper.contains("CHURCHGATE") || upper.contains("BORIVALI") || upper.contains("VIRAR") || upper.contains("ANDHERI") || upper.contains("BANDRA") || num.startsWith("90") || num.startsWith("91") || num.startsWith("92")) {
                return "Western Line";
            }
            if (upper.contains("PANVEL") || upper.contains("BELAPUR") || upper.contains("VASHI") || num.startsWith("98") || num.startsWith("99")) {
                return "Harbour / Trans-Harbour";
            }
            return "Central / Main";
        }
        if ("Hyderabad".equalsIgnoreCase(city)) {
            if (upper.contains("FALAKNUMA") || upper.contains("UMDANAGAR")) return "MMTS South";
            if (upper.contains("LINGAMPALLI") || upper.contains("RAMACHANDRAPURAM") || upper.contains("TELLAPUR")) return "MMTS IT Corridor";
            return "MMTS";
        }
        if ("Chennai".equalsIgnoreCase(city)) {
            if (upper.contains("VELACHERY") || upper.contains("BEACH")) return "MRTS / Beach";
            return "Chennai Suburban";
        }
        if ("Kolkata".equalsIgnoreCase(city)) {
            if (upper.contains("SEALDAH")) return "Sealdah Division";
            if (upper.contains("HOWRAH")) return "Howrah Division";
            return "Kolkata Suburban";
        }
        return "Local";
    }
}
