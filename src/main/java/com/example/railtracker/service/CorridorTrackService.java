package com.example.railtracker.service;

import com.example.railtracker.dto.RouteStationDto;
import com.example.railtracker.dto.TrainCorridorDto.CorridorSegmentDto;
import com.example.railtracker.entity.CorridorTrackSegment;
import com.example.railtracker.repository.CorridorTrackSegmentRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * India-wide physical block-section track-count resolver backed by OpenStreetMap Overpass API
 * and permanently cached in PostgreSQL (`corridor_track_segments`).
 *
 * Zero RailRadar quota used. At most 1 Overpass bbox/union call per unseen corridor (with mirror
 * fallback, 10m error cooldown, and 180-day in-place DB refresh). Falls back honestly to `AUTO`
 * (2-track schematic) whenever OSM geometry is unavailable or ambiguous — never guesses `1` vs `3` vs `4`.
 */
@Service
public class CorridorTrackService {

    private static final Logger logger = LoggerFactory.getLogger(CorridorTrackService.class);
    private static final String[] OVERPASS_ENDPOINTS = {
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter"
    };
    private static final long ERROR_COOLDOWN_MS = 10 * 60 * 1000L;
    private static final long CACHE_REFRESH_DAYS = 180L;
    private static final double MAX_BBOX_SPAN_DEG = 1.25;
    private static final int MAX_BOXES_PER_UNION_QUERY = 18;
    private static final int MAX_OVERPASS_CALLS_PER_REQUEST = 2;
    private static final double DEDUP_HIT_METERS = 1.8;
    private static final double CUT_HALF_LEN_METERS = 130.0;
    private static final double MIN_SNAP_RAIL_DIST_METERS = 2500.0;
    private static final double MAX_SNAP_RAIL_DIST_CAP_METERS = 6000.0;
    private static final int DEFAULT_AUTO_TRACKS = 2;

    private final CorridorTrackSegmentRepository segmentRepository;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final Map<String, Long> errorCooldownUntilMs = new ConcurrentHashMap<>();
    private final Set<String> inFlightKeys = ConcurrentHashMap.newKeySet();
    private final ExecutorService asyncWarmExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "corridor-osm-warm");
        t.setDaemon(true);
        return t;
    });

    public record GeoPoint(double lat, double lon) {}
    public record RailWay(long id, List<GeoPoint> geometry) {}
    public record GeoBBox(double south, double west, double north, double east) {}

    public CorridorTrackService(
            @Autowired(required = false) CorridorTrackSegmentRepository segmentRepository) {
        this.segmentRepository = segmentRepository;
        this.objectMapper = new ObjectMapper();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        asyncWarmExecutor.shutdownNow();
    }

    /**
     * Non-blocking variant for live API requests: reads cached PostgreSQL rows immediately (<5ms),
     * returns `AUTO` for unseen pairs without blocking the caller on slow Overpass mirrors, and
     * queues a deduplicated background fetch to populate PostgreSQL permanently when Overpass responds.
     */
    public List<CorridorSegmentDto> resolveSegmentsNonBlocking(List<RouteStationDto> stops) {
        if (stops == null || stops.size() < 2) return List.of();

        int segCount = stops.size() - 1;
        List<String> keys = new ArrayList<>(segCount);
        for (int i = 0; i < segCount; i++) {
            keys.add(canonicalKey(stops.get(i).stationCode(), stops.get(i + 1).stationCode()));
        }

        Map<String, CorridorTrackSegment> cachedByKey = new HashMap<>();
        if (segmentRepository != null) {
            try {
                for (CorridorTrackSegment row : segmentRepository.findBySegmentKeyIn(keys)) {
                    if (row != null && row.getSegmentKey() != null) {
                        cachedByKey.put(row.getSegmentKey(), row);
                    }
                }
            } catch (Exception e) {
                logger.debug("CorridorTrackSegment DB read skipped: {}", e.getMessage());
            }
        }

        long now = System.currentTimeMillis();
        Instant staleCutoff = Instant.now().minus(Duration.ofDays(CACHE_REFRESH_DAYS));
        List<String> needsWarmKeys = new ArrayList<>();
        List<CorridorSegmentDto> out = new ArrayList<>(segCount);
        for (int i = 0; i < segCount; i++) {
            String from = norm(stops.get(i).stationCode());
            String to = norm(stops.get(i + 1).stationCode());
            String key = keys.get(i);
            CorridorTrackSegment row = cachedByKey.get(key);
            if (row != null && row.getTrackCount() != null && row.getTrackCount() >= 1) {
                out.add(new CorridorSegmentDto(from, to, Math.min(4, row.getTrackCount()), "OSM"));
                Instant updated = row.getUpdatedAt();
                if (updated != null && !updated.isAfter(staleCutoff)
                        && !isCoolingDown(key, now) && inFlightKeys.add(key)) {
                    needsWarmKeys.add(key);
                }
            } else {
                out.add(new CorridorSegmentDto(from, to, DEFAULT_AUTO_TRACKS, "AUTO"));
                if (hasValidCoord(stops.get(i)) && hasValidCoord(stops.get(i + 1))
                        && !isCoolingDown(key, now) && inFlightKeys.add(key)) {
                    needsWarmKeys.add(key);
                }
            }
        }

        if (!needsWarmKeys.isEmpty()) {
            List<RouteStationDto> snapshot = List.copyOf(stops);
            asyncWarmExecutor.submit(() -> {
                try {
                    resolveSegments(snapshot);
                } catch (Exception e) {
                    logger.info("[CorridorTracks] Async Overpass warm failed: {}", e.getMessage());
                } finally {
                    inFlightKeys.removeAll(needsWarmKeys);
                }
            });
        }
        return out;
    }

    private boolean isCoolingDown(String key, long nowMs) {
        Long cooldownUntil = errorCooldownUntilMs.get(key);
        return cooldownUntil != null && nowMs < cooldownUntil;
    }

    /**
     * Resolves track counts for every consecutive pair `(stops[i], stops[i+1])`.
     * Reads permanently cached DB rows first, then makes at most 1 Overpass bbox call for missing pairs.
     */
    public List<CorridorSegmentDto> resolveSegments(List<RouteStationDto> stops) {
        if (stops == null || stops.size() < 2) return List.of();

        int segCount = stops.size() - 1;
        List<String> keys = new ArrayList<>(segCount);
        for (int i = 0; i < segCount; i++) {
            keys.add(canonicalKey(stops.get(i).stationCode(), stops.get(i + 1).stationCode()));
        }

        // 1. Instant batch lookup from PostgreSQL permanent cache
        Map<String, CorridorTrackSegment> cachedByKey = new HashMap<>();
        if (segmentRepository != null) {
            try {
                for (CorridorTrackSegment row : segmentRepository.findBySegmentKeyIn(keys)) {
                    if (row != null && row.getSegmentKey() != null) {
                        cachedByKey.put(row.getSegmentKey(), row);
                    }
                }
            } catch (Exception e) {
                logger.debug("CorridorTrackSegment DB read skipped: {}", e.getMessage());
            }
        }

        // 2. Gather missing or stale (>180d) pairs that have valid coordinates and aren't in error cooldown
        long now = System.currentTimeMillis();
        Instant staleCutoff = Instant.now().minus(Duration.ofDays(CACHE_REFRESH_DAYS));
        List<Integer> missingIndices = new ArrayList<>();
        double minLat = 999, maxLat = -999, minLon = 999, maxLon = -999;
        for (int i = 0; i < segCount; i++) {
            String key = keys.get(i);
            CorridorTrackSegment existing = cachedByKey.get(key);
            if (existing != null && existing.getTrackCount() != null && existing.getTrackCount() >= 1) {
                Instant updated = existing.getUpdatedAt();
                if (updated == null || updated.isAfter(staleCutoff)) {
                    continue;
                }
            }
            Long cooldownUntil = errorCooldownUntilMs.get(key);
            if (cooldownUntil != null && now < cooldownUntil) continue;
            RouteStationDto a = stops.get(i);
            RouteStationDto b = stops.get(i + 1);
            if (!hasValidCoord(a) || !hasValidCoord(b)) continue;
            missingIndices.add(i);
            minLat = Math.min(minLat, Math.min(a.latitude(), b.latitude()));
            maxLat = Math.max(maxLat, Math.max(a.latitude(), b.latitude()));
            minLon = Math.min(minLon, Math.min(a.longitude(), b.longitude()));
            maxLon = Math.max(maxLon, Math.max(a.longitude(), b.longitude()));
        }

        // 3. Query Overpass: compact single bbox when window <= 1.25 deg, else union of 35%/50%/65% sample boxes
        Map<String, Integer> newlyResolved = new HashMap<>();
        if (!missingIndices.isEmpty()) {
            List<CorridorTrackSegment> toPersist = new ArrayList<>();
            Instant stamp = Instant.now();

            if ((maxLat - minLat) <= MAX_BBOX_SPAN_DEG && (maxLon - minLon) <= MAX_BBOX_SPAN_DEG) {
                double pad = 0.025;
                List<RailWay> ways = fetchOverpassRailWays(minLat - pad, minLon - pad, maxLat + pad, maxLon + pad);
                processFetchedBatch(ways, missingIndices, stops, keys, cachedByKey, newlyResolved, toPersist, stamp, now);
            } else {
                // Wide corridor or long non-stop gap (>~138km): query small sample boxes around 35%/50%/65% cuts
                int segsPerCall = Math.max(1, MAX_BOXES_PER_UNION_QUERY / 3);
                int callsMade = 0;
                for (int offset = 0; offset < missingIndices.size() && callsMade < MAX_OVERPASS_CALLS_PER_REQUEST; offset += segsPerCall) {
                    int end = Math.min(missingIndices.size(), offset + segsPerCall);
                    List<Integer> batchIndices = missingIndices.subList(offset, end);
                    List<GeoBBox> sampleBoxes = new ArrayList<>(batchIndices.size() * 3);
                    for (int idx : batchIndices) {
                        sampleBoxes.addAll(buildSampleBoxesForSegment(stops.get(idx), stops.get(idx + 1)));
                    }
                    callsMade++;
                    List<RailWay> ways = fetchOverpassRailWaysUnion(sampleBoxes);
                    processFetchedBatch(ways, batchIndices, stops, keys, cachedByKey, newlyResolved, toPersist, stamp, now);
                }
            }

            if (segmentRepository != null && !toPersist.isEmpty()) {
                try {
                    segmentRepository.saveAll(toPersist);
                } catch (Exception e) {
                    logger.debug("CorridorTrackSegment batch save skipped (concurrent insert ok): {}", e.getMessage());
                }
            }
        }

        // 4. Build final segment list (prefer fresh Overpass result, then cached DB row including stale fallback, else AUTO 2)
        List<CorridorSegmentDto> out = new ArrayList<>(segCount);
        for (int i = 0; i < segCount; i++) {
            String from = norm(stops.get(i).stationCode());
            String to = norm(stops.get(i + 1).stationCode());
            String key = keys.get(i);
            CorridorTrackSegment row = cachedByKey.get(key);
            if (newlyResolved.containsKey(key)) {
                out.add(new CorridorSegmentDto(from, to, newlyResolved.get(key), "OSM"));
            } else if (row != null && row.getTrackCount() != null && row.getTrackCount() >= 1) {
                out.add(new CorridorSegmentDto(from, to, Math.min(4, row.getTrackCount()), "OSM"));
            } else {
                out.add(new CorridorSegmentDto(from, to, DEFAULT_AUTO_TRACKS, "AUTO"));
            }
        }
        return out;
    }

    private void processFetchedBatch(
            List<RailWay> ways,
            List<Integer> batchIndices,
            List<RouteStationDto> stops,
            List<String> keys,
            Map<String, CorridorTrackSegment> cachedByKey,
            Map<String, Integer> newlyResolved,
            List<CorridorTrackSegment> toPersist,
            Instant stamp,
            long nowMs
    ) {
        if (ways == null) {
            // Network / 429 / 502 error -> back off for 5 min so page stays instant
            for (int idx : batchIndices) {
                errorCooldownUntilMs.put(keys.get(idx), nowMs + ERROR_COOLDOWN_MS);
            }
            return;
        }
        for (int idx : batchIndices) {
            RouteStationDto a = stops.get(idx);
            RouteStationDto b = stops.get(idx + 1);
            int count = countTracksBetween(ways, a.latitude(), a.longitude(), b.latitude(), b.longitude());
            String key = keys.get(idx);
            if (count >= 1 && count <= 4) {
                newlyResolved.put(key, count);
                CorridorTrackSegment existing = cachedByKey.get(key);
                if (existing != null) {
                    // Refresh stale row in-place to avoid unique segmentKey collision
                    existing.setTrackCount(count);
                    existing.setSource("OSM_OVERPASS");
                    existing.setUpdatedAt(stamp);
                    toPersist.add(existing);
                } else {
                    String cA = norm(a.stationCode());
                    String cB = norm(b.stationCode());
                    if (cA.compareTo(cB) > 0) { String tmp = cA; cA = cB; cB = tmp; }
                    toPersist.add(new CorridorTrackSegment(key, cA, cB, count, "OSM_OVERPASS", stamp));
                }
            } else {
                // Ambiguous / no OSM geometry -> cooldown so we don't keep hammering Overpass
                errorCooldownUntilMs.put(key, nowMs + ERROR_COOLDOWN_MS);
            }
        }
    }

    private static List<GeoBBox> buildSampleBoxesForSegment(RouteStationDto a, RouteStationDto b) {
        double[] vec = toXY(b.latitude(), b.longitude(), a.latitude(), a.longitude());
        double segLenKm = Math.hypot(vec[0], vec[1]) / 1000.0;
        double padLat = segLenKm >= 30.0 ? 0.055 : 0.030;
        double[] fracs = {0.35, 0.50, 0.65};
        List<GeoBBox> boxes = new ArrayList<>(3);
        for (double f : fracs) {
            double cLat = a.latitude() + (b.latitude() - a.latitude()) * f;
            double cLon = a.longitude() + (b.longitude() - a.longitude()) * f;
            double padLon = padLat / Math.max(0.5, Math.cos(Math.toRadians(cLat)));
            boxes.add(new GeoBBox(cLat - padLat, cLon - padLon, cLat + padLat, cLon + padLon));
        }
        return boxes;
    }

    /**
     * Fetches `usage=main|branch` non-service railway ways inside the given bounding box.
     * Returns null on upstream failure (429/502/timeout), or empty list when query succeeded with 0 ways.
     */
    protected List<RailWay> fetchOverpassRailWays(double south, double west, double north, double east) {
        String query = String.format(Locale.US,
                "[out:json][timeout:8];way[\"railway\"=\"rail\"][!\"service\"][\"usage\"~\"main|branch\"](%.5f,%.5f,%.5f,%.5f);out geom;",
                south, west, north, east);
        return executeOverpassQuery(query);
    }

    /**
     * Fetches `usage=main|branch` non-service railway ways across a union of small sample bboxes
     * in a single HTTP request (supports long non-stop corridors across all of India without timing out).
     */
    protected List<RailWay> fetchOverpassRailWaysUnion(List<GeoBBox> boxes) {
        if (boxes == null || boxes.isEmpty()) return List.of();
        StringBuilder sb = new StringBuilder("[out:json][timeout:8];(");
        for (GeoBBox b : boxes) {
            sb.append(String.format(Locale.US,
                    "way[\"railway\"=\"rail\"][!\"service\"][\"usage\"~\"main|branch\"](%.5f,%.5f,%.5f,%.5f);",
                    b.south(), b.west(), b.north(), b.east()));
        }
        sb.append(");out geom;");
        return executeOverpassQuery(sb.toString());
    }

    private List<RailWay> executeOverpassQuery(String query) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);

        for (String endpoint : OVERPASS_ENDPOINTS) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint + "?data=" + encoded))
                        .timeout(Duration.ofSeconds(10))
                        .header("User-Agent", "RailTrackIndia/1.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    logger.info("[CorridorTracks] Overpass {} returned HTTP {}", endpoint, resp.statusCode());
                    continue;
                }
                return parseOverpassWays(resp.body());
            } catch (Exception e) {
                logger.info("[CorridorTracks] Overpass {} failed: {}", endpoint, e.getMessage());
            }
        }
        return null;
    }

    List<RailWay> parseOverpassWays(String json) {
        List<RailWay> ways = new ArrayList<>();
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode elements = root.path("elements");
            if (!elements.isArray()) return ways;
            for (JsonNode el : elements) {
                if (!"way".equals(el.path("type").asText())) continue;
                JsonNode geomNode = el.path("geometry");
                if (!geomNode.isArray() || geomNode.size() < 2) continue;
                List<GeoPoint> pts = new ArrayList<>(geomNode.size());
                for (JsonNode g : geomNode) {
                    if (g.has("lat") && g.has("lon")) {
                        pts.add(new GeoPoint(g.get("lat").asDouble(), g.get("lon").asDouble()));
                    }
                }
                if (pts.size() >= 2) {
                    ways.add(new RailWay(el.path("id").asLong(), pts));
                }
            }
        } catch (Exception e) {
            logger.debug("[CorridorTracks] Failed parsing Overpass JSON: {}", e.getMessage());
        }
        return ways;
    }

    /**
     * 3-cut perpendicular bisector track counter at 35%, 50%, 65% along `(lat1,lon1) -> (lat2,lon2)`.
     * Snaps each cut center to the nearest rail vertex within a segment-scaled radius (2.5 km on short
     * hops, up to 6.0 km on long/curved ghat hops), deduplicates shared split-way hits within 1.8m,
     * and returns the median (1..4), or 0 if no data.
     */
    public static int countTracksBetween(List<RailWay> ways, double lat1, double lon1, double lat2, double lon2) {
        if (ways == null || ways.isEmpty()) return 0;
        double[] baseVec = toXY(lat2, lon2, lat1, lon1);
        double segLen = Math.hypot(baseVec[0], baseVec[1]);
        if (segLen < 200.0) return 0;
        double baseTx = baseVec[0] / segLen;
        double baseTy = baseVec[1] / segLen;
        double maxSnapDistMeters = Math.min(MAX_SNAP_RAIL_DIST_CAP_METERS,
                Math.max(MIN_SNAP_RAIL_DIST_METERS, segLen * 0.12));

        double[] fracs = {0.35, 0.50, 0.65};
        List<Integer> cuts = new ArrayList<>(3);
        for (double f : fracs) {
            double rLat = lat1 + (lat2 - lat1) * f;
            double rLon = lon1 + (lon2 - lon1) * f;

            double bestDist = Double.MAX_VALUE;
            double snapLat = rLat, snapLon = rLon;
            double localTx = baseTx, localTy = baseTy;

            for (RailWay w : ways) {
                List<GeoPoint> g = w.geometry();
                for (int i = 0; i < g.size() - 1; i++) {
                    GeoPoint p1 = g.get(i);
                    GeoPoint p2 = g.get(i + 1);
                    double mx = (p1.lat() + p2.lat()) * 0.5;
                    double my = (p1.lon() + p2.lon()) * 0.5;
                    double[] dxy = toXY(mx, my, rLat, rLon);
                    double dist = Math.hypot(dxy[0], dxy[1]);
                    if (dist < bestDist && dist < maxSnapDistMeters) {
                        bestDist = dist;
                        snapLat = mx;
                        snapLon = my;
                        double[] sxy = toXY(p2.lat(), p2.lon(), p1.lat(), p1.lon());
                        double sl = Math.hypot(sxy[0], sxy[1]);
                        if (sl > 1.0) {
                            localTx = sxy[0] / sl;
                            localTy = sxy[1] / sl;
                        }
                    }
                }
            }
            if (bestDist < Double.MAX_VALUE) {
                int c = countCrossingsAt(ways, snapLat, snapLon, localTx, localTy, CUT_HALF_LEN_METERS);
                if (c >= 1) cuts.add(Math.min(4, c));
            }
        }
        if (cuts.isEmpty()) return 0;
        Collections.sort(cuts);
        return cuts.get(cuts.size() / 2);
    }

    static int countCrossingsAt(List<RailWay> ways, double refLat, double refLon, double tx, double ty, double halfLenM) {
        double nx = -ty;
        double ny = tx;
        List<Double> hits = new ArrayList<>();
        for (RailWay w : ways) {
            List<GeoPoint> g = w.geometry();
            for (int i = 0; i < g.size() - 1; i++) {
                double[] p1 = toXY(g.get(i).lat(), g.get(i).lon(), refLat, refLon);
                double[] p2 = toXY(g.get(i + 1).lat(), g.get(i + 1).lon(), refLat, refLon);
                double s1 = p1[0] * tx + p1[1] * ty;
                double s2 = p2[0] * tx + p2[1] * ty;
                if ((s1 <= 0 && s2 >= 0) || (s1 >= 0 && s2 <= 0)) {
                    double denom = s2 - s1;
                    if (Math.abs(denom) < 1e-6) continue;
                    double t = -s1 / denom;
                    if (t < 0 || t > 1) continue;
                    double px = p1[0] + t * (p2[0] - p1[0]);
                    double py = p1[1] + t * (p2[1] - p1[1]);
                    double off = px * nx + py * ny;
                    if (Math.abs(off) <= halfLenM) {
                        hits.add(off);
                    }
                }
            }
        }
        Collections.sort(hits);
        int tracks = 0;
        double last = -1e9;
        for (double h : hits) {
            if (h - last >= DEDUP_HIT_METERS) {
                tracks++;
                last = h;
            }
        }
        return tracks;
    }

    private static double[] toXY(double lat, double lon, double refLat, double refLon) {
        double cos = Math.cos(Math.toRadians(refLat));
        return new double[]{(lon - refLon) * 111320.0 * cos, (lat - refLat) * 110574.0};
    }

    private static boolean hasValidCoord(RouteStationDto s) {
        return s != null && s.latitude() != null && s.longitude() != null
                && !(s.latitude() == 0.0 && s.longitude() == 0.0);
    }

    public static String canonicalKey(String a, String b) {
        String ca = norm(a);
        String cb = norm(b);
        return ca.compareTo(cb) <= 0 ? ca + "|" + cb : cb + "|" + ca;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toUpperCase();
    }
}
