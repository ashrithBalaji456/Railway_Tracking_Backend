package com.example.railtracker.client;

import com.example.railtracker.exception.ApiException;
import com.example.railtracker.exception.BadRequestException;
import com.example.railtracker.exception.ResourceNotFoundException;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.json.Jackson2JsonDecoder;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import com.example.railtracker.dto.CoachCompositionDto;
import com.example.railtracker.dto.LiveStationBoardResponse;
import com.example.railtracker.dto.StationPassType;
import com.example.railtracker.dto.StationTrainLiveStatus;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainExceptionSummaryDTO;
import com.example.railtracker.dto.TrainDelayReportDTO;
import com.example.railtracker.dto.TrainFareDTO;
import com.example.railtracker.dto.JourneyOverlayDTO;
import com.example.railtracker.dto.JourneyOptionDto;
import java.time.LocalTime;
import java.util.Map;
import java.util.HashMap;

@Component
public class RailRadarClient {

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(RailRadarClient.class);

    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final String baseUrl;
    private final String apiKey;
    private final java.net.http.HttpClient httpClient;

    public RailRadarClient(
            WebClient.Builder webClientBuilder,
            @Value("${app.railradar.base-url:https://api.railradar.example/v1}") String baseUrl,
            @Value("${app.railradar.api-key:mock-key}") String apiKey) {

        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        ExchangeStrategies strategies = ExchangeStrategies.builder()
                .codecs(configurer -> {
                    configurer.defaultCodecs().jackson2JsonEncoder(new Jackson2JsonEncoder(this.objectMapper));
                    configurer.defaultCodecs().jackson2JsonDecoder(new Jackson2JsonDecoder(this.objectMapper));
                })
                .build();

        this.webClient = webClientBuilder
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + apiKey)
                .defaultHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .exchangeStrategies(strategies)
                .build();
        this.httpClient = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .followRedirects(java.net.http.HttpClient.Redirect.ALWAYS)
                .build();
        String maskedKey = (apiKey == null || apiKey.isBlank()) ? "NOT SET" : (apiKey.length() > 6 ? apiKey.substring(0, 4) + "..." + apiKey.substring(apiKey.length() - 2) : "***");
        logger.info("Initialized RailRadarClient with baseUrl: '{}' and apiKey: '{}'", baseUrl, maskedKey);
    }

    private JsonNode executeGet(String path) {
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(baseUrl + path))
                .timeout(java.time.Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .header("Accept", "application/json")
                .header("Accept-Encoding", "gzip, deflate")
                .GET()
                .build();
        return sendJsonRequest(request);
    }

    public JsonNode executePost(String path, Object body) {
        try {
            String jsonPayload = this.objectMapper.writeValueAsString(body);
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(baseUrl + path))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip, deflate")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .build();
            return sendJsonRequest(request);
        } catch (ApiException | ResourceNotFoundException | BadRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("External railway client error", e);
        }
    }

    private JsonNode sendJsonRequest(java.net.http.HttpRequest request) {
        try {
            java.net.http.HttpResponse<InputStream> response = httpClient.send(
                    request, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            int statusCode = response.statusCode();

            if (statusCode == 200) {
                try (InputStream decoded = decodeBodyStream(response)) {
                    return this.objectMapper.readTree(decoded);
                }
            }
            // Drain/close bounded error bytes cleanly (avoid unbounded allocations)
            try (InputStream errStream = response.body()) {
                if (errStream != null) {
                    errStream.readNBytes(8192);
                }
            } catch (Exception ignored) {}

            if (statusCode == 404) {
                throw new ResourceNotFoundException("Resource not found on external server");
            } else if (statusCode == 400) {
                throw new BadRequestException("Bad request sent to external server");
            } else if (statusCode == 429) {
                throw new ApiException("Live railway data is temporarily rate-limited. Please try again later.");
            } else if (statusCode >= 500) {
                throw new ApiException("External railway provider is temporarily unavailable.");
            } else {
                throw new ApiException("External railway client error: Status " + statusCode);
            }
        } catch (ApiException | ResourceNotFoundException | BadRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException("External railway client error", e);
        }
    }

    private InputStream decodeBodyStream(java.net.http.HttpResponse<InputStream> response) throws java.io.IOException {
        InputStream raw = response.body();
        String encoding = response.headers().firstValue("Content-Encoding").orElse("").toLowerCase();
        if (encoding.contains("gzip")) {
            return new GZIPInputStream(raw);
        }
        if (encoding.contains("deflate")) {
            return new InflaterInputStream(raw);
        }
        return raw;
    }

    public List<RailRadarStation> searchStations(String query) {
        JsonNode responseNode = executeGet("/lookup/stations?query=" + encode(query));
        logger.debug("RailRadar stations response for query {}: {}", query, responseNode);
        return mapStationLookup(responseNode, query);
    }

    private List<RailRadarStation> mapStationLookup(JsonNode responseNode, String query) {
        JsonNode dataNode = dataNode(responseNode);
        if (dataNode == null || dataNode.isNull()) return List.of();
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase();
        List<RailRadarStation> stations = new ArrayList<>();

        if (dataNode.isObject() && !dataNode.has("stations")) {
            dataNode.fields().forEachRemaining(entry -> {
                String code = entry.getKey();
                String name = entry.getValue().asText();
                if (normalizedQuery.isBlank()
                        || code.toLowerCase().contains(normalizedQuery)
                        || name.toLowerCase().contains(normalizedQuery)) {
                    stations.add(new RailRadarStation(code, name, null, null, null, null, true));
                }
            });
            return stations;
        }

        return unpackListResponse(responseNode, RailRadarStation.class);
    }
    public List<RailRadarTrain> searchTrains(String query) {
        JsonNode responseNode = executeGet("/lookup/trains?query=" + encode(query));
        logger.debug("RailRadar train lookup response for query {}: {}", query, responseNode);
        return mapTrainLookup(responseNode, query);
    }

    /**
     * Fetches the full active Indian Railways catalog via GET /v1/lookup/trains/compressed.
     * Payload is a newline-delimited pipe string: NUMBER|Name|Source|Dest
     */
    public List<RailRadarCompressedTrain> getCompressedTrainsLookup() {
        JsonNode responseNode = executeGet("/lookup/trains/compressed");
        JsonNode dataNode = dataNode(responseNode);
        if (dataNode == null || dataNode.isNull()) {
            return List.of();
        }
        if (dataNode.isTextual()) {
            return parseCompressedTrainsText(dataNode.asText());
        }
        if (dataNode.isObject() && dataNode.has("trains") && dataNode.get("trains").isTextual()) {
            return parseCompressedTrainsText(dataNode.get("trains").asText());
        }
        if (dataNode.isArray()) {
            List<RailRadarCompressedTrain> items = new ArrayList<>();
            for (JsonNode n : dataNode) {
                if (n.isTextual()) {
                    items.addAll(parseCompressedTrainsText(n.asText()));
                } else {
                    String num = text(n, "trainNumber", "number");
                    String name = text(n, "trainName", "name");
                    String src = stationCode(n.get("source"), text(n, "sourceStation", "source"));
                    String dst = stationCode(n.get("destination"), text(n, "destinationStation", "destination"));
                    if (num != null && !num.isBlank()) {
                        items.add(new RailRadarCompressedTrain(num.trim(), name != null ? name.trim() : "", src != null ? src.trim() : "", dst != null ? dst.trim() : ""));
                    }
                }
            }
            return items;
        }
        return List.of();
    }

    public List<RailRadarCompressedTrain> parseCompressedTrainsText(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<RailRadarCompressedTrain> list = new ArrayList<>();
        String[] lines = raw.split("\\r?\\n");
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            String[] parts = line.split("\\|", 4);
            if (parts.length < 2) continue;
            String num = parts[0].trim();
            if (num.isEmpty() || "NUMBER".equalsIgnoreCase(num)) continue;
            String name = parts[1].trim();
            String src = parts.length > 2 ? parts[2].trim().toUpperCase() : "";
            String dst = parts.length > 3 ? parts[3].trim().toUpperCase() : "";
            list.add(new RailRadarCompressedTrain(num, name, src, dst));
        }
        return list;
    }

    /**
     * Fetches supported suburban rail cities & train counts via GET /v1/lookup/trains/local/cities.
     */
    public Map<String, Integer> getSuburbanCities() {
        JsonNode responseNode = executeGet("/lookup/trains/local/cities");
        JsonNode dataNode = dataNode(responseNode);
        Map<String, Integer> result = new LinkedHashMap<>();
        if (dataNode == null || dataNode.isNull()) {
            return result;
        }
        if (dataNode.isObject()) {
            JsonNode citiesNode = dataNode.has("cities") ? dataNode.get("cities") : dataNode;
            if (citiesNode.isArray()) {
                for (JsonNode entry : citiesNode) {
                    if (entry.isTextual()) {
                        result.put(entry.asText(), 0);
                    } else {
                        String name = text(entry, "city", "name");
                        int count = entry.has("count") ? entry.get("count").asInt(0)
                                : entry.has("trainCount") ? entry.get("trainCount").asInt(0) : 0;
                        if (name != null && !name.isBlank()) {
                            result.put(name.trim(), count);
                        }
                    }
                }
            } else if (citiesNode.isObject()) {
                citiesNode.fields().forEachRemaining(e -> {
                    int count = e.getValue().isNumber() ? e.getValue().asInt(0)
                            : e.getValue().has("count") ? e.getValue().get("count").asInt(0) : 0;
                    result.put(e.getKey().trim(), count);
                });
            }
        } else if (dataNode.isArray()) {
            for (JsonNode entry : dataNode) {
                if (entry.isTextual()) {
                    result.put(entry.asText(), 0);
                } else {
                    String name = text(entry, "city", "name");
                    int count = entry.has("count") ? entry.get("count").asInt(0)
                            : entry.has("trainCount") ? entry.get("trainCount").asInt(0) : 0;
                    if (name != null && !name.isBlank()) {
                        result.put(name.trim(), count);
                    }
                }
            }
        }
        return result;
    }

    /**
     * Fetches suburban/local train numbers & names for a city via GET /v1/lookup/trains/local?city={city}.
     */
    public Map<String, String> getLocalTrainsByCity(String city) {
        if (city == null || city.isBlank()) {
            return Map.of();
        }
        JsonNode responseNode = executeGet("/lookup/trains/local?city=" + encode(city.trim()));
        JsonNode dataNode = dataNode(responseNode);
        Map<String, String> result = new LinkedHashMap<>();
        if (dataNode == null || dataNode.isNull()) {
            return result;
        }
        JsonNode mapNode = dataNode.has("trains") && dataNode.get("trains").isObject()
                ? dataNode.get("trains")
                : dataNode;
        if (mapNode.isObject()) {
            mapNode.fields().forEachRemaining(e -> {
                String num = e.getKey() != null ? e.getKey().trim() : "";
                String name = e.getValue() != null ? e.getValue().asText("").trim() : "";
                if (!num.isEmpty()) {
                    result.put(num, name.isEmpty() ? ("Local " + num) : name);
                }
            });
        } else if (dataNode.isArray()) {
            for (JsonNode item : dataNode) {
                String num = text(item, "trainNumber", "number");
                String name = text(item, "trainName", "name");
                if (num != null && !num.isBlank()) {
                    result.put(num.trim(), name != null && !name.isBlank() ? name.trim() : "Local " + num.trim());
                }
            }
        }
        return result;
    }

    private List<RailRadarTrain> mapTrainLookup(JsonNode responseNode, String query) {
        JsonNode dataNode = dataNode(responseNode);
        if (dataNode == null || dataNode.isNull()) return List.of();
        String normalizedQuery = query == null ? "" : query.trim().toLowerCase();
        List<RailRadarTrain> trains = new ArrayList<>();

        if (dataNode.isObject() && !dataNode.has("trains")) {
            dataNode.fields().forEachRemaining(entry -> {
                String number = entry.getKey();
                String name = entry.getValue().asText();
                if (normalizedQuery.isBlank()
                        || number.toLowerCase().contains(normalizedQuery)
                        || name.toLowerCase().contains(normalizedQuery)) {
                    trains.add(new RailRadarTrain(number, name, null, null, null, null, null, null, null, true, null, List.of()));
                }
            });
            return trains;
        }

        JsonNode trainsNode = dataNode.has("trains") ? dataNode.get("trains") : dataNode;
        if (trainsNode != null && trainsNode.isArray()) {
            for (JsonNode trainNode : trainsNode) {
                RailRadarTrain train = mapTrain(trainNode.has("train") ? trainNode.get("train") : trainNode, null);
                if (train != null) trains.add(train);
            }
        }
        return trains;
    }

    /**
     * Normalize journey date to ISO YYYY-MM-DD format (what RailRadar expects).
     * Accepts: YYYY-MM-DD, YYYYMMDD, DD-MM-YYYY
     */
    private String normalizeDateParam(String date) {
        if (date == null || date.isBlank()) return date;
        String cleaned = date.trim();
        // Already YYYY-MM-DD (ISO 8601)
        if (cleaned.matches("\\d{4}-\\d{2}-\\d{2}")) {
            return cleaned;
        }
        // YYYYMMDD -> YYYY-MM-DD
        if (cleaned.matches("\\d{8}")) {
            return cleaned.substring(0, 4) + "-" + cleaned.substring(4, 6) + "-" + cleaned.substring(6, 8);
        }
        // DD-MM-YYYY -> YYYY-MM-DD
        if (cleaned.matches("\\d{2}-\\d{2}-\\d{4}")) {
            String[] parts = cleaned.split("-");
            return parts[2] + "-" + parts[1] + "-" + parts[0];
        }
        // Fallback: return as-is
        logger.warn("Unrecognized date format: '{}', passing as-is", cleaned);
        return cleaned;
    }

    public RailRadarTrain getTrainDetails(String trainNumber) {
        return getTrainDetails(trainNumber, null);
    }

    public RailRadarTrain getTrainDetails(String trainNumber, String journeyDate) {
        String path = "/trains/" + encode(trainNumber);
        if (journeyDate != null && !journeyDate.isBlank()) {
            String normalizedDate = normalizeDateParam(journeyDate);
            path += "?date=" + encode(normalizedDate) + "&journeyDate=" + encode(normalizedDate);
        }
        logger.info("RailRadar train details request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        logger.debug("RailRadar train details response for {} on {}: {}", trainNumber, journeyDate, responseNode);
        JsonNode dataNode = dataNode(responseNode);
        JsonNode trainNode = dataNode != null && dataNode.has("train") ? dataNode.get("train") : dataNode;
        JsonNode routeNode = dataNode != null && dataNode.has("route") ? dataNode.get("route") : null;
        return mapTrain(trainNode, routeNode);
    }

    public RailRadarTrainRoute getTrainRoute(String trainNumber) {
        return getTrainRoute(trainNumber, null);
    }

    public RailRadarTrainRoute getTrainRoute(String trainNumber, String journeyDate) {
        String path = "/trains/" + encode(trainNumber) + "/route?format=geojson&stops=true";
        if (journeyDate != null && !journeyDate.isBlank()) {
            String normalizedDate = normalizeDateParam(journeyDate);
            path += "&journeyDate=" + encode(normalizedDate);
        }
        logger.info("RailRadar route request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        logger.debug("RailRadar route response for {} on date {}: {}", trainNumber, journeyDate, responseNode);
        JsonNode dataNode = dataNode(responseNode);
        JsonNode routeNode = null;
        if (dataNode != null && dataNode.has("route")) {
            routeNode = dataNode.get("route");
        } else if (dataNode != null && dataNode.has("stops")) {
            routeNode = dataNode.get("stops");
        } else if (dataNode != null && dataNode.isArray()) {
            routeNode = dataNode;
        }
        List<RailRadarRouteStation> stops = new ArrayList<>();
        if (routeNode != null && routeNode.isArray()) {
            for (JsonNode stop : routeNode) {
                RailRadarStationInfo station = stationInfo(stop);
                stops.add(new RailRadarRouteStation(
                        integer(stop, "sequence"),
                        station != null ? station.code() : text(stop, "stationCode", "code"),
                        station != null ? station.name() : text(stop, "stationName", "name"),
                        station != null ? station.lat() : decimal(stop, "lat", "latitude"),
                        station != null ? station.lng() : decimal(stop, "lng", "longitude")
                ));
            }
        }
        return new RailRadarTrainRoute(trainNumber, text(dataNode, "format"), stops);
    }

    public RailRadarTrainLiveStatus getTrainLiveStatus(String trainNumber) {
        return getTrainLiveStatus(trainNumber, null);
    }

    public RailRadarTrainLiveStatus getTrainLiveStatus(String trainNumber, String journeyDate) {
        String path = "/trains/" + encode(trainNumber) + "/live";
        if (journeyDate != null && !journeyDate.isBlank()) {
            String normalizedDate = normalizeDateParam(journeyDate);
            path += "?date=" + encode(normalizedDate);
        }
        logger.info("RailRadar live status request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        logger.info("RailRadar live response for {} on date {}: status={}", trainNumber, journeyDate,
                responseNode != null && responseNode.has("status") ? responseNode.get("status") : "unknown");
        JsonNode dataNode = dataNode(responseNode);
        JsonNode liveStatusNode = null;
        if (dataNode != null) {
            if (dataNode.has("liveStatus") && dataNode.get("liveStatus").isContainerNode()) {
                liveStatusNode = dataNode.get("liveStatus");
            } else if (dataNode.has("live_status") && dataNode.get("live_status").isContainerNode()) {
                liveStatusNode = dataNode.get("live_status");
            } else if (dataNode.has("status") && dataNode.get("status").isContainerNode()) {
                liveStatusNode = dataNode.get("status");
            }
        }
        return mapLiveStatus(trainNumber, dataNode, liveStatusNode != null ? liveStatusNode : dataNode);
    }

    public CoachCompositionDto getTrainCoaches(String trainNumber) {
        String cleanNum = trainNumber != null ? trainNumber.trim() : "";
        String path = "/trains/" + encode(cleanNum) + "/coaches";
        logger.info("RailRadar coach composition request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        return mapCoachComposition(cleanNum, null, responseNode);
    }

    public CoachCompositionDto getTrainCoachesAtStation(String trainNumber, String stationCode) {
        String cleanNum = trainNumber != null ? trainNumber.trim() : "";
        String cleanStn = stationCode != null ? stationCode.trim().toUpperCase() : "";
        String path = "/trains/" + encode(cleanNum) + "/coaches/" + encode(cleanStn);
        logger.info("RailRadar station coach alignment request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        return mapCoachComposition(cleanNum, cleanStn, responseNode);
    }

    private CoachCompositionDto mapCoachComposition(String fallbackTrainNumber, String fallbackStationCode, JsonNode responseNode) {
        JsonNode data = dataNode(responseNode);
        if (data == null || data.isNull()) {
            return null;
        }
        String trainNum = text(data, "trainNumber", "train_number", "number");
        if (trainNum == null || trainNum.isBlank()) trainNum = fallbackTrainNumber;
        String trainName = text(data, "trainName", "train_name", "name");
        String rakeType = text(data, "rakeType", "rake_type");
        Integer totalCoaches = firstInteger(data, "totalCoaches", "total_coaches");
        String coachPosition = text(data, "coachPosition", "coach_position", "formation");

        JsonNode stationNode = data.get("station");
        String stnCode = stationNode != null && stationNode.isObject()
                ? text(stationNode, "code", "stationCode", "station_code")
                : text(data, "stationCode", "station_code");
        if ((stnCode == null || stnCode.isBlank()) && fallbackStationCode != null) {
            stnCode = fallbackStationCode;
        }
        String stnName = stationNode != null && stationNode.isObject()
                ? text(stationNode, "name", "stationName", "station_name")
                : text(data, "stationName", "station_name");
        String platform = stationNode != null && stationNode.isObject()
                ? text(stationNode, "platform", "platformNumber", "platform_number")
                : text(data, "platform", "platformNumber", "platform_number");
        if (platform != null && (platform.equalsIgnoreCase("null") || platform.isBlank())) {
            platform = null;
        }
        Boolean reversal = bool(data, "reversal", "isReversed", "is_reversed");

        Map<String, Integer> summary = new LinkedHashMap<>();
        JsonNode summaryNode = data.get("summary");
        if (summaryNode != null && summaryNode.isObject()) {
            summaryNode.fields().forEachRemaining(entry -> {
                if (entry.getValue() != null && entry.getValue().isNumber()) {
                    summary.put(entry.getKey(), entry.getValue().asInt());
                }
            });
        }

        List<CoachCompositionDto.CoachItemDto> coaches = new ArrayList<>();
        JsonNode arrNode = data.has("rake") && data.get("rake").isArray()
                ? data.get("rake")
                : (data.has("coaches") && data.get("coaches").isArray() ? data.get("coaches") : null);
        if (arrNode != null) {
            int fallbackPos = 1;
            for (JsonNode item : arrNode) {
                Integer pos = firstInteger(item, "position", "seq", "sequence");
                if (pos == null) pos = fallbackPos;
                fallbackPos++;
                String code = text(item, "code", "coachCode", "coach_code", "label");
                if (code == null || code.isBlank()) continue;
                String classType = text(item, "classType", "class_type", "class", "coachClass");
                String className = text(item, "className", "class_name", "description");
                String category = text(item, "category");
                String buildType = text(item, "type", "coachType", "coach_type", "buildType");
                Integer totalBerths = firstInteger(item, "totalBerths", "total_berths", "berths", "seats");
                Boolean hasSeats = bool(item, "hasSeats", "has_seats");
                String compat = text(item, "rakeCompatibility", "rake_compatibility", "rakeType", "rake_type");
                coaches.add(new CoachCompositionDto.CoachItemDto(
                        pos,
                        code.trim().toUpperCase(),
                        classType,
                        className,
                        category,
                        buildType,
                        totalBerths,
                        hasSeats,
                        compat
                ));
            }
        }

        if ((coachPosition == null || coachPosition.isBlank()) && !coaches.isEmpty()) {
            coachPosition = coaches.stream()
                    .map(CoachCompositionDto.CoachItemDto::code)
                    .collect(java.util.stream.Collectors.joining("-"));
        }
        if (totalCoaches == null && !coaches.isEmpty()) {
            totalCoaches = coaches.size();
        }

        return new CoachCompositionDto(
                trainNum,
                trainName,
                rakeType,
                false,
                totalCoaches,
                coachPosition,
                summary,
                coaches,
                stnCode,
                stnName,
                platform,
                reversal,
                java.time.Instant.now(),
                "railradar"
        );
    }

    public List<RailRadarStationBoardTrain> getStationBoard(String stationCode, boolean includeIntermediate) {
        String path = "/stations/" + encode(stationCode) + "/trains";
        if (includeIntermediate) {
            path += "?includeIntermediate=true";
        }
        JsonNode responseNode = executeGet(path);
        logger.debug("Java SE HttpClient raw station board response for '{}' (includeIntermediate={}): {}", stationCode, includeIntermediate, responseNode);
        return mapStationBoardResponse(responseNode, stationCode);
    }

    public List<RailRadarStationBoardTrain> getStationLiveBoard(String stationCode, int hoursAhead) {
        int clampedHours = Math.max(1, Math.min(24, hoursAhead));
        JsonNode responseNode = executeGet("/stations/" + encode(stationCode) + "/live?hours=" + clampedHours + "&includeIntermediate=true");
        return mapStationBoardResponse(responseNode, stationCode);
    }

    public LiveStationBoardResponse getLiveStationBoardDetails(String stationCode, int hours) {
        String path = "/stations/" + encode(stationCode) + "/live?hours=" + hours + "&includeIntermediate=true";
        JsonNode responseNode = executeGet(path);
        logger.debug("RailRadar live station board response for '{}' (hours={}): {}", stationCode, hours, responseNode);
        return mapLiveStationBoard(responseNode, hours, stationCode);
    }

    private LiveStationBoardResponse mapLiveStationBoard(JsonNode responseNode, int hours, String currentStationCode) {
        JsonNode dataNode = dataNode(responseNode);
        if (dataNode == null || dataNode.isNull()) {
            throw new ResourceNotFoundException("Live station board details not found");
        }

        // 1. Parse station block
        JsonNode stationNode = dataNode.get("station");
        String code = text(stationNode, "code");
        String name = text(stationNode, "name");
        String city = text(stationNode, "city");
        Double lat = decimal(stationNode, "lat", "latitude");
        Double lng = decimal(stationNode, "lng", "longitude");
        LiveStationBoardResponse.StationInfo stationInfo = new LiveStationBoardResponse.StationInfo(code, name, city, lat, lng);

        // 2. Parse window block
        JsonNode windowNode = dataNode.get("window");
        String from = text(windowNode, "from");
        String to = text(windowNode, "to");
        LiveStationBoardResponse.WindowInfo windowInfo = new LiveStationBoardResponse.WindowInfo(from, to, hours);

        // 3. Parse trains block
        List<LiveStationBoardResponse.LiveStationBoardTrain> trainsList = new ArrayList<>();
        JsonNode trainsNode = dataNode.has("trains") ? dataNode.get("trains") :
                              dataNode.has("board") ? dataNode.get("board") :
                              dataNode.has("services") ? dataNode.get("services") :
                              (dataNode.isArray() ? dataNode : null);
        if (trainsNode != null && trainsNode.isArray()) {
            for (JsonNode item : trainsNode) {
                JsonNode train = item != null && item.has("train") ? item.get("train") : item;
                JsonNode stop = item != null && item.has("stop") ? item.get("stop") : item;
                JsonNode live = item != null && item.has("live") ? item.get("live") : item;

                String trainNumber = firstText(train, item, "number", "trainNumber", "train_no", "trainNo");
                String trainName = firstText(train, item, "name", "trainName", "train_name");
                String trainType = firstText(train, item, "type", "trainType", "train_type");

                JsonNode srcNode = train != null && train.has("source") ? train.get("source") : item.get("source");
                String sourceCode = stationCode(srcNode, firstText(train, item, "sourceStation", "source"));
                LiveStationBoardResponse.StationCodeName source = new LiveStationBoardResponse.StationCodeName(sourceCode, sourceCode);

                JsonNode dstNode = train != null && train.has("destination") ? train.get("destination") : item.get("destination");
                String destCode = stationCode(dstNode, firstText(train, item, "destinationStation", "destination"));
                LiveStationBoardResponse.StationCodeName destination = new LiveStationBoardResponse.StationCodeName(destCode, destCode);

                Boolean isHaltVal = bool(stop, "isHalt");
                if (isHaltVal == null) isHaltVal = bool(item, "isHalt");
                boolean isHalt = isHaltVal != null ? isHaltVal : true;
                if (currentStationCode != null && (
                        currentStationCode.equalsIgnoreCase(sourceCode) ||
                        currentStationCode.equalsIgnoreCase(destCode)
                )) {
                    isHalt = true;
                }
                StationPassType passType = isHalt ? StationPassType.STOPPING : StationPassType.PASS_THROUGH;

                String scheduledArrival = timeText(stop, "arrival", "scheduledArrival");
                String scheduledDeparture = timeText(stop, "departure", "scheduledDeparture");

                String expectedArrival = text(live, "expectedArrivalTime", "expectedArrival");
                String expectedDeparture = text(live, "expectedDepartureTime", "expectedDeparture");
                String actualArrival = text(live, "actualArrivalTime", "arrivedAt", "actualArrival");
                String actualDeparture = text(live, "actualDepartureTime", "departedAt", "actualDeparture");

                Integer delayMinutes = firstInteger(live, "delayMinutes", "delay", "delayArrival", "delayDeparture");
                if (delayMinutes == null) delayMinutes = firstInteger(item, "delayMinutes", "delay", "delayArrival", "delayDeparture");
                String platform = text(stop, "platform");
                if (platform == null) platform = text(item, "platform");
                if (platform == null || platform.equalsIgnoreCase("null") || platform.trim().isEmpty()) {
                    platform = null;
                }

                String liveType = text(live, "type", "status", "liveStatus");
                if (liveType == null || liveType.isBlank()) {
                    liveType = text(stop, "status");
                }
                if (liveType == null || liveType.isBlank()) {
                    liveType = text(item, "status");
                }
                StationTrainLiveStatus liveStatus = mapLiveStatusEnum(liveType);
                if (actualDeparture != null && !actualDeparture.isBlank()) {
                    liveStatus = StationTrainLiveStatus.DEPARTED;
                } else if (actualArrival != null && !actualArrival.isBlank()) {
                    liveStatus = StationTrainLiveStatus.ARRIVED;
                } else if (liveStatus == StationTrainLiveStatus.NOT_STARTED || liveStatus == StationTrainLiveStatus.AT_STATION) {
                    // Retain NOT_STARTED or AT_STATION from live.type
                }

                String runDaysStr = "";
                if (train != null && train.has("runDays") && train.get("runDays").isArray()) {
                    List<String> days = new ArrayList<>();
                    train.get("runDays").forEach(d -> days.add(d.asText()));
                    runDaysStr = String.join(",", days);
                }

                String journeyDate = text(live, "startDate", "start_date", "journeyDate", "journey_date");
                if (journeyDate == null || journeyDate.isBlank()) {
                    Integer rawDay = firstInteger(stop, "day", "arrivalDay");
                    Integer rawOffset = integer(stop, "dayOffset");
                    int dayOffset = rawOffset != null && rawOffset >= 0
                            ? rawOffset
                            : ((rawDay != null && rawDay > 1) ? rawDay - 1 : 0);
                    LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
                    journeyDate = today.minusDays(dayOffset).toString();
                }

                trainsList.add(new LiveStationBoardResponse.LiveStationBoardTrain(
                        trainNumber,
                        trainName,
                        trainType,
                        source,
                        destination,
                        passType,
                        scheduledArrival,
                        scheduledDeparture,
                        expectedArrival,
                        expectedDeparture,
                        delayMinutes,
                        platform,
                        liveStatus,
                        runDaysStr,
                        actualArrival,
                        actualDeparture,
                        journeyDate
                ));
            }
        }

        return new LiveStationBoardResponse(stationInfo, windowInfo, trainsList);
    }

    private StationTrainLiveStatus mapLiveStatusEnum(String type) {
        if (type == null) return StationTrainLiveStatus.UNKNOWN;
        String lower = type.toLowerCase().replace('_', '-');
        switch (lower) {
            case "not-started":
                return StationTrainLiveStatus.NOT_STARTED;
            case "upcoming":
            case "scheduled":
                return StationTrainLiveStatus.UPCOMING;
            case "at-station":
            case "arrived":
                return StationTrainLiveStatus.AT_STATION;
            case "departed":
                return StationTrainLiveStatus.DEPARTED;
            default:
                return StationTrainLiveStatus.UNKNOWN;
        }
    }

    private List<RailRadarStationBoardTrain> mapStationBoardResponse(JsonNode responseNode, String currentStationCode) {
        JsonNode dataNode = dataNode(responseNode);
        if (dataNode == null || dataNode.isNull()) return List.of();
        JsonNode trainsNode = dataNode;
        if (dataNode.isObject()) {
            if (dataNode.has("trains")) trainsNode = dataNode.get("trains");
            else if (dataNode.has("board")) trainsNode = dataNode.get("board");
            else if (dataNode.has("services")) trainsNode = dataNode.get("services");
        }
        if (trainsNode == null || !trainsNode.isArray()) return List.of();

        List<RailRadarStationBoardTrain> trains = new ArrayList<>();
        for (JsonNode item : trainsNode) {
            trains.add(mapStationBoardTrain(item, currentStationCode));
        }
        return trains;
    }

    private RailRadarStationBoardTrain mapStationBoardTrain(JsonNode item, String currentStationCode) {
        JsonNode train = item != null && item.has("train") ? item.get("train") : item;
        JsonNode stop = item != null && item.has("stop") ? item.get("stop") : item;
        JsonNode live = item != null && item.has("live") ? item.get("live") : item;
        JsonNode source = train != null && train.has("source") ? train.get("source") : item.get("source");
        JsonNode destination = train != null && train.has("destination") ? train.get("destination") : item.get("destination");
        String stopType = firstText(stop, item, "stopType", "type");
        Boolean isHalt = bool(stop, "isHalt");
        if (isHalt == null) isHalt = bool(item, "isHalt");
        if (isHalt == null && stopType != null) {
            isHalt = stopType.equalsIgnoreCase("halt") || stopType.equalsIgnoreCase("stopping") || stopType.equalsIgnoreCase("stop");
        }

        String sourceStation = stationCode(source, firstText(train, item, "sourceStation", "source"));
        String destinationStation = stationCode(destination, firstText(train, item, "destinationStation", "destination"));
        if (currentStationCode != null && (
                currentStationCode.equalsIgnoreCase(sourceStation) ||
                currentStationCode.equalsIgnoreCase(destinationStation)
        )) {
            isHalt = true;
        }

        Integer arrivalDay = firstInteger(stop, "arrivalDay", "dayOffset", "arrivalDayOffset", "day");
        if (arrivalDay == null) arrivalDay = firstInteger(item, "arrivalDay", "dayOffset", "arrivalDayOffset", "day");
        if (arrivalDay == null) arrivalDay = 0;

        return new RailRadarStationBoardTrain(
                firstText(train, item, "trainNumber", "number", "trainNo", "train_no"),
                firstText(train, item, "trainName", "name", "train_name"),
                firstText(train, item, "trainType", "type", "train_type", "category"),
                runningDays(train),
                sourceStation,
                destinationStation,
                timeText(stop, "scheduledArrival", "arrival", "arrivalTime"),
                timeText(stop, "scheduledDeparture", "departure", "departureTime"),
                firstText(live, item, "actualArrival", "arrivedAt", "liveArrival", "expectedArrival"),
                firstText(live, item, "actualDeparture", "departedAt", "liveDeparture", "expectedDeparture"),
                firstInteger(live, "delayMinutes", "delay", "delayArrival", "delayDeparture"),
                isHalt,
                firstText(live, item, "currentStatus", "status", "liveStatus"),
                arrivalDay
        );
    }
    public List<RailRadarTrainBetweenStations> getTrainsBetweenStations(String fromStationCode, String toStationCode, String date) {
        String path = "/trains/between/" + encode(fromStationCode) + "/" + encode(toStationCode);
        if (date != null && !date.isBlank()) {
            path += "?date=" + encode(date);
        }
        JsonNode responseNode = executeGet(path);
        return mapTrainsBetweenResponse(responseNode);
    }

    private List<RailRadarTrainBetweenStations> mapTrainsBetweenResponse(JsonNode responseNode) {
        if (responseNode == null || !responseNode.has("success") || !responseNode.get("success").asBoolean()) {
            return List.of();
        }
        JsonNode data = responseNode.get("data");
        if (data == null) {
            return List.of();
        }
        JsonNode trainsNode = data.has("trains") ? data.get("trains") : data;
        if (trainsNode == null || !trainsNode.isArray()) {
            return List.of();
        }
        
        List<RailRadarTrainBetweenStations> list = new ArrayList<>();
        for (JsonNode item : trainsNode) {
            JsonNode train = item.get("train");
            JsonNode from = item.get("from");
            JsonNode to = item.get("to");
            
            String runDaysStr = extractRunDays(train);
            
            list.add(new RailRadarTrainBetweenStations(
                train != null ? text(train, "number") : null,
                train != null ? text(train, "name") : null,
                train != null ? text(train, "type") : null,
                from != null ? text(from, "code") : null,
                to != null ? text(to, "code") : null,
                from != null ? text(from, "departure") : null,
                to != null ? text(to, "arrival") : null,
                integer(item, "duration"),
                runDaysStr,
                from != null ? integer(from, "sequence") : null,
                to != null ? integer(to, "sequence") : null
            ));
        }
        return list;
    }

    public List<TrainExceptionDTO> getTrainExceptions(String type) {
        String path = "/trains/exceptions";
        logger.info("RailRadar exceptions request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        return mapTrainExceptionsResponse(responseNode);
    }

    private List<TrainExceptionDTO> mapTrainExceptionsResponse(JsonNode responseNode) {
        JsonNode data = dataNode(responseNode);
        if (data == null || data.isNull()) {
            return List.of();
        }
        JsonNode trainsNode = data.has("trains") ? data.get("trains") : (data.isArray() ? data : null);
        if (trainsNode == null || !trainsNode.isArray()) {
            return List.of();
        }
        List<TrainExceptionDTO> list = new ArrayList<>();
        for (JsonNode item : trainsNode) {
            String trainNumber = text(item, "trainNumber", "train_number", "number");
            String trainName = text(item, "trainName", "train_name", "name");
            String trainType = text(item, "trainType", "train_type", "type");
            String startDate = text(item, "startDate", "start_date", "date");

            JsonNode srcNode = item.get("sourceStation");
            String srcCode = srcNode != null && srcNode.isObject() ? text(srcNode, "code") : text(item, "sourceStationCode", "sourceStation", "source");
            String srcName = srcNode != null && srcNode.isObject() ? text(srcNode, "name") : text(item, "sourceStationName", "sourceName");

            JsonNode dstNode = item.get("destinationStation");
            String dstCode = dstNode != null && dstNode.isObject() ? text(dstNode, "code") : text(item, "destinationStationCode", "destinationStation", "destination");
            String dstName = dstNode != null && dstNode.isObject() ? text(dstNode, "name") : text(item, "destinationStationName", "destinationName");

            String status = text(item, "status");
            String primaryType = text(item, "primaryType", "primary_type", "type");
            String message = text(item, "message");
            String lastUpdatedAt = text(item, "lastUpdatedAt", "last_updated_at", "updatedAt");
            String runningDays = text(item, "runningDays", "running_days", "days");
            Integer distance = firstInteger(item, "distance", "distanceKm");
            Integer duration = firstInteger(item, "duration", "durationMinutes");

            List<TrainExceptionDTO.ExceptionDetail> details = new ArrayList<>();
            List<String> skippedStations = new ArrayList<>();
            collectSkippedStationsFromNode(item, skippedStations);

            JsonNode excArray = item.get("exceptions");
            if (excArray != null && excArray.isArray()) {
                for (JsonNode exc : excArray) {
                    details.add(new TrainExceptionDTO.ExceptionDetail(
                        text(exc, "type"),
                        text(exc, "message")
                    ));
                    collectSkippedStationsFromNode(exc, skippedStations);
                    JsonNode multiArr = exc.get("multipleExceptions");
                    if (multiArr != null && multiArr.isArray()) {
                        for (JsonNode sub : multiArr) {
                            String subType = text(sub, "type");
                            String subMsg = text(sub, "message");
                            if ((subType != null && !subType.isBlank()) || (subMsg != null && !subMsg.isBlank())) {
                                details.add(new TrainExceptionDTO.ExceptionDetail(subType, subMsg));
                            }
                            collectSkippedStationsFromNode(sub, skippedStations);
                        }
                    }
                }
            }

            if ((primaryType == null || primaryType.isBlank()) && !details.isEmpty() && details.get(0).type() != null) {
                primaryType = details.get(0).type();
            }
            StringBuilder combined = new StringBuilder();
            if (primaryType != null) combined.append(primaryType).append(' ');
            if (status != null) combined.append(status).append(' ');
            if (message != null) combined.append(message).append(' ');
            for (TrainExceptionDTO.ExceptionDetail det : details) {
                if (det.type() != null) combined.append(det.type()).append(' ');
                if (det.message() != null) combined.append(det.message()).append(' ');
            }
            String fullText = combined.toString().toUpperCase();
            if (fullText.contains("PARTIAL") || fullText.contains("SHORT TERMINAT") || fullText.contains("SHORT ORIGINAT")
                    || fullText.contains("SHORT-TERMINAT") || fullText.contains("SHORT-ORIGINAT")) {
                primaryType = "PARTIALLY_CANCELLED";
            } else if (primaryType == null || primaryType.isBlank() || "MULTIPLE".equalsIgnoreCase(primaryType)) {
                if (fullText.contains("CANCEL")) {
                    primaryType = "CANCELLED";
                } else if (fullText.contains("DIVERT")) {
                    primaryType = "DIVERTED";
                } else if (fullText.contains("RESCHED")) {
                    primaryType = "RESCHEDULED";
                } else {
                    primaryType = status != null && !status.isBlank() ? status : "DISRUPTED";
                }
            }

            list.add(new TrainExceptionDTO(
                trainNumber,
                trainName,
                trainType,
                startDate,
                srcCode,
                srcName,
                dstCode,
                dstName,
                status,
                primaryType,
                message,
                details,
                lastUpdatedAt,
                runningDays,
                distance,
                duration,
                skippedStations.isEmpty() ? null : List.copyOf(skippedStations)
            ));
        }
        return list;
    }

    private void collectSkippedStationsFromNode(JsonNode node, List<String> sink) {
        if (node == null || node.isNull()) return;
        for (String field : new String[]{"skippedStations", "skipped_stations", "skipped", "stationsSkipped", "stations_skipped"}) {
            JsonNode arr = node.get(field);
            if (arr == null || arr.isNull()) continue;
            if (arr.isArray()) {
                for (JsonNode entry : arr) {
                    String label = extractSkippedStationLabel(entry);
                    if (label != null && !sink.contains(label)) {
                        sink.add(label);
                    }
                }
            } else if (arr.isTextual()) {
                for (String part : arr.asText().split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty() && !sink.contains(trimmed)) {
                        sink.add(trimmed);
                    }
                }
            }
        }
    }

    private String extractSkippedStationLabel(JsonNode entry) {
        if (entry == null || entry.isNull()) return null;
        if (entry.isTextual()) {
            String t = entry.asText().trim();
            return t.isEmpty() ? null : t;
        }
        String name = text(entry, "stationName", "station_name", "name");
        String code = text(entry, "stationCode", "station_code", "code");
        if (name != null && !name.isBlank() && code != null && !code.isBlank() && !name.toUpperCase().contains("(" + code.toUpperCase() + ")")) {
            return name.trim() + " (" + code.trim().toUpperCase() + ")";
        }
        if (name != null && !name.isBlank()) return name.trim();
        return (code != null && !code.isBlank()) ? code.trim().toUpperCase() : null;
    }

    public TrainExceptionSummaryDTO getTrainExceptionsSummary() {
        String path = "/trains/exceptions/summary";
        logger.info("RailRadar exceptions summary request: GET {}", path);
        try {
            JsonNode responseNode = executeGet(path);
            JsonNode data = dataNode(responseNode);
            if (data == null || data.isNull()) {
                return new TrainExceptionSummaryDTO(0, 0, 0, 0, 0, 0, 0, null);
            }
            return new TrainExceptionSummaryDTO(
                integer(data, "total"),
                integer(data, "cancelled"),
                firstInteger(data, "partiallyCancelled", "partially_cancelled"),
                firstInteger(data, "partialSource", "partial_source"),
                firstInteger(data, "partialDestination", "partial_destination"),
                integer(data, "diverted"),
                integer(data, "rescheduled"),
                text(data, "updatedAt", "updated_at")
            );
        } catch (Exception e) {
            logger.warn("RailRadar exceptions summary call failed: {}", e.getMessage());
            return new TrainExceptionSummaryDTO(0, 0, 0, 0, 0, 0, 0, null);
        }
    }

    public TrainDelayReportDTO getTrainDelayReport(String trainNumber) {
        String path = "/trains/" + encode(trainNumber) + "/delay";
        logger.info("RailRadar train delay request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        return parseTrainDelayReport(trainNumber, responseNode);
    }

    TrainDelayReportDTO parseTrainDelayReport(String trainNumber, JsonNode responseNode) {
        JsonNode data = dataNode(responseNode);
        if (data == null || data.isNull()) {
            return new TrainDelayReportDTO(
                trainNumber,
                null,
                null,
                null,
                null,
                null,
                null,
                "Historical punctuality data is currently unavailable for this train."
            );
        }

        String resolvedTrainNumber = firstText(data, responseNode, "trainNumber", "number", "train_number");
        if (resolvedTrainNumber == null || resolvedTrainNumber.isBlank()) {
            resolvedTrainNumber = trainNumber;
        }
        String trainName = firstText(data, responseNode, "trainName", "name", "train_name");

        JsonNode summaryNode = firstObjectNode(data, "summary", "overall", "statistics", "stats", "metrics");

        Integer avgArr = firstNumericInt(data, summaryNode,
                "avgArrivalDelayMinutes", "averageArrivalDelay", "avgDelayMinutes",
                "averageDelay", "arrivalDelayMinutes", "arrivalDelay");
        Integer avgDep = firstNumericInt(data, summaryNode,
                "avgDepartureDelayMinutes", "averageDepartureDelay",
                "departureDelayMinutes", "departureDelay");
        Double ontimePct = firstNumericDouble(data, summaryNode,
                "ontimePercentage", "onTimePercentage", "ontime_percentage",
                "on_time_percentage", "punctualityPercentage");
        Integer samples = firstNumericInt(data, summaryNode,
                "totalRunsSampled", "samples", "runsSampled", "sampleCount", "totalRuns");
        String grade = firstText(data, summaryNode, "punctualityGrade", "grade");
        String remarks = firstText(data, summaryNode, "remarks", "summary", "message");
        if (remarks == null || remarks.isBlank()) {
            remarks = text(responseNode, "message");
        }

        // RailRadar /v1/trains/{number}/delay typically returns station-by-station metrics inside data.route[]
        JsonNode routeNode = firstArrayNode(data, "route", "stations", "stationDelays", "stops");
        List<TrainDelayReportDTO.StationDelayDTO> stationDelays = new ArrayList<>();
        Integer maxDelayMinutes = null;
        String maxDelayStationCode = null;
        String maxDelayStationName = null;

        if (routeNode != null && !routeNode.isEmpty()) {
            double arrSum = 0.0;
            int arrCount = 0;
            double depSum = 0.0;
            int depCount = 0;
            double ontimeSum = 0.0;
            int ontimeCount = 0;
            for (JsonNode stop : routeNode) {
                String stopCode = text(stop, "stationCode", "code", "station_code");
                String stopName = text(stop, "stationName", "name", "station_name");
                Integer stopArr = parseNumericInt(stop, "averageArrivalDelay", "avgArrivalDelayMinutes", "avgDelayMinutes", "averageDelay", "arrivalDelayMinutes", "arrivalDelay");
                if (stopArr != null) {
                    arrSum += stopArr;
                    arrCount++;
                }
                Integer stopDep = parseNumericInt(stop, "averageDepartureDelay", "avgDepartureDelayMinutes", "departureDelayMinutes", "departureDelay");
                if (stopDep != null) {
                    depSum += stopDep;
                    depCount++;
                }
                Double stopOntime = parseNumericDouble(stop, "onTimePercentage", "ontimePercentage", "on_time_percentage", "ontime_percentage");
                if (stopOntime != null) {
                    ontimeSum += stopOntime;
                    ontimeCount++;
                }

                stationDelays.add(new TrainDelayReportDTO.StationDelayDTO(
                    stopCode,
                    stopName,
                    stopArr,
                    stopDep,
                    stopOntime != null ? Math.max(0.0, Math.min(100.0, Math.round(stopOntime * 10.0) / 10.0)) : null
                ));

                Integer peakStopDelay = stopArr != null ? stopArr : stopDep;
                if (stopArr != null && stopDep != null) {
                    peakStopDelay = Math.max(stopArr, stopDep);
                }
                if (peakStopDelay != null && (maxDelayMinutes == null || peakStopDelay > maxDelayMinutes)) {
                    maxDelayMinutes = peakStopDelay;
                    maxDelayStationCode = stopCode;
                    maxDelayStationName = stopName;
                }
            }
            if (avgArr == null && arrCount > 0) {
                avgArr = (int) Math.round(arrSum / arrCount);
            }
            if (avgDep == null && depCount > 0) {
                avgDep = (int) Math.round(depSum / depCount);
            }
            if (ontimePct == null && ontimeCount > 0) {
                ontimePct = Math.round((ontimeSum / ontimeCount) * 10.0) / 10.0;
            }
        }

        if (ontimePct != null) {
            ontimePct = Math.max(0.0, Math.min(100.0, Math.round(ontimePct * 10.0) / 10.0));
        }

        if (grade != null && grade.toUpperCase().startsWith("GRADE ")) {
            grade = grade.substring(6).trim();
        }
        if ((grade == null || grade.isBlank()) && (ontimePct != null || avgArr != null)) {
            grade = computePunctualityGrade(ontimePct, avgArr);
        }

        if ((remarks == null || remarks.isBlank()) && ontimePct == null && avgArr == null && avgDep == null) {
            remarks = "No historical punctuality data available from RailRadar for this train.";
        }

        return new TrainDelayReportDTO(
            resolvedTrainNumber,
            trainName,
            avgArr,
            avgDep,
            ontimePct,
            samples,
            grade != null && !grade.isBlank() ? grade : null,
            remarks,
            maxDelayMinutes,
            maxDelayStationCode,
            maxDelayStationName,
            stationDelays
        );
    }

    private JsonNode firstObjectNode(JsonNode parent, String... names) {
        if (parent == null || parent.isNull()) return null;
        for (String name : names) {
            JsonNode child = parent.get(name);
            if (child != null && child.isObject()) return child;
        }
        return null;
    }

    private JsonNode firstArrayNode(JsonNode parent, String... names) {
        if (parent == null || parent.isNull()) return null;
        for (String name : names) {
            JsonNode child = parent.get(name);
            if (child != null && child.isArray()) return child;
        }
        return null;
    }

    private Integer firstNumericInt(JsonNode primary, JsonNode fallback, String... names) {
        Integer v = parseNumericInt(primary, names);
        return v != null ? v : parseNumericInt(fallback, names);
    }

    private Double firstNumericDouble(JsonNode primary, JsonNode fallback, String... names) {
        Double v = parseNumericDouble(primary, names);
        return v != null ? v : parseNumericDouble(fallback, names);
    }

    private Integer parseNumericInt(JsonNode node, String... names) {
        Double d = parseNumericDouble(node, names);
        return d != null ? (int) Math.round(d) : null;
    }

    private Double parseNumericDouble(JsonNode node, String... names) {
        if (node == null || node.isNull()) return null;
        for (String name : names) {
            JsonNode val = node.get(name);
            if (val == null || val.isNull()) continue;
            if (val.isNumber()) {
                double d = val.asDouble();
                if (!Double.isNaN(d) && !Double.isInfinite(d)) return d;
            } else if (val.isTextual()) {
                String s = val.asText().trim().replace("%", "");
                if (s.matches("-?\\d+(\\.\\d+)?")) {
                    try {
                        return Double.parseDouble(s);
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    private String computePunctualityGrade(Double ontimePct, Integer avgArrDelay) {
        if (ontimePct != null) {
            if (ontimePct >= 90.0) return "A+";
            if (ontimePct >= 80.0) return "A";
            if (ontimePct >= 65.0) return "B";
            if (ontimePct >= 50.0) return "C";
            return "D";
        }
        if (avgArrDelay != null) {
            if (avgArrDelay <= 5) return "A+";
            if (avgArrDelay <= 15) return "A";
            if (avgArrDelay <= 30) return "B";
            if (avgArrDelay <= 60) return "C";
            return "D";
        }
        return null;
    }

    public TrainFareDTO getTrainFare(String trainNumber, String source, String destination) {
        String path = "/trains/" + encode(trainNumber) + "/fare";
        if (source != null && !source.isBlank() && destination != null && !destination.isBlank()) {
            path += "?source=" + encode(source) + "&destination=" + encode(destination);
        }
        logger.info("RailRadar train fare request: GET {}", path);
        JsonNode responseNode = executeGet(path);
        JsonNode data = dataNode(responseNode);
        if (data == null || data.isNull()) {
            return null;
        }
        List<TrainFareDTO.ClassFare> fares = new ArrayList<>();
        JsonNode faresNode = data.has("fares") ? data.get("fares") 
            : (data.has("classes") ? data.get("classes") 
            : (data.has("classFares") ? data.get("classFares") 
            : (data.has("fareDetails") ? data.get("fareDetails") : null)));
        if (faresNode != null && faresNode.isArray()) {
            for (JsonNode f : faresNode) {
                fares.add(new TrainFareDTO.ClassFare(
                    text(f, "classCode", "code", "class"),
                    text(f, "className", "name"),
                    firstInteger(f, "baseFare", "base_fare"),
                    firstInteger(f, "totalFare", "total_fare", "fare")
                ));
            }
        }
        Integer distVal = firstInteger(data, "distance", "distanceKm", "distance_km");
        int dist = (distVal != null && distVal > 0) ? distVal : 0;
        if (fares.isEmpty()) {
            return null;
        }
        return new TrainFareDTO(
            text(data, "trainNumber", "number") != null ? text(data, "trainNumber", "number") : trainNumber,
            text(data, "trainName", "name"),
            text(data, "source", "fromStation", "sourceStation") != null ? text(data, "source", "fromStation", "sourceStation") : source,
            text(data, "destination", "toStation", "destinationStation") != null ? text(data, "destination", "toStation", "destinationStation") : destination,
            dist,
            fares
        );
    }

    private List<TrainFareDTO.ClassFare> calculateDistanceBasedFares(int dist) {
        List<TrainFareDTO.ClassFare> fares = new ArrayList<>();
        int d = Math.max(10, dist);

        // 2S (Second Sitting Reserved)
        int b2S;
        if (d <= 50) b2S = 35;
        else if (d <= 150) b2S = (int) Math.round(35 + (d - 50) * 0.35);
        else if (d <= 300) b2S = (int) Math.round(70 + (d - 150) * 0.333);
        else if (d <= 600) b2S = (int) Math.round(120 + (d - 300) * 0.28);
        else b2S = (int) Math.round(204 + (d - 600) * 0.22);
        int tot2S = (int) Math.round((b2S + 15 + 15) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("2S", "Second Sitting", b2S, tot2S));

        // SL (Sleeper Class - Min Chargeable Distance: 200 km)
        int bSL;
        if (d <= 200) bSL = 150;
        else if (d <= 300) bSL = (int) Math.round(150 + (d - 200) * 0.385);
        else if (d <= 600) bSL = (int) Math.round(188 + (d - 300) * 0.50);
        else if (d <= 1000) bSL = (int) Math.round(338 + (d - 600) * 0.42);
        else if (d <= 1500) bSL = (int) Math.round(506 + (d - 1000) * 0.32);
        else if (d <= 1675) bSL = (int) Math.round(666 + (d - 1500) * 0.222);
        else if (d <= 2000) bSL = (int) Math.round(705 + (d - 1675) * 0.110);
        else bSL = (int) Math.round(741 + (d - 2000) * 0.072);
        int totSL = (int) Math.round((bSL + 20 + 30) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("SL", "Sleeper Class", bSL, totSL));

        // CC (AC Chair Car - Min Chargeable Distance: 150 km)
        int bCC;
        if (d <= 150) bCC = 260;
        else if (d <= 300) bCC = (int) Math.round(260 + (d - 150) * 0.90);
        else if (d <= 600) bCC = (int) Math.round(395 + (d - 300) * 0.85);
        else if (d <= 1000) bCC = (int) Math.round(650 + (d - 600) * 0.70);
        else bCC = (int) Math.round(930 + (d - 1000) * 0.55);
        int totCC = (int) Math.round(((bCC + 40 + 45) * 1.05) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("CC", "AC Chair Car", bCC, totCC));

        // 3E (AC 3 Tier Economy - Min Chargeable Distance: 300 km, Base: 453 -> Total SF: ₹565, Exp: ₹520)
        int b3E;
        if (d <= 300) b3E = 453;
        else if (d <= 600) b3E = (int) Math.round(453 + (d - 300) * 1.22);
        else if (d <= 1000) b3E = (int) Math.round(819 + (d - 600) * 1.05);
        else if (d <= 1500) b3E = (int) Math.round(1239 + (d - 1000) * 0.60);
        else if (d <= 1675) b3E = (int) Math.round(1539 + (d - 1500) * 0.46);
        else b3E = (int) Math.round(1620 + (d - 1675) * 0.33);
        int tot3E = (int) Math.round(((b3E + 40 + 45) * 1.05) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("3E", "AC 3 Economy", b3E, tot3E));

        // 3A (AC 3 Tier - Min Chargeable Distance: 300 km)
        int b3A;
        if (d <= 300) b3A = 453;
        else if (d <= 600) b3A = (int) Math.round(453 + (d - 300) * 1.32);
        else if (d <= 1000) b3A = (int) Math.round(849 + (d - 600) * 1.21);
        else if (d <= 1500) b3A = (int) Math.round(1333 + (d - 1000) * 0.64);
        else if (d <= 1675) b3A = (int) Math.round(1653 + (d - 1500) * 0.46);
        else b3A = (int) Math.round(1734 + (d - 1675) * 0.36);
        int tot3A = (int) Math.round(((b3A + 40 + 45) * 1.05) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("3A", "AC 3 Tier", b3A, tot3A));

        // 2A (AC 2 Tier - Min Chargeable Distance: 300 km)
        int b2A;
        if (d <= 300) b2A = 638;
        else if (d <= 600) b2A = (int) Math.round(638 + (d - 300) * 1.95);
        else if (d <= 1000) b2A = (int) Math.round(1223 + (d - 600) * 1.83);
        else if (d <= 1500) b2A = (int) Math.round(1955 + (d - 1000) * 0.90);
        else if (d <= 1675) b2A = (int) Math.round(2405 + (d - 1500) * 0.51);
        else b2A = (int) Math.round(2495 + (d - 1675) * 0.60);
        int tot2A = (int) Math.round(((b2A + 50 + 45) * 1.05) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("2A", "AC 2 Tier", b2A, tot2A));

        // 1A (AC First Class - Min Chargeable Distance: 300 km)
        int b1A;
        if (d <= 300) b1A = 1115;
        else if (d <= 600) b1A = (int) Math.round(1115 + (d - 300) * 3.10);
        else if (d <= 1000) b1A = (int) Math.round(2045 + (d - 600) * 3.05);
        else if (d <= 1500) b1A = (int) Math.round(3265 + (d - 1000) * 1.50);
        else if (d <= 1675) b1A = (int) Math.round(4015 + (d - 1500) * 1.18);
        else b1A = (int) Math.round(4222 + (d - 1675) * 0.95);
        int tot1A = (int) Math.round(((b1A + 60 + 75) * 1.05) / 5.0) * 5;
        fares.add(new TrainFareDTO.ClassFare("1A", "AC First Class", b1A, tot1A));

        return fares;
    }

    
    public List<JourneyOptionDto> planMultiStopJourneys(List<String> stations, String date, Integer maxTransfers) {
        if (stations == null || stations.size() < 2) return List.of();

        List<Map<String, Object>> stopsList = new ArrayList<>();
        for (String s : stations) {
            if (s != null && !s.isBlank()) {
                Map<String, Object> stopObj = new HashMap<>();
                stopObj.put("station", s.trim().toUpperCase());
                stopsList.add(stopObj);
            }
        }
        if (stopsList.size() < 2) return List.of();

        Map<String, Object> reqBody = new HashMap<>();
        reqBody.put("stops", stopsList);
        if (date != null && !date.isBlank()) {
            reqBody.put("date", date.trim());
        }
        reqBody.put("maxTransfers", maxTransfers != null ? maxTransfers : 1);
        reqBody.put("minTransferMinutes", 30);
        reqBody.put("maxItineraries", 20);

        String path = "/journeys/plan";
        logger.info("RailRadar multi-stop journey plan request: POST {}", path);
        try {
            JsonNode root = executePost(path, reqBody);
            return mapJourneysPlanResponse(root);
        } catch (Exception e) {
            logger.warn("RailRadar /journeys/plan failed: {}", e.getMessage());
            return List.of();
        }
    }

    private List<JourneyOptionDto> mapJourneysPlanResponse(JsonNode root) {
        if (root == null || !root.has("success") || !root.get("success").asBoolean()) {
            return List.of();
        }
        JsonNode data = root.get("data");
        if (data == null || !data.has("segments")) {
            return List.of();
        }

        List<JourneyOptionDto> result = new ArrayList<>();
        JsonNode segments = data.get("segments");
        if (!segments.isArray()) return List.of();

        for (JsonNode seg : segments) {
            JsonNode plan = seg.get("plan");
            if (plan == null) continue;

            // 1. Direct options
            JsonNode directNode = plan.get("direct");
            if (directNode != null && directNode.isArray()) {
                for (JsonNode item : directNode) {
                    JsonNode train = item.get("train");
                    JsonNode from = item.get("from");
                    JsonNode to = item.get("to");

                    String trainNum = train != null ? text(train, "number") : null;
                    String trainName = train != null ? text(train, "name") : null;
                    String fromCode = from != null ? text(from, "code") : null;
                    String fromName = from != null ? text(from, "name") : null;
                    String depStr = from != null ? text(from, "departure") : null;
                    String toCode = to != null ? text(to, "code") : null;
                    String toName = to != null ? text(to, "name") : null;
                    String arrStr = to != null ? text(to, "arrival") : null;
                    Integer durMins = integer(item, "durationMinutes");
                    Double distKm = doubleVal(item, "distanceKm");

                    LocalTime depTime = parseLocalTime(depStr);
                    LocalTime arrTime = parseLocalTime(arrStr);

                    String directRunDays = extractRunDays(train);
                    if (directRunDays == null || directRunDays.isBlank()) {
                        directRunDays = extractRunDays(item);
                    }

                    result.add(new JourneyOptionDto(
                        true,
                        trainNum,
                        trainName,
                        fromCode,
                        fromName,
                        depTime,
                        toCode,
                        toName,
                        arrTime,
                        null, null, null, null, null, null,
                        0, null,
                        durMins != null ? durMins : 0,
                        directRunDays, null,
                        distKm, null, distKm
                    ));
                }
            }

            // 2. Itineraries (Connecting options)
            JsonNode itinNode = plan.get("itineraries");
            if (itinNode != null && itinNode.isArray()) {
                for (JsonNode item : itinNode) {
                    JsonNode legs = item.get("legs");
                    JsonNode transfers = item.get("transfers");

                    if (legs != null && legs.isArray() && legs.size() >= 2) {
                        JsonNode leg1 = legs.get(0);
                        JsonNode leg2 = legs.get(1);

                        JsonNode t1Train = leg1.get("train");
                        JsonNode t1From = leg1.get("from");
                        JsonNode t1To = leg1.get("to");

                        JsonNode t2Train = leg2.get("train");
                        JsonNode t2From = leg2.get("from");
                        JsonNode t2To = leg2.get("to");

                        String firstNum = t1Train != null ? text(t1Train, "number") : null;
                        String firstName = t1Train != null ? text(t1Train, "name") : null;
                        String originCode = t1From != null ? text(t1From, "code") : null;
                        String originName = t1From != null ? text(t1From, "name") : null;
                        LocalTime originDep = parseLocalTime(t1From != null ? text(t1From, "departure") : null);

                        String secondNum = t2Train != null ? text(t2Train, "number") : null;
                        String secondName = t2Train != null ? text(t2Train, "name") : null;
                        String destCode = t2To != null ? text(t2To, "code") : null;
                        String destName = t2To != null ? text(t2To, "name") : null;
                        LocalTime destArr = parseLocalTime(t2To != null ? text(t2To, "arrival") : null);

                        // Transfer Station Details
                        String transCode = t1To != null ? text(t1To, "code") : null;
                        String transName = t1To != null ? text(t1To, "name") : null;
                        LocalTime transArr = parseLocalTime(t1To != null ? text(t1To, "arrival") : null);
                        LocalTime transDep = parseLocalTime(t2From != null ? text(t2From, "departure") : null);

                        Integer waitMins = 0;
                        String risk = null;
                        if (transfers != null && transfers.isArray() && transfers.size() > 0) {
                            JsonNode tr0 = transfers.get(0);
                            waitMins = integer(tr0, "waitMinutes");
                            risk = text(tr0, "risk");
                        }

                        Integer totalDur = integer(item, "totalDurationMinutes");
                        Double totalDist = doubleVal(item, "totalDistanceKm");
                        Double dist1 = doubleVal(leg1, "distanceKm");
                        Double dist2 = doubleVal(leg2, "distanceKm");

                        String firstRunDays = extractRunDays(t1Train);
                        String secondRunDays = extractRunDays(t2Train);

                        result.add(new JourneyOptionDto(
                            false,
                            firstNum,
                            firstName,
                            originCode,
                            originName,
                            originDep,
                            destCode,
                            destName,
                            destArr,
                            secondNum,
                            secondName,
                            transCode,
                            transName,
                            transArr,
                            transDep,
                            waitMins != null ? waitMins : 0,
                            risk,
                            totalDur != null ? totalDur : 0,
                            firstRunDays != null ? firstRunDays : "mon,tue,wed,thu,fri,sat,sun",
                            secondRunDays != null ? secondRunDays : "mon,tue,wed,thu,fri,sat,sun",
                            dist1, dist2, totalDist
                        ));
                    }
                }
            }
        }

        return result;
    }

    private String extractRunDays(JsonNode trainNode) {
        if (trainNode == null) return null;
        String[] keys = {"runDays", "runningDays", "days", "runsOn", "running_days", "run_days", "runs_on"};
        for (String k : keys) {
            if (trainNode.has(k)) {
                JsonNode rd = trainNode.get(k);
                if (rd.isArray()) {
                    List<String> days = new ArrayList<>();
                    rd.forEach(d -> {
                        String s = d.asText().trim().toLowerCase();
                        if (!s.isBlank()) days.add(s);
                    });
                    if (!days.isEmpty()) return String.join(",", days);
                } else if (rd.isObject()) {
                    List<String> days = new ArrayList<>();
                    rd.fieldNames().forEachRemaining(dayKey -> {
                        JsonNode val = rd.get(dayKey);
                        if ((val.isBoolean() && val.asBoolean()) 
                                || (val.isNumber() && val.asInt() > 0) 
                                || (val.isTextual() && val.asText().equalsIgnoreCase("true"))) {
                            days.add(dayKey.trim().toLowerCase());
                        }
                    });
                    if (!days.isEmpty()) return String.join(",", days);
                } else if (rd.isTextual() && !rd.asText().isBlank()) {
                    return rd.asText().trim().toLowerCase();
                }
            }
        }
        return null;
    }

    private LocalTime parseLocalTime(String timeStr) {
        if (timeStr == null || timeStr.isBlank()) return null;
        try {
            String clean = timeStr.trim();
            if (clean.contains("T")) {
                clean = clean.substring(clean.indexOf('T') + 1);
            }
            if (clean.matches("^\\d:\\d{2}.*")) {
                clean = "0" + clean;
            }
            if (clean.length() >= 5) {
                return LocalTime.parse(clean.substring(0, 5));
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Double doubleVal(JsonNode node, String field) {
        if (node != null && node.has(field) && !node.get(field).isNull()) {
            return node.get(field).asDouble();
        }
        return null;
    }

    public JourneyOverlayDTO getJourneyOverlay(Object requestBody) {
        String path = "/journeys/overlay";
        logger.info("RailRadar journey overlay request: POST {}", path);
        JsonNode responseNode = executePost(path, requestBody);
        JsonNode data = dataNode(responseNode);
        if (data == null || data.isNull()) {
            return new JourneyOverlayDTO(List.of());
        }
        List<JourneyOverlayDTO.LegDelay> delays = new ArrayList<>();
        JsonNode delaysNode = data.has("delays") ? data.get("delays") : (data.isArray() ? data : null);
        if (delaysNode != null && delaysNode.isArray()) {
            for (JsonNode d : delaysNode) {
                delays.add(new JourneyOverlayDTO.LegDelay(
                    text(d, "train", "trainNumber"),
                    text(d, "station", "stationCode"),
                    integer(d, "dayOfWeek"),
                    firstInteger(d, "arrivalDelayMinutes", "arrivalDelay"),
                    firstInteger(d, "departureDelayMinutes", "departureDelay"),
                    integer(d, "samples"),
                    integer(d, "maxDelayMinutes"),
                    integer(d, "ontimeCount")
                ));
            }
        }
        return new JourneyOverlayDTO(delays);
    }

    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
    private JsonNode dataNode(JsonNode responseNode) {
        if (responseNode == null) return null;
        JsonNode dataNode = responseNode.get("data");
        return dataNode == null || dataNode.isNull() ? null : dataNode;
    }

    private RailRadarTrain mapTrain(JsonNode trainNode, JsonNode routeNode) {
        if (trainNode == null || trainNode.isNull()) return null;
        List<RailRadarTrainStation> stations = new ArrayList<>();
        if (routeNode != null && routeNode.isArray()) {
            for (JsonNode stop : routeNode) {
                stations.add(mapTrainStation(stop));
            }
        }
        return new RailRadarTrain(
                text(trainNode, "trainNumber", "number"),
                text(trainNode, "trainName", "name"),
                text(trainNode, "trainType", "type"),
                text(trainNode, "category"),
                stationCode(trainNode.get("source"), text(trainNode, "sourceStation")),
                stationCode(trainNode.get("destination"), text(trainNode, "destinationStation")),
                integer(trainNode, "distance"),
                integer(trainNode, "duration"),
                runningDays(trainNode),
                true,
                text(trainNode, "coachPosition", "coach_position"),
                stations
        );
    }

    private RailRadarTrainStation mapTrainStation(JsonNode stop) {
        return new RailRadarTrainStation(
                integer(stop, "sequence"),
                stationInfo(stop),
                bool(stop, "isHalt"),
                timeText(stop, "arrival", "scheduledArrival"),
                timeText(stop, "departure", "scheduledDeparture"),
                integer(stop, "arrivalDay"),
                integer(stop, "departureDay"),
                decimal(stop, "distance"),
                decimal(stop, "speedToNextStationKmph")
        );
    }

    private RailRadarTrainLiveStatus mapLiveStatus(String requestedTrainNumber, JsonNode rootNode, JsonNode dataNode) {
        if (dataNode == null || dataNode.isNull()) return null;
        JsonNode route = dataNode.has("route") ? dataNode.get("route") : dataNode.get("stations");
        JsonNode current = dataNode.get("currentLocation");
        JsonNode previousHalt = dataNode.get("previousHalt");
        JsonNode nextHalt = dataNode.get("nextHalt");
        String currentCode = text(current, "stationCode", "code", "currentStationCode");
        JsonNode currentStop = findRouteStop(route, currentCode);
        List<RailRadarLiveStationStatus> stations = new ArrayList<>();
        List<String> skippedStations = new ArrayList<>();
        JsonNode skippedNode = dataNode.get("skippedStations");
        if (skippedNode == null) skippedNode = dataNode.get("skipped_stations");
        if (skippedNode != null && skippedNode.isArray()) {
            for (JsonNode sn : skippedNode) {
                if (sn.isTextual()) skippedStations.add(sn.asText());
                else if (sn.has("stationCode")) skippedStations.add(sn.get("stationCode").asText());
                else if (sn.has("code")) skippedStations.add(sn.get("code").asText());
            }
        }

        if (route != null && route.isArray()) {
            for (JsonNode stop : route) {
                String stopStatus = text(stop, "status");
                boolean stopCancelled = Boolean.TRUE.equals(bool(stop, "isCancelled", "is_cancelled", "cancelled"));
                boolean stopSkipped = Boolean.TRUE.equals(bool(stop, "isSkipped", "is_skipped", "skipped"));
                RailRadarStationInfo sInfo = stationInfo(stop);
                String stopCode = sInfo != null && sInfo.code() != null ? sInfo.code() : text(stop, "stationCode", "code");

                if (stopCode != null && (stopCancelled || stopSkipped || (stopStatus != null && (stopStatus.toLowerCase().contains("cancel") || stopStatus.toLowerCase().contains("skip"))))) {
                    String normSkipCode = stopCode.trim().toUpperCase();
                    if (!normSkipCode.isEmpty() && !skippedStations.contains(normSkipCode)) {
                        skippedStations.add(normSkipCode);
                    }
                }

                String platform = text(stop, "platform", "platformNumber", "platform_number");
                if (platform != null && (platform.equalsIgnoreCase("null") || platform.trim().isEmpty())) {
                    platform = null;
                }

                String rawActualArrival = text(stop, "actualArrival");
                String rawActualDeparture = text(stop, "actualDeparture");
                String rawExpectedArrival = text(stop, "expectedArrival", "expectedArrivalTime");
                String rawExpectedDeparture = text(stop, "expectedDeparture", "expectedDepartureTime");
                String provenance = text(stop, "provenance");
                String provLower = provenance != null ? provenance.trim().toLowerCase() : "";
                boolean isNonActualProvenance = provLower.equals("predicted")
                        || provLower.equals("estimated")
                        || provLower.equals("calculated")
                        || provLower.equals("inferred")
                        || provLower.equals("projected")
                        || provLower.equals("interpolated")
                        || provLower.equals("scheduled")
                        || provLower.equals("timetable")
                        || provLower.equals("forecast");
                boolean isUpcoming = stopStatus != null && (stopStatus.equalsIgnoreCase("upcoming") || stopStatus.equalsIgnoreCase("scheduled"));
                boolean isPredicted = isNonActualProvenance || isUpcoming;

                String confirmedActualArrival = null;
                String confirmedActualDeparture = null;
                String resolvedExpectedArrival = rawExpectedArrival;
                String resolvedExpectedDeparture = rawExpectedDeparture;

                if (isPredicted) {
                    if (resolvedExpectedArrival == null || resolvedExpectedArrival.isBlank()) {
                        resolvedExpectedArrival = rawActualArrival;
                    }
                    if (resolvedExpectedDeparture == null || resolvedExpectedDeparture.isBlank()) {
                        resolvedExpectedDeparture = rawActualDeparture;
                    }
                } else {
                    confirmedActualArrival = rawActualArrival;
                    confirmedActualDeparture = rawActualDeparture;
                    if (stopStatus != null && (stopStatus.toLowerCase().contains("at-station") || stopStatus.toLowerCase().contains("at_station") || stopStatus.equalsIgnoreCase("arrived"))) {
                        if (resolvedExpectedDeparture == null || resolvedExpectedDeparture.isBlank()) {
                            resolvedExpectedDeparture = rawActualDeparture;
                        }
                        confirmedActualDeparture = null;
                    }
                }

                stations.add(new RailRadarLiveStationStatus(
                        sInfo,
                        integer(stop, "sequence"),
                        text(stop, "scheduledArrival"),
                        text(stop, "scheduledDeparture"),
                        confirmedActualArrival,
                        confirmedActualDeparture,
                        firstInteger(stop, "delayMinutes", "delayDeparture", "delayArrival"),
                        stopStatus,
                        bool(stop, "isHalt"),
                        platform,
                        resolvedExpectedArrival,
                        resolvedExpectedDeparture,
                        isPredicted
                ));
            }
        }

        // Validate currentCode against cancelled/skipped stations
        if (currentCode != null && skippedStations.contains(currentCode.trim().toUpperCase())) {
            currentCode = null;
            currentStop = null;
        }

        // Resolve current location from current station name if available
        if (currentCode == null && current != null) {
            String cName = text(current, "stationName", "name");
            if (cName != null && route != null && route.isArray()) {
                for (JsonNode stop : route) {
                    RailRadarStationInfo sInfo = stationInfo(stop);
                    String sName = sInfo != null && sInfo.name() != null ? sInfo.name() : text(stop, "stationName", "name");
                    String sCode = sInfo != null && sInfo.code() != null ? sInfo.code() : text(stop, "stationCode", "code");
                    if (sName != null && (sName.equalsIgnoreCase(cName) || cName.toLowerCase().contains(sName.toLowerCase()) || sName.toLowerCase().contains(cName.toLowerCase()))) {
                        if (sCode != null && !skippedStations.contains(sCode.trim().toUpperCase())) {
                            currentCode = sCode;
                            currentStop = stop;
                            break;
                        }
                    }
                }
            }
        }

        // If scheduled origin is cancelled and train has not started, pick first active station as current origin
        if (currentCode == null && route != null && route.isArray() && !skippedStations.isEmpty()) {
            for (JsonNode stop : route) {
                RailRadarStationInfo sInfo = stationInfo(stop);
                String sCode = sInfo != null && sInfo.code() != null ? sInfo.code() : text(stop, "stationCode", "code");
                String sStatus = text(stop, "status");
                boolean isSkipped = sCode != null && skippedStations.contains(sCode.trim().toUpperCase());
                boolean isStopCancelled = sStatus != null && (sStatus.toLowerCase().contains("cancel") || sStatus.toLowerCase().contains("skip"));
                if (sCode != null && !isSkipped && !isStopCancelled) {
                    currentCode = sCode;
                    currentStop = stop;
                    break;
                }
            }
        }

        Integer currentSequence = integer(current, "sequence");
        if (currentSequence == null && currentStop != null) {
            currentSequence = integer(currentStop, "sequence");
        }
        Double progress = null;
        if (currentSequence != null && route != null && route.isArray() && route.size() > 0) {
            progress = Math.min(1.0, Math.max(0.0, currentSequence.doubleValue() / route.size()));
        }
        String nextCode = text(nextHalt, "stationCode", "code");
        String nextName = text(nextHalt, "stationName", "name");
        String runStatus = text(dataNode, "runStatus", "status");

        boolean isLastStop = false;
        String firstActiveCode = null;
        String lastActiveCode = null;
        String lastActiveName = null;
        String rawLastCode = null;
        int activeStopCount = 0;
        JsonNode lastActiveStopNode = null;
        if (route != null && route.isArray() && route.size() > 0) {
            JsonNode lastStop = route.get(route.size() - 1);
            RailRadarStationInfo lastInfo = stationInfo(lastStop);
            rawLastCode = lastInfo != null && lastInfo.code() != null ? lastInfo.code() : text(lastStop, "stationCode", "code");
            for (JsonNode stop : route) {
                RailRadarStationInfo sInfo = stationInfo(stop);
                String sCode = sInfo != null && sInfo.code() != null ? sInfo.code() : text(stop, "stationCode", "code");
                String sName = sInfo != null && sInfo.name() != null ? sInfo.name() : text(stop, "stationName", "name");
                String sStatus = text(stop, "status");
                boolean isSkipped = sCode != null && skippedStations.contains(sCode.trim().toUpperCase());
                boolean isStopCancelled = sStatus != null && (sStatus.toLowerCase().contains("cancel") || sStatus.toLowerCase().contains("skip"));
                if (!isSkipped && !isStopCancelled && sCode != null && !sCode.isBlank()) {
                    activeStopCount++;
                    if (firstActiveCode == null) firstActiveCode = sCode;
                    lastActiveCode = sCode;
                    lastActiveName = sName != null ? sName : sCode;
                    lastActiveStopNode = stop;
                }
            }
            if (currentCode != null && lastActiveCode != null && currentCode.equalsIgnoreCase(lastActiveCode)) {
                String lastStatus = text(lastActiveStopNode, "status");
                boolean isDistinctDest = firstActiveCode == null || !lastActiveCode.equalsIgnoreCase(firstActiveCode) || activeStopCount <= 1;
                boolean hasArrivedAtLast = lastStatus != null && (lastStatus.toLowerCase().contains("arriv")
                        || lastStatus.toLowerCase().contains("at-station")
                        || lastStatus.toLowerCase().contains("at_station")
                        || lastStatus.toLowerCase().contains("depart")
                        || lastStatus.toLowerCase().contains("reach"));
                if (isDistinctDest && (rawLastCode != null && lastActiveCode.equalsIgnoreCase(rawLastCode) || hasArrivedAtLast)) {
                    isLastStop = true;
                }
            }
        }
        boolean isShortTerminated = rawLastCode != null && lastActiveCode != null && !rawLastCode.equalsIgnoreCase(lastActiveCode);

        boolean reached = isLastStop ||
                          (runStatus != null && (runStatus.toLowerCase().contains("reached") || runStatus.toLowerCase().contains("completed")));
        if (reached) {
            nextCode = "-";
            nextName = isShortTerminated && lastActiveName != null
                    ? "Reached " + lastActiveName + " (Short-Terminated)"
                    : "Reached Destination";
            runStatus = "reached";
        } else {
            // Next halt must NEVER be a cancelled or skipped station!
            boolean nextIsSkipped = (nextCode != null && skippedStations.contains(nextCode.trim().toUpperCase())) ||
                                    (nextName != null && skippedStations.contains(nextName.trim().toUpperCase()));
            if (nextIsSkipped || nextCode == null || nextCode.isBlank() || "-".equals(nextCode) || "0".equals(nextCode) || "0".equals(nextName)) {
                if (route != null && route.isArray()) {
                    int searchSeq = currentSequence != null ? currentSequence : 0;
                    for (JsonNode stop : route) {
                        int seq = integer(stop, "sequence") != null ? integer(stop, "sequence") : 0;
                        if (seq > searchSeq) {
                            RailRadarStationInfo sInfo = stationInfo(stop);
                            String sCode = sInfo != null && sInfo.code() != null ? sInfo.code() : text(stop, "stationCode", "code");
                            String sName = sInfo != null && sInfo.name() != null ? sInfo.name() : text(stop, "stationName", "name");
                            boolean isHalt = Boolean.TRUE.equals(bool(stop, "isHalt"));
                            String sStatus = text(stop, "status");
                            boolean isSkipped = sCode != null && skippedStations.contains(sCode.trim().toUpperCase());
                            boolean isStopCancelled = sStatus != null && (sStatus.toLowerCase().contains("cancel") || sStatus.toLowerCase().contains("skip"));
                            if (isHalt && !isSkipped && !isStopCancelled) {
                                nextCode = sCode;
                                nextName = sName;
                                break;
                            }
                        }
                    }
                }
                if ("0".equals(nextCode) || "0".equals(nextName)) {
                    nextCode = "-";
                    nextName = "-";
                }
            }
        }
        
        String locInfo = locationInfo(currentCode, stationName(currentStop, text(current, "stationName", "name")), text(current, "status"), text(previousHalt, "stationName"), text(nextHalt, "stationName"));
        if (reached) {
            locInfo = isShortTerminated && lastActiveName != null
                    ? "Reached " + lastActiveName + " (" + lastActiveCode + ") [Short-Terminated]"
                    : "Reached Destination";
        }

        Boolean isCancelled = bool(dataNode, "isCancelled", "is_cancelled");
        Boolean isDiverted = bool(dataNode, "isDiverted", "is_diverted");
        Boolean isRescheduled = bool(dataNode, "isRescheduled", "is_rescheduled");
        String disruptionMessage = text(dataNode, "disruptionMessage", "disruption_message", "statusNote", "notice");
        if (runStatus != null) {
            String lower = runStatus.toLowerCase();
            boolean isPartialRun = lower.contains("partial") || lower.contains("short terminat")
                    || lower.contains("short-terminat") || lower.contains("short originat")
                    || lower.contains("short-originat");
            if (lower.contains("cancel") && !isPartialRun) isCancelled = true;
            if (lower.contains("divert")) isDiverted = true;
            if (lower.contains("reschedul")) isRescheduled = true;
        }
        if (!skippedStations.isEmpty()) {
            boolean allSkipped = route != null && route.isArray() && route.size() > 0 && skippedStations.size() >= route.size();
            if (allSkipped) {
                isCancelled = true;
            } else {
                // Partially cancelled: do NOT flag whole train as isCancelled
                if (isCancelled == null) {
                    isCancelled = false;
                }
            }
            if (disruptionMessage == null || disruptionMessage.isBlank()) {
                disruptionMessage = "Train cancelled / skipped at " + skippedStations.size() + " station(s): " + String.join(", ", skippedStations);
            }
        }

        String startDate = text(rootNode, "startDate", "start_date", "journeyDate", "journey_date");
        if (startDate == null || startDate.isBlank()) {
            startDate = text(dataNode, "startDate", "start_date", "journeyDate", "journey_date");
        }

        // Extract ONLY genuine live speed fields; NEVER fall back to static timetable speedToNextStationKmph!
        Double liveSpeed = decimal(current, "speed", "speedKmph", "currentSpeed");
        if (liveSpeed == null) {
            liveSpeed = decimal(dataNode, "speed", "speedKmph", "currentSpeed");
        }
        if (liveSpeed == null) {
            liveSpeed = decimal(currentStop, "speed", "speedKmph");
        }

        boolean yetToStart = false;
        if (!reached) {
            boolean explicitNotStarted = runStatus != null && (
                    runStatus.equalsIgnoreCase("not-started")
                    || runStatus.equalsIgnoreCase("not_started")
                    || runStatus.equalsIgnoreCase("yet-to-start")
                    || runStatus.equalsIgnoreCase("yet_to_start")
                    || runStatus.equalsIgnoreCase("scheduled"));

            RailRadarLiveStationStatus firstActiveStop = null;
            boolean anyConfirmedMovement = false;
            boolean anyDownstreamArrival = false;
            for (RailRadarLiveStationStatus st : stations) {
                String sc = st.station() != null ? st.station().code() : null;
                String stStat = st.status() != null ? st.status().toLowerCase() : "";
                boolean stSkipped = (sc != null && skippedStations.contains(sc.trim().toUpperCase()))
                        || stStat.contains("cancel")
                        || stStat.contains("skip");
                if (firstActiveStop == null && !stSkipped) {
                    firstActiveStop = st;
                }
                boolean isOriginStop = firstActiveStop != null && st == firstActiveStop;
                if (stStat.contains("depart") || stStat.contains("passed")
                        || (st.actualDeparture() != null && !st.actualDeparture().isBlank())) {
                    anyConfirmedMovement = true;
                }
                if (!isOriginStop && (stStat.contains("arriv") || stStat.contains("at-station") || stStat.contains("at_station")
                        || (st.actualArrival() != null && !st.actualArrival().isBlank()))) {
                    anyDownstreamArrival = true;
                }
            }

            boolean currentAtOriginOrUnset = true;
            if (firstActiveStop != null && firstActiveStop.station() != null && firstActiveStop.station().code() != null
                    && currentCode != null && !currentCode.isBlank()) {
                currentAtOriginOrUnset = currentCode.equalsIgnoreCase(firstActiveStop.station().code());
            }

            boolean futureOriginDeparture = isOriginDepartureInFuture(startDate, firstActiveStop, 15);
            String firstStatusLower = firstActiveStop != null && firstActiveStop.status() != null
                    ? firstActiveStop.status().toLowerCase()
                    : "";
            boolean originIsScheduledOnly = firstActiveStop != null && !anyConfirmedMovement && !anyDownstreamArrival
                    && (firstStatusLower.isBlank() || firstStatusLower.equals("scheduled") || firstStatusLower.equals("upcoming"));

            if (!anyConfirmedMovement && !anyDownstreamArrival && currentAtOriginOrUnset
                    && (explicitNotStarted || futureOriginDeparture || (originIsScheduledOnly && (liveSpeed == null || liveSpeed <= 5.0)))) {
                yetToStart = true;
                runStatus = "not-started";
                liveSpeed = 0.0;
                if (firstActiveStop != null && firstActiveStop.station() != null) {
                    if (firstActiveStop.station().code() != null) {
                        currentCode = firstActiveStop.station().code();
                    }
                    String oName = firstActiveStop.station().name() != null ? firstActiveStop.station().name() : currentCode;
                    locInfo = "Yet to start from " + oName
                            + (currentCode != null && !currentCode.isBlank() ? " (" + currentCode + ")" : "");
                }
                // If scheduled departure is > 15 min away, clear premature AT_STATION on origin so UI renders YET TO START
                if (futureOriginDeparture && firstActiveStop != null && !stations.isEmpty()) {
                    List<RailRadarLiveStationStatus> normalizedStations = new ArrayList<>(stations.size());
                    for (RailRadarLiveStationStatus st : stations) {
                        if (st == firstActiveStop && st.status() != null
                                && (st.status().equalsIgnoreCase("at-station") || st.status().equalsIgnoreCase("at_station"))) {
                            normalizedStations.add(new RailRadarLiveStationStatus(
                                    st.station(), st.sequence(), st.scheduledArrival(), st.scheduledDeparture(),
                                    null, null, st.delayMinutes(), "scheduled", st.isHalt(), st.platform(),
                                    st.expectedArrival(), st.expectedDeparture(), true));
                        } else {
                            normalizedStations.add(st);
                        }
                    }
                    stations = normalizedStations;
                }
            }
        }

        // Consistency Guard: if RailRadar's currentLocation still reports AT_STATION / ARRIVED at currentCode
        // and NO downstream stop has confirmed arrival/departure/passage, do NOT mark currentCode as DEPARTED
        // or expose a stale/premature actualDeparture timestamp (e.g. 17405 sitting at KZJ with 0 km/h).
        String currentLocStatusRaw = text(current, "status");
        String currentLocStatusLower = currentLocStatusRaw != null ? currentLocStatusRaw.trim().toLowerCase() : "";
        boolean currentLocClaimsAtStation = currentLocStatusLower.contains("at-station")
                || currentLocStatusLower.contains("at_station")
                || currentLocStatusLower.equals("arrived")
                || currentLocStatusLower.contains("at station");
        if (currentCode != null && currentLocClaimsAtStation && !stations.isEmpty()) {
            int curStopListIdx = -1;
            for (int i = 0; i < stations.size(); i++) {
                RailRadarLiveStationStatus st = stations.get(i);
                if (st.station() != null && currentCode.equalsIgnoreCase(st.station().code())) {
                    curStopListIdx = i;
                    break;
                }
            }
            if (curStopListIdx >= 0) {
                boolean anyDownstreamConfirmed = false;
                for (int i = curStopListIdx + 1; i < stations.size(); i++) {
                    RailRadarLiveStationStatus down = stations.get(i);
                    String ds = down.status() != null ? down.status().toLowerCase() : "";
                    if ((down.actualArrival() != null && !down.actualArrival().isBlank())
                            || (down.actualDeparture() != null && !down.actualDeparture().isBlank())
                            || ds.contains("arriv")
                            || ds.contains("at-station")
                            || ds.contains("at_station")
                            || ds.contains("depart")
                            || ds.contains("passed")) {
                        anyDownstreamConfirmed = true;
                        break;
                    }
                }
                if (!anyDownstreamConfirmed) {
                    RailRadarLiveStationStatus curItem = stations.get(curStopListIdx);
                    String curStLower = curItem.status() != null ? curItem.status().toLowerCase() : "";
                    if (curStLower.contains("depart") || (curItem.actualDeparture() != null && !curItem.actualDeparture().isBlank())) {
                        String fallbackExpDep = (curItem.expectedDeparture() != null && !curItem.expectedDeparture().isBlank())
                                ? curItem.expectedDeparture()
                                : curItem.actualDeparture();
                        List<RailRadarLiveStationStatus> fixedStations = new ArrayList<>(stations);
                        fixedStations.set(curStopListIdx, new RailRadarLiveStationStatus(
                                curItem.station(),
                                curItem.sequence(),
                                curItem.scheduledArrival(),
                                curItem.scheduledDeparture(),
                                curItem.actualArrival(),
                                null,
                                curItem.delayMinutes(),
                                "at-station",
                                curItem.isHalt(),
                                curItem.platform(),
                                curItem.expectedArrival(),
                                fallbackExpDep,
                                curItem.isPredicted()
                        ));
                        stations = fixedStations;
                    }
                }
            }
        }

        if (liveSpeed == null) {
            liveSpeed = 0.0;
        }
        if (yetToStart && Boolean.TRUE.equals(isCancelled)) {
            locInfo = "Service Cancelled";
        }

        return new RailRadarTrainLiveStatus(
                text(dataNode, "trainNumber", "number") != null ? text(dataNode, "trainNumber", "number") : requestedTrainNumber,
                text(dataNode, "trainName", "name"),
                runStatus,
                currentCode,
                stationName(currentStop, text(current, "stationName", "name", "currentStationName")),
                nextCode,
                nextName,
                integer(dataNode, "delayMinutes"),
                decimal(currentStop, "lat", "latitude"),
                decimal(currentStop, "lng", "longitude"),
                liveSpeed,
                decimal(dataNode, "bearing"),
                progress,
                locInfo,
                text(dataNode, "lastUpdatedAt"),
                stations,
                isCancelled,
                isDiverted,
                isRescheduled,
                disruptionMessage,
                skippedStations,
                startDate
        );
    }

    private boolean isOriginDepartureInFuture(String startDate, RailRadarLiveStationStatus firstStop, int leadMinutesTolerance) {
        if (startDate == null || startDate.isBlank() || firstStop == null) {
            return false;
        }
        try {
            String datePart = startDate.trim().length() >= 10 ? startDate.trim().substring(0, 10) : startDate.trim();
            LocalDate rakeDate = LocalDate.parse(datePart);
            String expRaw = firstStop.expectedDeparture();
            String schRaw = firstStop.scheduledDeparture() != null && !firstStop.scheduledDeparture().isBlank()
                    ? firstStop.scheduledDeparture()
                    : firstStop.scheduledArrival();
            String depTimeRaw = (expRaw != null && !expRaw.isBlank()) ? expRaw : schRaw;
            if (depTimeRaw == null || depTimeRaw.isBlank()) {
                return false;
            }
            ZoneId ist = ZoneId.of("Asia/Kolkata");
            ZonedDateTime depIst;
            if (depTimeRaw.contains("T") && (depTimeRaw.endsWith("Z") || depTimeRaw.matches(".*[+-]\\d{2}:?\\d{2}$"))) {
                depIst = java.time.OffsetDateTime.parse(depTimeRaw.trim()).atZoneSameInstant(ist);
            } else {
                LocalTime depTime = parseLocalTime(depTimeRaw);
                if (depTime == null) return false;
                LocalDate depDate = rakeDate;
                // Handle overnight reschedule past midnight (e.g. scheduled 23:50, expected 01:50 -> next day)
                LocalTime schTime = parseLocalTime(schRaw);
                if (expRaw != null && !expRaw.isBlank() && schTime != null
                        && depTime.isBefore(schTime)
                        && java.time.Duration.between(depTime, schTime).toMinutes() > 360) {
                    depDate = depDate.plusDays(1);
                }
                depIst = ZonedDateTime.of(depDate, depTime, ist);
            }
            ZonedDateTime nowIst = ZonedDateTime.now(clockForIst());
            return nowIst.isBefore(depIst.minusMinutes(leadMinutesTolerance));
        } catch (Exception ignored) {
            return false;
        }
    }

    protected Clock clockForIst() {
        return Clock.system(ZoneId.of("Asia/Kolkata"));
    }

    RailRadarTrainLiveStatus parseLiveStatusForTest(String requestedTrainNumber, JsonNode rootNode) {
        JsonNode dataNode = dataNode(rootNode);
        return mapLiveStatus(requestedTrainNumber, rootNode, dataNode != null ? dataNode : rootNode);
    }

    private JsonNode findRouteStop(JsonNode route, String stationCode) {
        if (route == null || !route.isArray() || stationCode == null) return null;
        for (JsonNode stop : route) {
            if (stationCode.equalsIgnoreCase(text(stop, "stationCode", "code"))) {
                return stop;
            }
        }
        return null;
    }

    private RailRadarStationInfo stationInfo(JsonNode node) {
        if (node == null || node.isNull()) return null;
        JsonNode station = node.has("station") ? node.get("station") : node;
        return new RailRadarStationInfo(
                text(station, "stationCode", "code"),
                text(station, "stationName", "name"),
                decimal(station, "lat", "latitude"),
                decimal(station, "lng", "longitude")
        );
    }

    private String stationCode(JsonNode stationNode, String fallback) {
        String code = text(stationNode, "code", "stationCode");
        return code != null ? code : fallback;
    }

    private String stationName(JsonNode stationNode, String fallback) {
        String name = text(stationNode, "name", "stationName");
        return name != null ? name : fallback;
    }

    private String runningDays(JsonNode trainNode) {
        String direct = text(trainNode, "runningDays");
        if (direct != null) return direct;
        JsonNode runDays = trainNode.get("runDays");
        if (runDays == null || !runDays.isArray()) return null;
        List<String> days = new ArrayList<>();
        runDays.forEach(day -> days.add(day.asText()));
        return String.join(",", days);
    }

    private String locationInfo(String currentCode, String currentName, String status, String previousName, String nextName) {
        if (currentName != null || currentCode != null) {
            String place = currentName != null ? currentName : currentCode;
            String raw = status != null ? status.trim() : "";
            String lower = raw.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("depart")) {
                return "Departed from " + place;
            }
            if (lower.contains("passed") || lower.contains("cross")) {
                return "Passed " + place;
            }
            if (lower.contains("at-station") || lower.contains("at_station") || lower.contains("at station") || lower.equals("arrived") || lower.isEmpty() || lower.equals("located")) {
                return "At " + place;
            }
            return raw + " — " + place;
        }
        if (previousName != null && nextName != null) return "Between " + previousName + " and " + nextName;
        if (nextName != null) return "Approaching " + nextName;
        return "Live position reported by RailRadar";
    }

    private String timeText(JsonNode node, String... names) {
        String value = text(node, names);
        if (value != null && value.length() >= 16 && value.contains("T")) {
            return value.substring(11, 16);
        }
        return value;
    }

    private String text(JsonNode node, String... names) {
        if (node == null || node.isNull()) return null;
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull()) return value.asText();
        }
        return null;
    }

    private String firstText(JsonNode primary, JsonNode fallback, String... names) {
        String value = text(primary, names);
        return value != null ? value : text(fallback, names);
    }
    private Integer integer(JsonNode node, String name) {
        if (node == null || node.isNull()) return null;
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : (int) Math.round(value.asDouble());
    }

    private Integer firstInteger(JsonNode node, String... names) {
        for (String name : names) {
            Integer value = integer(node, name);
            if (value != null) return value;
        }
        return null;
    }

    private Double decimal(JsonNode node, String... names) {
        if (node == null || node.isNull()) return null;
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull()) return value.asDouble();
        }
        return null;
    }

    private Boolean bool(JsonNode node, String... names) {
        if (node == null || node.isNull()) return null;
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && !value.isNull()) return value.asBoolean();
        }
        return null;
    }
    private <T> T unpackResponse(JsonNode responseNode, Class<T> targetClass) {
        if (responseNode == null) return null;
        JsonNode dataNode = responseNode.get("data");
        if (dataNode == null || dataNode.isNull()) {
            return null;
        }

        if (dataNode.isObject()) {
            if (dataNode.has("train")) {
                dataNode = dataNode.get("train");
            } else if (dataNode.has("route")) {
                dataNode = dataNode.get("route");
            } else if (dataNode.has("live_status")) {
                dataNode = dataNode.get("live_status");
            } else if (dataNode.has("liveStatus")) {
                dataNode = dataNode.get("liveStatus");
            } else if (dataNode.has("status")) {
                dataNode = dataNode.get("status");
            }
        }

        try {
            return this.objectMapper.treeToValue(dataNode, targetClass);
        } catch (Exception e) {
            throw new ApiException("Failed to deserialize external response into " + targetClass.getSimpleName(), e);
        }
    }

    private <T> List<T> unpackListResponse(JsonNode responseNode, Class<T> elementClass) {
        if (responseNode == null) return List.of();
        JsonNode dataNode = responseNode.get("data");
        if (dataNode == null || dataNode.isNull()) {
            return List.of();
        }

        if (dataNode.isObject()) {
            if (dataNode.has("stations")) {
                dataNode = dataNode.get("stations");
            } else if (dataNode.has("trains")) {
                dataNode = dataNode.get("trains");
            }
        }

        try {
            return this.objectMapper.readerForListOf(elementClass).readValue(dataNode);
        } catch (Exception e) {
            throw new ApiException("Failed to deserialize external response into List of " + elementClass.getSimpleName(), e);
        }
    }

    public record RailRadarStation(
            @JsonAlias({"station_code", "code"}) String stationCode,
            @JsonAlias({"station_name", "name"}) String stationName,
            String city,
            String state,
            Double latitude,
            Double longitude,
            Boolean active
    ) {}

    public record RailRadarStationInfo(
            @JsonAlias({"station_code", "stationCode"}) String code,
            @JsonAlias({"station_name", "stationName"}) String name,
            @JsonAlias({"latitude"}) Double lat,
            @JsonAlias({"longitude"}) Double lng
    ) {}

    public record RailRadarTrainStation(
            Integer sequence,
            RailRadarStationInfo station,
            @JsonAlias({"is_halt"}) Boolean isHalt,
            String arrival,
            String departure,
            @JsonAlias({"arrival_day"}) Integer arrivalDay,
            @JsonAlias({"departure_day"}) Integer departureDay,
            @JsonAlias({"distance"}) Double distance,
            @JsonAlias({"speedToNextStationKmph"}) Double speedToNextStationKmph
    ) {}

    public record RailRadarTrain(
            @JsonAlias({"train_number"}) String trainNumber,
            @JsonAlias({"train_name"}) String trainName,
            @JsonAlias({"train_type"}) String trainType,
            String category,
            @JsonAlias({"source_station"}) String sourceStation,
            @JsonAlias({"destination_station"}) String destinationStation,
            Integer distance,
            Integer duration,
            @JsonAlias({"running_days"}) String runningDays,
            Boolean active,
            @JsonAlias({"coach_position", "coachPosition"}) String coachPosition,
            List<RailRadarTrainStation> stations
    ) {}

    public record RailRadarRouteStation(
            Integer sequence,
            String code,
            String name,
            @JsonAlias({"latitude"}) Double lat,
            @JsonAlias({"longitude"}) Double lng
    ) {}

    public record RailRadarTrainRoute(
            @JsonAlias({"train_number"}) String trainNumber,
            String format,
            List<RailRadarRouteStation> stops
    ) {}

    public record RailRadarLiveStationStatus(
            RailRadarStationInfo station,
            Integer sequence,
            @JsonAlias({"scheduled_arrival"}) String scheduledArrival,
            @JsonAlias({"scheduled_departure"}) String scheduledDeparture,
            @JsonAlias({"actual_arrival"}) String actualArrival,
            @JsonAlias({"actual_departure"}) String actualDeparture,
            @JsonAlias({"delay_minutes"}) Integer delayMinutes,
            String status,
            @JsonAlias({"is_halt"}) Boolean isHalt,
            @JsonAlias({"platform_number", "platformNumber"}) String platform,
            @JsonAlias({"expected_arrival", "expectedArrivalTime"}) String expectedArrival,
            @JsonAlias({"expected_departure", "expectedDepartureTime"}) String expectedDeparture,
            @JsonAlias({"is_predicted"}) Boolean isPredicted
    ) {
        public RailRadarLiveStationStatus(
                RailRadarStationInfo station,
                Integer sequence,
                String scheduledArrival,
                String scheduledDeparture,
                String actualArrival,
                String actualDeparture,
                Integer delayMinutes,
                String status,
                Boolean isHalt,
                String platform
        ) {
            this(station, sequence, scheduledArrival, scheduledDeparture, actualArrival, actualDeparture, delayMinutes, status, isHalt, platform, null, null, false);
        }

        public RailRadarLiveStationStatus(
                RailRadarStationInfo station,
                Integer sequence,
                String scheduledArrival,
                String scheduledDeparture,
                String actualArrival,
                String actualDeparture,
                Integer delayMinutes,
                String status,
                Boolean isHalt
        ) {
            this(station, sequence, scheduledArrival, scheduledDeparture, actualArrival, actualDeparture, delayMinutes, status, isHalt, null, null, null, false);
        }
    }

    public record RailRadarTrainLiveStatus(
            @JsonAlias({"train_number"}) String trainNumber,
            @JsonAlias({"train_name"}) String trainName,
            @JsonAlias({"run_status"}) String runStatus,
            @JsonAlias({"current_station_code"}) String currentStationCode,
            @JsonAlias({"current_station_name"}) String currentStationName,
            @JsonAlias({"next_station_code"}) String nextStationCode,
            @JsonAlias({"next_station_name"}) String nextStationName,
            @JsonAlias({"delay_minutes"}) Integer delayMinutes,
            Double latitude,
            Double longitude,
            Double speed,
            Double bearing,
            @JsonAlias({"route_progress"}) Double routeProgress,
            @JsonAlias({"last_location_info"}) String lastLocationInfo,
            @JsonAlias({"last_updated_at"}) String lastUpdatedAt,
            List<RailRadarLiveStationStatus> stations,
            @JsonAlias({"is_cancelled", "isCancelled"}) Boolean isCancelled,
            @JsonAlias({"is_diverted", "isDiverted"}) Boolean isDiverted,
            @JsonAlias({"is_rescheduled", "isRescheduled"}) Boolean isRescheduled,
            @JsonAlias({"disruption_message", "disruptionMessage"}) String disruptionMessage,
            @JsonAlias({"skipped_stations", "skippedStations"}) List<String> skippedStations,
            @JsonAlias({"start_date", "startDate", "journey_date", "journeyDate"}) String startDate
    ) {
        public RailRadarTrainLiveStatus(
            String trainNumber, String trainName, String runStatus, String currentStationCode, String currentStationName,
            String nextStationCode, String nextStationName, Integer delayMinutes, Double latitude, Double longitude,
            Double speed, Double bearing, Double routeProgress, String lastLocationInfo, String lastUpdatedAt,
            List<RailRadarLiveStationStatus> stations, Boolean isCancelled, Boolean isDiverted, Boolean isRescheduled,
            String disruptionMessage, List<String> skippedStations
        ) {
            this(trainNumber, trainName, runStatus, currentStationCode, currentStationName, nextStationCode, nextStationName,
                 delayMinutes, latitude, longitude, speed, bearing, routeProgress, lastLocationInfo, lastUpdatedAt, stations,
                 isCancelled, isDiverted, isRescheduled, disruptionMessage, skippedStations, null);
        }
    }

    public record RailRadarStationBoardTrain(
            @JsonAlias({"train_number"}) String trainNumber,
            @JsonAlias({"train_name"}) String trainName,
            @JsonAlias({"train_type"}) String trainType,
            @JsonAlias({"running_days"}) String runningDays,
            @JsonAlias({"source_station"}) String sourceStation,
            @JsonAlias({"destination_station"}) String destinationStation,
            @JsonAlias({"scheduled_arrival"}) String scheduledArrival,
            @JsonAlias({"scheduled_departure"}) String scheduledDeparture,
            @JsonAlias({"actual_arrival"}) String actualArrival,
            @JsonAlias({"actual_departure"}) String actualDeparture,
            @JsonAlias({"delay_minutes"}) Integer delayMinutes,
            @JsonAlias({"is_halt"}) Boolean isHalt,
            @JsonAlias({"current_status"}) String currentStatus,
            @JsonAlias({"arrival_day", "day_offset", "dayOffset", "day"}) Integer arrivalDay
    ) {}

    public record RailRadarCompressedTrain(
            String trainNumber,
            String trainName,
            String sourceStation,
            String destinationStation
    ) {}

    public record RailRadarTrainBetweenStations(
            @JsonAlias({"train_number"}) String trainNumber,
            @JsonAlias({"train_name"}) String trainName,
            @JsonAlias({"train_type"}) String trainType,
            @JsonAlias({"from_station_code"}) String fromStationCode,
            @JsonAlias({"to_station_code"}) String toStationCode,
            @JsonAlias({"departure_time"}) String departureTime,
            @JsonAlias({"arrival_time"}) String arrivalTime,
            @JsonAlias({"duration_minutes"}) Integer durationMinutes,
            @JsonAlias({"running_days"}) String runningDays,
            @JsonAlias({"from_sequence"}) Integer fromSequence,
            @JsonAlias({"to_sequence"}) Integer toSequence
    ) {}
}














