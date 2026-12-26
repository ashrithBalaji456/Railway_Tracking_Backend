package com.example.railtracker.service;

import com.example.railtracker.dto.TrainExceptionDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared batch disruption resolver for Station Boards, Trains Between Stations, and Local Trains.
 * Loads today's / target date's exceptions once per request (with a 60s per-instance memory cache for
 * active-today lookups) and matches trains in O(1) memory — zero N+1 queries and zero extra
 * RailRadar API calls.
 */
@Component
public class DisruptionLookupHelper {

    private static final Logger logger = LoggerFactory.getLogger(DisruptionLookupHelper.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final long ACTIVE_MEMO_TTL_MS = 60_000L;

    private static final Pattern RESCHEDULE_BY_HM_PATTERN = Pattern.compile(
            "(?:reschedul\\w*|delay\\w*|late)?\\s*by\\s+(\\d{1,2})\\s*(?:hrs?|hours?)(?:\\s*(?:and\\s*)?(\\d{1,2})\\s*(?:mins?|minutes?))?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RESCHEDULE_BY_COLON_PATTERN = Pattern.compile(
            "(?:(?:reschedul\\w*)\\s*by\\s+(\\d{1,2}):(\\d{2})\\s*(?:hrs?|hours?)?|(\\d{1,2}):(\\d{2})\\s*(?:hrs?|hours?)\\.?\\s*late\\b)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RESCHEDULE_HM_LATE_PATTERN = Pattern.compile(
            "(\\d{1,2})\\s*(?:hrs?|hours?)\\.?\\s*(?:(?:and\\s*)?(\\d{1,2})\\s*(?:mins?|minutes?)\\.?)?\\s*late\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RESCHEDULE_BY_MIN_PATTERN = Pattern.compile(
            "(?:reschedul\\w*|delay\\w*|late)?\\s*by\\s+(\\d{1,4})\\s*(?:mins?|minutes?)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern RESCHEDULE_TO_TIME_PATTERN = Pattern.compile(
            "(?:reschedul\\w*|revised\\s*(?:dep\\w*|arr\\w*|time)?)\\s*(?:to|at|for|:)\\s*(\\d{1,2}):(\\d{2})(?:\\s*(AM|PM))?",
            Pattern.CASE_INSENSITIVE
    );

    public record ResolvedDisruption(
            String status,
            String message,
            String startDate
    ) {}

    private record CachedIndex(
            String dateKey,
            Map<String, List<TrainExceptionDTO>> byTrain,
            long loadedAtMs
    ) {
        boolean isFresh(String expectedDateKey, long nowMs) {
            return expectedDateKey.equals(dateKey) && (nowMs - loadedAtMs) < ACTIVE_MEMO_TTL_MS;
        }
    }

    private final TrainDisruptionService trainDisruptionService;
    private volatile CachedIndex activeTodayMemo;

    @Autowired
    public DisruptionLookupHelper(@Autowired(required = false) TrainDisruptionService trainDisruptionService) {
        this.trainDisruptionService = trainDisruptionService;
    }

    public String todayIst() {
        return LocalDate.now(IST_ZONE).toString();
    }

    /**
     * Batch-loads active today disruptions (including multi-day rakes originating yesterday / 2 days ago
     * that are currently running or disrupted today).
     */
    public Map<String, List<TrainExceptionDTO>> loadActiveIndex() {
        if (trainDisruptionService == null) {
            return Map.of();
        }
        String today = todayIst();
        long now = System.currentTimeMillis();
        CachedIndex memo = this.activeTodayMemo;
        long lastMutationMs = trainDisruptionService.getLastMutationMs();
        if (memo != null && memo.isFresh(today, now) && memo.loadedAtMs() >= lastMutationMs) {
            return memo.byTrain();
        }
        try {
            List<TrainExceptionDTO> list = trainDisruptionService.getExceptions("ALL", null, false);
            Map<String, List<TrainExceptionDTO>> indexed = indexByTrain(list);
            this.activeTodayMemo = new CachedIndex(today, indexed, now);
            return indexed;
        } catch (Exception e) {
            logger.debug("Skipped active disruption index build: {}", e.getMessage());
            return memo != null ? memo.byTrain() : Map.of();
        }
    }

    /**
     * Batch-loads disruptions indexed by trainNumber for a target travel date (or today if omitted).
     */
    public Map<String, List<TrainExceptionDTO>> loadIndexForTravelDate(String travelDate) {
        if (trainDisruptionService == null) {
            return Map.of();
        }
        String today = todayIst();
        String normDate = normalizeIsoDate(travelDate);
        if (normDate == null || normDate.equals(today)) {
            return loadActiveIndex();
        }

        try {
            List<TrainExceptionDTO> combined = new ArrayList<>();
            List<TrainExceptionDTO> forDate = trainDisruptionService.getExceptions("ALL", normDate, false);
            if (forDate != null) {
                combined.addAll(forDate);
            }
            // If searching within +-2 days of today (e.g., tomorrow), include active rakes that may originate today
            LocalDate todayDate = LocalDate.parse(today);
            LocalDate targetLocal = LocalDate.parse(normDate);
            long diff = Math.abs(java.time.temporal.ChronoUnit.DAYS.between(todayDate, targetLocal));
            if (diff <= 2) {
                Map<String, List<TrainExceptionDTO>> activeMap = loadActiveIndex();
                for (List<TrainExceptionDTO> items : activeMap.values()) {
                    combined.addAll(items);
                }
            }
            return indexByTrain(combined);
        } catch (Exception e) {
            logger.debug("Skipped travel-date disruption index build for {}: {}", travelDate, e.getMessage());
            return Map.of();
        }
    }

    /**
     * Resolves disruption info in O(1) memory for a given train number and optional expected origin start date.
     */
    public ResolvedDisruption resolve(
            Map<String, List<TrainExceptionDTO>> index,
            String trainNumber,
            String expectedOriginDate,
            boolean allowTodayFallback
    ) {
        if (index == null || index.isEmpty() || trainNumber == null || trainNumber.isBlank()) {
            return null;
        }
        List<TrainExceptionDTO> candidates = index.get(trainNumber.trim().toUpperCase());
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }

        String targetDigits = normalizeDateDigits(expectedOriginDate);
        TrainExceptionDTO matched = null;

        if (!targetDigits.isEmpty()) {
            for (TrainExceptionDTO dto : candidates) {
                String dtoDigits = normalizeDateDigits(dto.startDate());
                if (targetDigits.equals(dtoDigits)) {
                    matched = dto;
                    break;
                }
            }
        }

        if (matched == null && allowTodayFallback) {
            String todayDigits = normalizeDateDigits(todayIst());
            for (TrainExceptionDTO dto : candidates) {
                if (todayDigits.equals(normalizeDateDigits(dto.startDate()))) {
                    matched = dto;
                    break;
                }
            }
            if (matched == null) {
                matched = candidates.get(0);
            }
        }

        if (matched == null) {
            return null;
        }

        String status = classifyException(matched);
        String msg = buildConciseMessage(matched, status);
        return new ResolvedDisruption(status, msg, matched.startDate());
    }

    /**
     * Resolves the most relevant disruption for a station Timetable row while preserving its exact
     * origin startDate so the UI can tie the badge/message strictly to the affected rake date
     * (never mislabeling a running overnight rake with tomorrow's cancellation).
     * Prefers an exact match for today's arriving origin date; otherwise picks the earliest
     * upcoming disruption starting on or after todayIst.
     */
    public ResolvedDisruption resolveForStationTimetable(
            Map<String, List<TrainExceptionDTO>> index,
            String trainNumber,
            String expectedOriginDate,
            String todayIst
    ) {
        if (index == null || index.isEmpty() || trainNumber == null || trainNumber.isBlank()) {
            return null;
        }
        List<TrainExceptionDTO> candidates = index.get(trainNumber.trim().toUpperCase());
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }

        String targetDigits = normalizeDateDigits(expectedOriginDate);
        if (!targetDigits.isEmpty()) {
            for (TrainExceptionDTO dto : candidates) {
                if (targetDigits.equals(normalizeDateDigits(dto.startDate()))) {
                    String status = classifyException(dto);
                    return new ResolvedDisruption(status, buildConciseMessage(dto, status), dto.startDate());
                }
            }
        }

        String todayIso = normalizeIsoDate(todayIst);
        if (todayIso == null) {
            todayIso = todayIst();
        }
        TrainExceptionDTO earliestUpcoming = null;
        String earliestIso = null;
        for (TrainExceptionDTO dto : candidates) {
            String dtoIso = normalizeIsoDate(dto.startDate());
            if (dtoIso == null || dtoIso.compareTo(todayIso) < 0) {
                continue;
            }
            if (earliestIso == null || dtoIso.compareTo(earliestIso) < 0) {
                earliestIso = dtoIso;
                earliestUpcoming = dto;
            }
        }
        if (earliestUpcoming == null) {
            return null;
        }
        String status = classifyException(earliestUpcoming);
        return new ResolvedDisruption(status, buildConciseMessage(earliestUpcoming, status), earliestUpcoming.startDate());
    }

    public static Integer resolveRescheduledDelayMinutes(ResolvedDisruption dis, LocalTime scheduledTime) {
        if (dis == null || dis.status() == null || !dis.status().equalsIgnoreCase("RESCHEDULED")) {
            return null;
        }
        return parseRescheduledDelayMinutes(dis.message(), scheduledTime);
    }

    public static Integer parseRescheduledDelayMinutes(String message, LocalTime scheduledTime) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Matcher mColon = RESCHEDULE_BY_COLON_PATTERN.matcher(message);
        if (mColon.find()) {
            String hrsStr = mColon.group(1) != null ? mColon.group(1) : mColon.group(3);
            String minsStr = mColon.group(2) != null ? mColon.group(2) : mColon.group(4);
            int hrs = Integer.parseInt(hrsStr);
            int mins = Integer.parseInt(minsStr);
            int total = hrs * 60 + mins;
            if (total > 0 && total <= 2160) return total;
        }
        Matcher mHm = RESCHEDULE_BY_HM_PATTERN.matcher(message);
        if (mHm.find()) {
            int hrs = Integer.parseInt(mHm.group(1));
            int mins = mHm.group(2) != null ? Integer.parseInt(mHm.group(2)) : 0;
            int total = hrs * 60 + mins;
            if (total > 0 && total <= 2160) return total;
        }
        Matcher mHmLate = RESCHEDULE_HM_LATE_PATTERN.matcher(message);
        if (mHmLate.find()) {
            int hrs = Integer.parseInt(mHmLate.group(1));
            int mins = mHmLate.group(2) != null ? Integer.parseInt(mHmLate.group(2)) : 0;
            int total = hrs * 60 + mins;
            if (total > 0 && total <= 2160) return total;
        }
        Matcher mMin = RESCHEDULE_BY_MIN_PATTERN.matcher(message);
        if (mMin.find()) {
            int mins = Integer.parseInt(mMin.group(1));
            if (mins > 0 && mins <= 2160) return mins;
        }
        if (scheduledTime != null) {
            Matcher mTo = RESCHEDULE_TO_TIME_PATTERN.matcher(message);
            if (mTo.find()) {
                int hh = Integer.parseInt(mTo.group(1));
                int mm = Integer.parseInt(mTo.group(2));
                String amPm = mTo.group(3);
                if (amPm != null) {
                    boolean isPm = amPm.equalsIgnoreCase("PM");
                    if (isPm && hh < 12) hh += 12;
                    else if (!isPm && hh == 12) hh = 0;
                }
                if (hh >= 0 && hh <= 23 && mm >= 0 && mm <= 59) {
                    LocalTime newTime = LocalTime.of(hh, mm);
                    int diff = (int) java.time.Duration.between(scheduledTime, newTime).toMinutes();
                    if (diff < 0) diff += 1440;
                    if (diff > 0 && diff <= 1440) return diff;
                }
            }
        }
        return null;
    }

    public static String computeOriginDate(String travelDateIso, Integer dayOffsetAtStation) {
        String norm = normalizeIsoDate(travelDateIso);
        if (norm == null) return null;
        try {
            LocalDate base = LocalDate.parse(norm);
            int offset = (dayOffsetAtStation != null && dayOffsetAtStation > 1) ? dayOffsetAtStation - 1 : 0;
            return base.minusDays(offset).toString();
        } catch (Exception e) {
            return norm;
        }
    }

    private static Map<String, List<TrainExceptionDTO>> indexByTrain(List<TrainExceptionDTO> list) {
        if (list == null || list.isEmpty()) {
            return Map.of();
        }
        Map<String, List<TrainExceptionDTO>> map = new HashMap<>(Math.max(16, list.size() * 2));
        Set<String> seenPairs = new HashSet<>();
        for (TrainExceptionDTO dto : list) {
            if (dto == null || dto.trainNumber() == null || dto.trainNumber().isBlank()) continue;
            String keyNum = dto.trainNumber().trim().toUpperCase();
            String datePart = normalizeDateDigits(dto.startDate());
            if (!seenPairs.add(keyNum + "::" + datePart)) continue;
            map.computeIfAbsent(keyNum, k -> new ArrayList<>(1)).add(dto);
        }
        return map;
    }

    private static String classifyException(TrainExceptionDTO dto) {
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
        boolean isPartial = full.contains("PARTIAL") || full.contains("SHORT TERMINAT")
                || full.contains("SHORT ORIGINAT") || full.contains("SHORT-TERMINAT")
                || full.contains("SHORT-ORIGINAT");
        if (isPartial) return "PARTIALLY_CANCELLED";
        if (full.contains("CANCEL")) return "CANCELLED";
        if (full.contains("DIVERT")) return "DIVERTED";
        if (full.contains("RESCHED")) return "RESCHEDULED";
        return "DISRUPTED";
    }

    private static String buildConciseMessage(TrainExceptionDTO dto, String status) {
        String msg = dto.message();
        if ((msg == null || msg.isBlank()) && dto.exceptions() != null) {
            for (TrainExceptionDTO.ExceptionDetail d : dto.exceptions()) {
                if (d.message() != null && !d.message().isBlank()) {
                    msg = d.message();
                    break;
                }
            }
        }
        if (msg == null || msg.isBlank()) {
            return switch (status) {
                case "CANCELLED" -> "Train cancelled";
                case "PARTIALLY_CANCELLED" -> "Partially cancelled";
                case "DIVERTED" -> "Route diverted";
                case "RESCHEDULED" -> "Schedule revised";
                default -> "Service disruption reported";
            };
        }
        String trimmed = msg.trim().replaceAll("\\s+", " ");
        if (trimmed.length() <= 320) {
            return trimmed;
        }
        int cut = trimmed.lastIndexOf(' ', 317);
        if (cut < 200) {
            cut = 317;
        }
        return trimmed.substring(0, cut).trim() + "...";
    }

    public static String normalizeIsoDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim();
        if (clean.length() >= 10 && clean.charAt(4) == '-' && clean.charAt(7) == '-') {
            String candidate = clean.substring(0, 10);
            try {
                LocalDate.parse(candidate);
                return candidate;
            } catch (Exception ignored) {}
        }
        try {
            return LocalDate.parse(clean).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalizeDateDigits(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String norm = normalizeIsoDate(raw);
        if (norm != null) return norm.replace("-", "");
        return raw.replaceAll("[^0-9]", "");
    }
}
