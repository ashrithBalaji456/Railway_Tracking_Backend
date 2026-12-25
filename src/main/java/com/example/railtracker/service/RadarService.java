package com.example.railtracker.service;

import com.example.railtracker.dto.RadarResponseDto;
import com.example.railtracker.dto.RadarResponseDto.RadarHubDto;
import com.example.railtracker.dto.RadarResponseDto.RadarTrainPinDto;
import com.example.railtracker.dto.StationBoardTrainDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.repository.StationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Quota-safe Regional Live Radar service.
 * Resolves viewport hubs purely from local DB coordinates (0 API calls) and fetches
 * at most ONE cached live station board per focal hub (5-minute TTL) so zooming/panning
 * never triggers burst RailRadar API usage.
 */
@Service
public class RadarService {

    private static final Logger logger = LoggerFactory.getLogger(RadarService.class);
    private static final long HUB_CACHE_TTL_MS = 5 * 60 * 1000L; // 5 minutes
    private static final long ERROR_COOLDOWN_MS = 60 * 1000L;   // 1 minute backoff on upstream error
    private static final int MAX_VISIBLE_HUBS = 24;
    private static final int MAX_HUB_CACHE_ENTRIES = 120;

    private final StationRepository stationRepository;
    private final StationService stationService;

    private record StationPoint(String code, String name, String category, int tier, double lat, double lng) {}
    private record CachedHubBoard(List<StationBoardTrainDto> trains, long fetchedAtMs, boolean errorEntry) {
        boolean isExpired() {
            long ttl = errorEntry ? ERROR_COOLDOWN_MS : HUB_CACHE_TTL_MS;
            return System.currentTimeMillis() - fetchedAtMs > ttl;
        }
    }

    private final Map<String, CachedHubBoard> hubCache = new ConcurrentHashMap<>();
    private volatile List<StationPoint> cachedStations = List.of();
    private volatile Map<String, StationPoint> stationByCode = Map.of();
    private volatile long indexLoadedAtMs = 0L;

    public RadarService(StationRepository stationRepository, StationService stationService) {
        this.stationRepository = stationRepository;
        this.stationService = stationService;
    }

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

    public RadarResponseDto getViewportRadar(
            double minLat,
            double maxLat,
            double minLng,
            double maxLng,
            String preferredHub
    ) {
        ensureStationIndex();
        if (cachedStations.isEmpty()) {
            return new RadarResponseDto(null, null, null, null, true, System.currentTimeMillis(), List.of(), List.of());
        }

        double centerLat = (minLat + maxLat) / 2.0;
        double centerLng = (minLng + maxLng) / 2.0;

        // 1. Find stations inside viewport sorted by hub importance & proximity to center (0 API calls)
        List<StationPoint> inViewport = new ArrayList<>();
        for (StationPoint s : cachedStations) {
            if (s.lat >= minLat && s.lat <= maxLat && s.lng >= minLng && s.lng <= maxLng) {
                inViewport.add(s);
            }
        }

        if (inViewport.isEmpty()) {
            // Fallback: pick closest major station to viewport center
            StationPoint nearest = findNearestMajorStation(centerLat, centerLng);
            if (nearest != null) {
                inViewport.add(nearest);
            }
        }

        double latSpan = Math.max(0.01, maxLat - minLat);
        boolean zoomedInSector = latSpan <= 2.5;
        double tierWeightKm = zoomedInSector ? 2.5 : 12.0;

        inViewport.sort(Comparator.comparingDouble(
                (StationPoint s) -> haversineKm(centerLat, centerLng, s.lat, s.lng) + (s.tier * tierWeightKm)));

        List<RadarHubDto> visibleHubs = inViewport.stream()
                .limit(MAX_VISIBLE_HUBS)
                .map(s -> new RadarHubDto(s.code, s.name, s.category, s.lat, s.lng))
                .toList();

        // 2. Choose single focal hub: explicit preferredHub if valid, else best hub in viewport
        StationPoint focalHub = null;
        if (preferredHub != null && !preferredHub.isBlank()) {
            focalHub = stationByCode.get(preferredHub.trim().toUpperCase());
        }
        if (focalHub == null && !inViewport.isEmpty()) {
            focalHub = inViewport.get(0);
        }
        if (focalHub == null) {
            return new RadarResponseDto(null, null, null, null, true, System.currentTimeMillis(), visibleHubs, List.of());
        }

        // 3. Strict 1-API-call quota guard: check cache first, fetch ONLY focalHub if missing/expired
        String focalCode = focalHub.code;
        CachedHubBoard previousEntry = hubCache.get(focalCode);
        CachedHubBoard cachedFocal = previousEntry;
        boolean cacheHit = cachedFocal != null && !cachedFocal.isExpired();
        long fetchedAt = System.currentTimeMillis();

        if (!cacheHit) {
            try {
                logger.info("[LiveRadar] Fetching single live board for focal hub {} ({})", focalCode, focalHub.name);
                List<StationBoardTrainDto> liveList = stationService.getStationLiveBoard(focalCode, 2, "ALL");
                List<StationBoardTrainDto> safeList = liveList != null ? liveList : List.of();
                if (safeList.isEmpty()) {
                    safeList = buildScheduledSectorFallback(focalCode);
                }
                cachedFocal = new CachedHubBoard(safeList, fetchedAt, false);
                putBoundedHubCache(focalCode, cachedFocal);
            } catch (Exception e) {
                logger.warn("[LiveRadar] Upstream live board failed for {}: {}. Falling back to cached/scheduled corridor trains.", focalCode, e.getMessage());
                List<StationBoardTrainDto> fallbackTrains = (previousEntry != null && !previousEntry.trains.isEmpty())
                        ? previousEntry.trains
                        : buildScheduledSectorFallback(focalCode);
                cachedFocal = new CachedHubBoard(fallbackTrains, fetchedAt, true);
                putBoundedHubCache(focalCode, cachedFocal);
            }
        } else {
            fetchedAt = cachedFocal.fetchedAtMs;
        }

        // 4. Build radar pins from focalHub + any OTHER hubs in viewport that are ALREADY cached (0 extra API calls!)
        Map<String, RadarTrainPinDto> pinsByTrainNumber = new LinkedHashMap<>();
        addHubTrainsToRadar(focalHub, cachedFocal.trains, pinsByTrainNumber);

        for (StationPoint other : inViewport) {
            if (pinsByTrainNumber.size() >= 80) break;
            if (other.code.equals(focalCode)) continue;
            CachedHubBoard warm = hubCache.get(other.code);
            if (warm != null && !warm.isExpired() && !warm.errorEntry && !warm.trains.isEmpty()) {
                addHubTrainsToRadar(other, warm.trains, pinsByTrainNumber);
            }
        }

        return new RadarResponseDto(
                focalHub.code,
                focalHub.name,
                focalHub.lat,
                focalHub.lng,
                cacheHit,
                fetchedAt,
                visibleHubs,
                new ArrayList<>(pinsByTrainNumber.values())
        );
    }

    /**
     * Quota-free local Postgres fallback when RailRadar /stations/{code}/live is rate-limited (429) or empty.
     * Selects scheduled trains passing this sector hub within [-90 min .. +180 min] of current IST time.
     */
    private List<StationBoardTrainDto> buildScheduledSectorFallback(String stationCode) {
        try {
            List<StationBoardTrainDto> scheduled = stationService.getStationTrains(stationCode, "ALL");
            if (scheduled == null || scheduled.isEmpty()) {
                return List.of();
            }
            LocalTime nowIst = LocalTime.now(ZoneId.of("Asia/Kolkata"));
            int nowMin = nowIst.getHour() * 60 + nowIst.getMinute();

            List<StationBoardTrainDto> windowMatches = new ArrayList<>();
            for (StationBoardTrainDto t : scheduled) {
                if (t == null) continue;
                LocalTime ref = t.scheduledArrival() != null ? t.scheduledArrival() : t.scheduledDeparture();
                if (ref == null) continue;
                int refMin = ref.getHour() * 60 + ref.getMinute();
                int diff = refMin - nowMin;
                if (diff < -720) diff += 1440;
                if (diff > 720) diff -= 1440;
                if (diff >= -90 && diff <= 180) {
                    String inferredStatus = diff < -10 ? "DEPARTED" : (Math.abs(diff) <= 10 ? "AT_STATION" : "UPCOMING");
                    windowMatches.add(new StationBoardTrainDto(
                            t.trainNumber(), t.trainName(), t.trainType(), t.runningDays(),
                            t.sourceStation(), t.destinationStation(),
                            t.scheduledArrival(), t.scheduledDeparture(),
                            t.actualArrival(), t.actualDeparture(),
                            t.delayMinutes() != null ? t.delayMinutes() : 0,
                            t.stopType(), t.isHalt(),
                            inferredStatus,
                            t.arrivalDay(), t.departureDay(), t.platform()
                    ));
                }
                if (windowMatches.size() >= 30) break;
            }
            return windowMatches;
        } catch (Exception e) {
            logger.debug("Scheduled sector fallback failed for {}: {}", stationCode, e.getMessage());
            return List.of();
        }
    }

    private void addHubTrainsToRadar(
            StationPoint hub,
            List<StationBoardTrainDto> trains,
            Map<String, RadarTrainPinDto> outMap
    ) {
        if (trains == null || trains.isEmpty()) return;
        for (StationBoardTrainDto t : trains) {
            if (t == null || t.trainNumber() == null || t.trainNumber().isBlank()) continue;
            String num = t.trainNumber().trim();
            if (outMap.containsKey(num)) continue;

            StationPoint srcPt = t.sourceStation() != null ? stationByCode.get(t.sourceStation().trim().toUpperCase()) : null;
            StationPoint dstPt = t.destinationStation() != null ? stationByCode.get(t.destinationStation().trim().toUpperCase()) : null;

            double bearing = computeCorridorBearing(hub, srcPt, dstPt, num);
            double[] pos = estimatePositionAlongCorridor(hub, bearing, t.currentStatus(), num);

            String schedTime = t.scheduledArrival() != null
                    ? t.scheduledArrival().toString().substring(0, 5)
                    : (t.scheduledDeparture() != null ? t.scheduledDeparture().toString().substring(0, 5) : "--:--");

            outMap.put(num, new RadarTrainPinDto(
                    num,
                    t.trainName() != null ? t.trainName() : "Train " + num,
                    t.trainType() != null ? t.trainType() : "Express",
                    t.sourceStation(),
                    t.destinationStation(),
                    hub.code,
                    hub.name,
                    pos[0],
                    pos[1],
                    Math.round(bearing * 10.0) / 10.0,
                    t.delayMinutes() != null ? t.delayMinutes() : 0,
                    t.isHalt(),
                    t.currentStatus() != null ? t.currentStatus() : "UPCOMING",
                    schedTime
            ));
        }
    }

    private double computeCorridorBearing(StationPoint hub, StationPoint srcPt, StationPoint dstPt, String trainNumber) {
        if (srcPt != null && dstPt != null && !srcPt.code.equals(dstPt.code)) {
            return initialBearingDeg(srcPt.lat, srcPt.lng, dstPt.lat, dstPt.lng);
        }
        if (dstPt != null && !dstPt.code.equals(hub.code)) {
            return initialBearingDeg(hub.lat, hub.lng, dstPt.lat, dstPt.lng);
        }
        if (srcPt != null && !srcPt.code.equals(hub.code)) {
            return initialBearingDeg(srcPt.lat, srcPt.lng, hub.lat, hub.lng);
        }
        return Math.abs(trainNumber.hashCode()) % 360;
    }

    private double[] estimatePositionAlongCorridor(StationPoint hub, double bearingDeg, String liveStatus, String trainNumber) {
        int spreadHash = Math.abs(trainNumber.hashCode());
        double angularFanDeg = ((spreadHash % 9) - 4) * 3.5; // +/-14 deg subtle corridor lane separation
        double effectiveBearing = (bearingDeg + angularFanDeg + 360.0) % 360.0;
        double lateralJitterDeg = (((spreadHash / 7) % 9) - 4) * 0.018; // ~2 km orthogonal spacing
        double kmOffset;
        String statusUpper = liveStatus != null ? liveStatus.toUpperCase() : "UPCOMING";

        if (statusUpper.contains("AT_STATION") || statusUpper.contains("ARRIVED")) {
            kmOffset = 2.0 + (spreadHash % 5) * 1.4; // 2-7.6 km around platform ring
        } else if (statusUpper.contains("DEPARTED")) {
            kmOffset = 10.0 + (spreadHash % 38); // 10-47 km ahead along outgoing corridor
        } else {
            kmOffset = -(10.0 + (spreadHash % 45)); // 10-54 km upstream along incoming corridor
        }

        double rad = Math.toRadians(effectiveBearing);
        // 1 deg lat ~ 111 km; 1 deg lng ~ 111 * cos(lat) km
        double dLat = (kmOffset * Math.cos(rad)) / 111.0;
        double cosLat = Math.max(0.2, Math.cos(Math.toRadians(hub.lat)));
        double dLng = (kmOffset * Math.sin(rad)) / (111.0 * cosLat);

        return new double[]{
                hub.lat + dLat + lateralJitterDeg,
                hub.lng + dLng + lateralJitterDeg
        };
    }

    private synchronized void ensureStationIndex() {
        long now = System.currentTimeMillis();
        // Keep test DBs fresh (size <= 200 refreshes immediately), prod DB cached for 10 min
        if (!cachedStations.isEmpty() && cachedStations.size() > 200 && (now - indexLoadedAtMs) < 10 * 60 * 1000L) {
            return;
        }
        List<Station> all = stationRepository.findAll();
        List<StationPoint> points = new ArrayList<>(all.size());
        Map<String, StationPoint> byCode = new HashMap<>(all.size() * 2);
        for (Station s : all) {
            if (s.getStationCode() == null || s.getLatitude() == null || s.getLongitude() == null) continue;
            if (s.getLatitude() == 0.0 && s.getLongitude() == 0.0) continue;
            String code = s.getStationCode().trim().toUpperCase();
            int tier = hubTierRank(s.getNewCategory());
            StationPoint pt = new StationPoint(code, s.getStationName(), s.getNewCategory(), tier, s.getLatitude(), s.getLongitude());
            points.add(pt);
            byCode.put(code, pt);
        }
        this.cachedStations = points;
        this.stationByCode = byCode;
        this.indexLoadedAtMs = now;
    }

    private StationPoint findNearestMajorStation(double lat, double lng) {
        StationPoint best = null;
        double bestScore = Double.MAX_VALUE;
        for (StationPoint s : cachedStations) {
            double dist = haversineKm(lat, lng, s.lat, s.lng);
            double weighted = dist + (s.tier * 12.0);
            if (weighted < bestScore) {
                bestScore = weighted;
                best = s;
            }
        }
        return best;
    }

    private static int hubTierRank(String cat) {
        if (cat == null) return 9;
        return switch (cat.trim().toUpperCase().replace("-", "")) {
            case "NSG1" -> 1;
            case "NSG2" -> 2;
            case "NSG3" -> 3;
            case "NSG4" -> 4;
            case "SG1" -> 5;
            case "NSG5" -> 6;
            case "SG2" -> 7;
            default -> 8;
        };
    }

    private static double initialBearingDeg(double lat1, double lng1, double lat2, double lng2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dLambda = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dLambda) * Math.cos(phi2);
        double x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLambda);
        double theta = Math.atan2(y, x);
        return (Math.toDegrees(theta) + 360.0) % 360.0;
    }

    private static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}
