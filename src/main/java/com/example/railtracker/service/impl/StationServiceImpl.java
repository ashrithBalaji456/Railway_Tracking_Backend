package com.example.railtracker.service.impl;

import com.example.railtracker.client.RailwayDataProvider;

import com.example.railtracker.dto.LiveStationBoardResponse;

import com.example.railtracker.dto.StationBoardTrainDto;

import com.example.railtracker.dto.StationDto;

import com.example.railtracker.dto.StationPassType;

import com.example.railtracker.dto.StationTrainLiveStatus;

import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainLiveStatusDto;

import com.example.railtracker.entity.Station;

import com.example.railtracker.exception.ResourceNotFoundException;

import com.example.railtracker.repository.StationRepository;

import com.example.railtracker.repository.TrainStationRepository;

import com.example.railtracker.entity.TrainStation;

import com.example.railtracker.service.DisruptionLookupHelper;
import com.example.railtracker.service.StationService;

import com.example.railtracker.service.TrainService;
import com.example.railtracker.util.TrainCategoryHelper;

import org.slf4j.Logger;

import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.context.annotation.Lazy;

import org.springframework.data.domain.PageRequest;

import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import org.springframework.cache.annotation.Cacheable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.time.LocalDateTime;

import java.time.LocalTime;

import java.time.OffsetDateTime;

import java.time.format.DateTimeFormatter;

import java.util.ArrayList;

import java.util.Comparator;

import java.util.List;

import java.util.Map;

import java.util.Set;

import java.util.HashSet;

import java.util.HashMap;

import java.util.Objects;

import java.util.concurrent.ConcurrentHashMap;

import java.util.stream.Collectors;

import java.time.ZoneId;

import java.time.ZonedDateTime;

import java.time.LocalDate;

import java.time.Duration;

import java.time.DayOfWeek;

import com.example.railtracker.entity.Train;

import com.example.railtracker.repository.TrainRepository;

@Service

public class StationServiceImpl implements StationService {

    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private static final Logger logger = LoggerFactory.getLogger(StationServiceImpl.class);

    private final StationRepository stationRepository;

    private final RailwayDataProvider railwayDataProvider;

    private final TrainStationRepository trainStationRepository;

    private final TrainRepository trainRepository;

    private final TrainService trainService;

    @Autowired(required = false)

    private org.springframework.cache.CacheManager cacheManager;

    @Autowired(required = false)

    private DisruptionLookupHelper disruptionLookupHelper;

    private final ConcurrentHashMap<String, Object> stationTrainsLocks = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Long> missingStationLookupCooldownMs = new ConcurrentHashMap<>();

    private record CachedRakeType(String value, long expiresAtMs) {}

    private final ConcurrentHashMap<String, CachedRakeType> rakeTypeCache = new ConcurrentHashMap<>();

    private static final long RAKE_TYPE_CACHE_TTL_MS = 6L * 60 * 60 * 1000L;

    private static final int MAX_RAKE_TYPE_CACHE_ENTRIES = 16_000;

    private static final long MISSING_STATION_COOLDOWN_MS = 24L * 60 * 60 * 1000L;

    private static final long DEPARTED_RETENTION_MINUTES = 20L;

    private static final long STOPPING_DWELL_RETENTION_MINUTES = 120L;

    private static final long TERMINATING_DWELL_RETENTION_MINUTES = 30L;

    private static final long PASS_THROUGH_DWELL_RETENTION_MINUTES = 20L;

    private static final long PASS_THROUGH_FEED_STALE_MINUTES = 15L;

    private static final long LEDGER_RETENTION_MINUTES = 150L;

    private static final int MAX_LIVE_PROBES_PER_REFRESH = 4;

    private static final int MAX_DELAYED_LIVE_PROBES_PER_REFRESH = 2;

    private static final int MAX_RESCHEDULED_LIVE_PROBES_PER_REFRESH = 2;

    private static final long CANCELLED_BOARD_RETENTION_MINUTES = 60L;

    private static final long CLEARED_PAST_TRAIN_TTL_MS = 12L * 60L * 60L * 1000L;

    private final ExecutorService liveProbeExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "station-live-probe");
        t.setDaemon(true);
        return t;
    });

    @jakarta.annotation.PreDestroy
    public void shutdownExecutors() {
        liveProbeExecutor.shutdownNow();
    }

    private final ConcurrentHashMap<String, ConcurrentHashMap<String, SnapshotTrainEntry>> stationSnapshotLedger = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Long> clearedPastTrainsMs = new ConcurrentHashMap<>();

    private record SnapshotTrainEntry(

            LiveStationBoardResponse.LiveStationBoardTrain train,

            ZonedDateTime lastSeenAt

    ) {
    }

    private record PendingLiveProbe(

            StationBoardTrainDto sbt,

            LocalDate candDate,

            LocalTime schedTime,

            ZonedDateTime candPassage,

            String journeyStartDate,

            String compKey,

            String jKey,

            int priority,

            long distanceMinutes,

            Integer reschedDelay

    ) {
    }

    private record LiveTelemetryState(

            StationTrainLiveStatus status,

            Integer delay,

            String actArr,

            String actDep,

            String expArr,

            String expDep,

            String platform

    ) {
    }

    private boolean hasPassedDownstreamStation(TrainLiveStatusDto live, String targetStationCode) {

        if (live == null || targetStationCode == null || live.stations() == null || live.stations().isEmpty()) {

            return false;

        }

        int targetIdx = -1;

        for (int i = 0; i < live.stations().size(); i++) {

            TrainLiveStatusDto.StationStatusDto st = live.stations().get(i);

            if (st.stationCode() != null && st.stationCode().equalsIgnoreCase(targetStationCode)) {

                targetIdx = i;

                break;

            }

        }

        if (targetIdx < 0 || targetIdx >= live.stations().size() - 1) {

            return false;

        }

        String currCode = live.currentStationCode() != null ? live.currentStationCode().trim() : null;

        for (int i = targetIdx + 1; i < live.stations().size(); i++) {

            TrainLiveStatusDto.StationStatusDto down = live.stations().get(i);

            String dStatus = down.status() != null ? down.status().toLowerCase() : "";

            if ((down.actualArrival() != null && !down.actualArrival().isBlank())

                    || (down.actualDeparture() != null && !down.actualDeparture().isBlank())

                    || dStatus.contains("depart")

                    || dStatus.contains("at-station")

                    || dStatus.contains("at_station")

                    || dStatus.contains("arriv")

                    || (currCode != null && down.stationCode() != null
                            && currCode.equalsIgnoreCase(down.stationCode()))) {

                return true;

            }

        }

        return false;

    }

    private LiveTelemetryState resolveFromLiveDto(

            TrainLiveStatusDto live,

            String stationCode,

            StationPassType passType,

            StationTrainLiveStatus currentStatus,

            Integer delay,

            String actArr,

            String actDep,

            String expArr,

            String expDep,

            String platform,

            ZonedDateTime nowIst) {

        StationTrainLiveStatus status = currentStatus != null ? currentStatus : StationTrainLiveStatus.SCHEDULED;

        if (live == null) {

            return new LiveTelemetryState(status, delay, actArr, actDep, expArr, expDep, platform);

        }

        TrainLiveStatusDto.StationStatusDto matchedStop = null;

        if (live.stations() != null) {

            for (TrainLiveStatusDto.StationStatusDto stop : live.stations()) {

                if (stop.stationCode() != null && stop.stationCode().equalsIgnoreCase(stationCode)) {

                    matchedStop = stop;

                    break;

                }

            }

        }

        if (matchedStop != null) {

            if (matchedStop.actualArrival() != null && !matchedStop.actualArrival().isBlank()) {

                actArr = matchedStop.actualArrival();

            }

            if (matchedStop.actualDeparture() != null && !matchedStop.actualDeparture().isBlank()) {

                actDep = matchedStop.actualDeparture();

            }

            if (matchedStop.expectedArrival() != null && !matchedStop.expectedArrival().isBlank()) {

                expArr = matchedStop.expectedArrival();

            }

            if (matchedStop.expectedDeparture() != null && !matchedStop.expectedDeparture().isBlank()) {

                expDep = matchedStop.expectedDeparture();

            }

            if (matchedStop.delayMinutes() != null) {

                delay = matchedStop.delayMinutes();

            } else if (live.delayMinutes() != null) {

                delay = live.delayMinutes();

            }

            if (matchedStop.platform() != null && !matchedStop.platform().isBlank()) {

                platform = matchedStop.platform();

            }

            String sStatus = matchedStop.status() != null ? matchedStop.status().toLowerCase() : "";

            boolean hasActualDep = actDep != null && !actDep.isBlank();

            boolean hasActualArr = actArr != null && !actArr.isBlank();

            if (sStatus.contains("not-start") || sStatus.contains("not_start")) {

                status = StationTrainLiveStatus.NOT_STARTED;

                actDep = null;

            } else if (sStatus.contains("at-station") || sStatus.contains("at_station")) {

                status = StationTrainLiveStatus.AT_STATION;

                actDep = null;

            } else if (sStatus.contains("depart")
                    || (hasActualDep && !sStatus.contains("arriv") && !sStatus.contains("upcoming"))) {

                status = StationTrainLiveStatus.DEPARTED;

            } else if (sStatus.contains("arriv") || (hasActualArr && !hasActualDep)) {

                status = StationTrainLiveStatus.ARRIVED;

                actDep = null;

            } else if (sStatus.contains("upcoming") || sStatus.contains("approach")) {

                status = StationTrainLiveStatus.UPCOMING;

                actDep = null;

            } else if (Boolean.TRUE.equals(live.isCancelled())
                    || (live.skippedStations() != null && live.skippedStations().contains(stationCode.toUpperCase()))) {

                status = StationTrainLiveStatus.STATUS_UNAVAILABLE;

            } else if (live.currentStationCode() != null && !live.currentStationCode().isBlank()
                    && status == StationTrainLiveStatus.SCHEDULED) {

                status = StationTrainLiveStatus.UPCOMING;

            }

        } else {

            if (live.delayMinutes() != null) {

                delay = live.delayMinutes();

            }

            if (live.currentStationCode() != null && live.currentStationCode().equalsIgnoreCase(stationCode)) {

                status = (status == StationTrainLiveStatus.ARRIVED) ? StationTrainLiveStatus.ARRIVED
                        : StationTrainLiveStatus.AT_STATION;

            } else if (live.currentStationCode() != null && !live.currentStationCode().isBlank()
                    && status == StationTrainLiveStatus.SCHEDULED) {

                status = StationTrainLiveStatus.UPCOMING;

            }

        }

        // Downstream Progression Check: if train already reached/passed any downstream
        // stop, clear stuck AT_STATION/ARRIVED/UPCOMING

        if (hasPassedDownstreamStation(live, stationCode)

                && status != StationTrainLiveStatus.DEPARTED

                && status != StationTrainLiveStatus.STATUS_UNAVAILABLE

                && status != StationTrainLiveStatus.NOT_STARTED) {

            status = StationTrainLiveStatus.DEPARTED;

        }

        // Pass-Through Unscheduled Halt Stale-Freeze Guard: auto-clear stale non-stop
        // freeze after 15m without live refresh

        if (passType == StationPassType.PASS_THROUGH

                && (status == StationTrainLiveStatus.AT_STATION || status == StationTrainLiveStatus.ARRIVED)

                && live.lastUpdatedAt() != null) {

            long feedAgeMins = Duration.between(live.lastUpdatedAt().atZone(IST_ZONE), nowIst).toMinutes();

            if (feedAgeMins > PASS_THROUGH_FEED_STALE_MINUTES) {

                status = StationTrainLiveStatus.DEPARTED;

            }

        }

        return new LiveTelemetryState(status, delay, actArr, actDep, expArr, expDep, platform);

    }

    private void executePastCandidateProbes(
            List<PendingLiveProbe> probes,
            int maxProbes,
            String stationCode,
            ZonedDateTime refStart,
            ZonedDateTime refEnd,
            DateTimeFormatter timeFmt,
            Set<String> presentTrainKeys,
            List<LiveStationBoardResponse.LiveStationBoardTrain> candidateTrains) {
        executePastCandidateProbes(probes, maxProbes, stationCode, refStart, refEnd, timeFmt,
                presentTrainKeys, candidateTrains, null);
    }

    private void executePastCandidateProbes(
            List<PendingLiveProbe> probes,
            int maxProbes,
            String stationCode,
            ZonedDateTime refStart,
            ZonedDateTime refEnd,
            DateTimeFormatter timeFmt,
            Set<String> presentTrainKeys,
            List<LiveStationBoardResponse.LiveStationBoardTrain> candidateTrains,
            Set<String> resolvedLiveProbeKeys) {
        if (probes == null || probes.isEmpty() || maxProbes <= 0 || trainService == null) {
            return;
        }
        probes.sort(Comparator.comparingInt(PendingLiveProbe::priority)
                .thenComparingLong(PendingLiveProbe::distanceMinutes));

        // Pick top eligible probes up to maxProbes, then run upstream live fetches in parallel
        // (cuts busy-junction SC board latency from 8x2.5s ~20s down to ~3-5s with identical quota).
        List<PendingLiveProbe> selected = new ArrayList<>(maxProbes);
        for (PendingLiveProbe probe : probes) {
            if (selected.size() >= maxProbes) break;
            if (presentTrainKeys.contains(probe.compKey()) || presentTrainKeys.contains(probe.jKey())) continue;
            selected.add(probe);
        }
        if (selected.isEmpty()) return;

        List<CompletableFuture<TrainLiveStatusDto>> futures = new ArrayList<>(selected.size());
        for (PendingLiveProbe probe : selected) {
            String normNum = probe.sbt().trainNumber().trim().toUpperCase();
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return trainService.getTrainLiveStatus(normNum, probe.journeyStartDate());
                } catch (Exception ex) {
                    logger.debug("Priority past-candidate lookup for train {} failed: {}", normNum, ex.getMessage());
                    return null;
                }
            }, liveProbeExecutor));
        }

        for (int i = 0; i < selected.size(); i++) {
            PendingLiveProbe probe = selected.get(i);
            String normNum = probe.sbt().trainNumber().trim().toUpperCase();
            TrainLiveStatusDto probedLive = null;
            try {
                probedLive = futures.get(i).get(8, TimeUnit.SECONDS);
                if (probedLive != null) {
                    if (resolvedLiveProbeKeys != null) {
                        resolvedLiveProbeKeys.add(probe.jKey());
                        resolvedLiveProbeKeys.add(probe.compKey());
                    }
                    logger.info("Priority past-candidate lookup for train {} ({}) at {}: succeeded",
                            normNum, probe.sbt().trainName(), stationCode);
                }
            } catch (Exception ex) {
                logger.debug("Priority past-candidate lookup timed out/failed for {}: {}", normNum, ex.getMessage());
            }

            LiveStationBoardResponse.LiveStationBoardTrain candTrain = tryBuildScheduledCandidate(
                    probe.sbt(), probe.candDate(), probe.schedTime(), probe.journeyStartDate(),
                    stationCode, probedLive, refStart, refEnd, timeFmt, probe.reschedDelay()
            );

            if (candTrain != null) {
                String effectiveJDate = candTrain.journeyDate() != null ? candTrain.journeyDate()
                        : probe.journeyStartDate();
                String passageTimeStr = probe.schedTime().format(timeFmt);
                String finalJKey = normNum + "_" + effectiveJDate;
                String finalCompKey = finalJKey + "_" + passageTimeStr;
                if (!presentTrainKeys.contains(finalCompKey) && !presentTrainKeys.contains(finalJKey)) {
                    candidateTrains.add(candTrain);
                    presentTrainKeys.add(finalCompKey);
                    presentTrainKeys.add(finalJKey);
                }
            }
            if ((candTrain == null || !shouldIncludeInLiveBoard(candTrain, refStart, refEnd))
                    && isConfirmedClearedPastStop(probedLive, stationCode, refStart)) {
                markPastTrainClearedForStation(stationCode, normNum, probe.journeyStartDate());
            }
        }
    }

    private boolean isConfirmedClearedPastStop(
            TrainLiveStatusDto live,
            String stationCode,
            ZonedDateTime refStart) {
        if (live == null) {
            return false;
        }
        if (Boolean.TRUE.equals(live.isCancelled())) {
            return true;
        }
        if (hasPassedDownstreamStation(live, stationCode)) {
            return true;
        }
        if (live.stations() != null && stationCode != null) {
            for (TrainLiveStatusDto.StationStatusDto st : live.stations()) {
                if (st.stationCode() != null && st.stationCode().equalsIgnoreCase(stationCode)) {
                    String actDep = st.actualDeparture();
                    if (actDep != null && !actDep.isBlank()) {
                        ZonedDateTime actualDepTime = parsePassageDateTime(actDep, refStart);
                        long elapsedMins = Duration.between(actualDepTime, refStart).toMinutes();
                        if (elapsedMins > DEPARTED_RETENTION_MINUTES) {
                            return true;
                        }
                    }
                    break;
                }
            }
        }
        return false;
    }

    private boolean isPastTrainClearedForStation(String stationCode, String trainNum, String journeyStartDate) {
        if (stationCode == null || trainNum == null || journeyStartDate == null) {
            return false;
        }
        String key = stationCode.trim().toUpperCase() + ":" + trainNum + "_" + journeyStartDate;
        Long expiresAt = clearedPastTrainsMs.get(key);
        if (expiresAt == null) {
            return false;
        }
        if (System.currentTimeMillis() > expiresAt) {
            clearedPastTrainsMs.remove(key, expiresAt);
            return false;
        }
        return true;
    }

    private void markPastTrainClearedForStation(String stationCode, String trainNum, String journeyStartDate) {
        if (stationCode == null || trainNum == null || journeyStartDate == null) {
            return;
        }
        if (clearedPastTrainsMs.size() > 5000) {
            long now = System.currentTimeMillis();
            clearedPastTrainsMs.entrySet().removeIf(e -> e.getValue() < now);
        }
        String key = stationCode.trim().toUpperCase() + ":" + trainNum + "_" + journeyStartDate;
        clearedPastTrainsMs.put(key, System.currentTimeMillis() + CLEARED_PAST_TRAIN_TTL_MS);
    }

    private LiveStationBoardResponse.LiveStationBoardTrain tryBuildScheduledCandidate(

            StationBoardTrainDto sbt,

            LocalDate candDate,

            LocalTime schedTime,

            String expectedJourneyDate,

            String stationCode,

            TrainLiveStatusDto live,

            ZonedDateTime refStart,

            ZonedDateTime refEnd,

            DateTimeFormatter timeFmt) {

        return tryBuildScheduledCandidate(sbt, candDate, schedTime, expectedJourneyDate, stationCode,
                live, refStart, refEnd, timeFmt, null);
    }

    private LiveStationBoardResponse.LiveStationBoardTrain tryBuildScheduledCandidate(

            StationBoardTrainDto sbt,

            LocalDate candDate,

            LocalTime schedTime,

            String expectedJourneyDate,

            String stationCode,

            TrainLiveStatusDto live,

            ZonedDateTime refStart,

            ZonedDateTime refEnd,

            DateTimeFormatter timeFmt,

            Integer fallbackRescheduledDelay) {

        return tryBuildScheduledCandidate(sbt, candDate, schedTime, expectedJourneyDate, stationCode,
                live, refStart, refEnd, timeFmt, fallbackRescheduledDelay, null);
    }

    private LiveStationBoardResponse.LiveStationBoardTrain tryBuildScheduledCandidate(

            StationBoardTrainDto sbt,

            LocalDate candDate,

            LocalTime schedTime,

            String expectedJourneyDate,

            String stationCode,

            TrainLiveStatusDto live,

            ZonedDateTime refStart,

            ZonedDateTime refEnd,

            DateTimeFormatter timeFmt,

            Integer fallbackRescheduledDelay,

            DisruptionLookupHelper.ResolvedDisruption disruption) {

        if (live != null && live.startDate() != null && !live.startDate().isBlank()) {

            try {

                String rawStart = live.startDate().trim();

                if (rawStart.length() >= 10) {

                    expectedJourneyDate = LocalDate.parse(rawStart.substring(0, 10)).toString();

                }

            } catch (Exception e) {

                logger.debug("Failed to parse live startDate {}: {}", live.startDate(), e.getMessage());

            }

        }

        boolean isKnownFullCancel = disruption != null
                && disruption.status() != null
                && disruption.status().toUpperCase().contains("CANCEL")
                && !disruption.status().toUpperCase().contains("PARTIAL");

        StationPassType passType = Boolean.TRUE.equals(sbt.isHalt()) ? StationPassType.STOPPING
                : StationPassType.PASS_THROUGH;

        LiveTelemetryState state = resolveFromLiveDto(

                live, stationCode, passType,
                isKnownFullCancel ? StationTrainLiveStatus.STATUS_UNAVAILABLE : StationTrainLiveStatus.SCHEDULED,

                null, null, null, null, null, sbt.platform(), refStart

        );

        StationTrainLiveStatus status = isKnownFullCancel ? StationTrainLiveStatus.STATUS_UNAVAILABLE : state.status();

        Integer delay = isKnownFullCancel ? null : state.delay();

        if (!isKnownFullCancel
                && (delay == null || delay <= 0)
                && fallbackRescheduledDelay != null
                && fallbackRescheduledDelay > 0
                && status != StationTrainLiveStatus.ARRIVED
                && status != StationTrainLiveStatus.AT_STATION
                && status != StationTrainLiveStatus.DEPARTED) {
            delay = fallbackRescheduledDelay;
        }

        String actArr = isKnownFullCancel ? null : state.actArr();

        String actDep = isKnownFullCancel ? null : state.actDep();

        String platform = state.platform();

        boolean isConfirmedActiveOrRecent = status == StationTrainLiveStatus.ARRIVED

                || status == StationTrainLiveStatus.AT_STATION

                || status == StationTrainLiveStatus.DEPARTED;

        ZonedDateTime candPassage = ZonedDateTime.of(candDate, schedTime, IST_ZONE);

        ZonedDateTime expPassage = (delay != null && delay > 0) ? candPassage.plusMinutes(delay) : candPassage;

        boolean isScheduledEarlier = candPassage.isBefore(refStart.minusMinutes(2));

        if (!isConfirmedActiveOrRecent) {

            if (isKnownFullCancel) {
                if (candPassage.isBefore(refStart.minusMinutes(CANCELLED_BOARD_RETENTION_MINUTES))
                        || candPassage.isAfter(refEnd)) {
                    return null;
                }
            } else if (isScheduledEarlier) {

                if (delay == null || delay <= 0)
                    return null;

                if (expPassage.isBefore(refStart.minusMinutes(2)) || expPassage.isAfter(refEnd))
                    return null;

            } else {

                if (expPassage.isAfter(refEnd) || expPassage.isBefore(refStart.minusMinutes(2)))
                    return null;

            }

        }

        String schArr = sbt.scheduledArrival() != null ? sbt.scheduledArrival().format(timeFmt) : null;

        String schDep = sbt.scheduledDeparture() != null ? sbt.scheduledDeparture().format(timeFmt) : null;

        String expArr = state.expArr();

        if ((expArr == null || expArr.isBlank()) && sbt.scheduledArrival() != null) {

            ZonedDateTime arrDt = ZonedDateTime.of(candDate, sbt.scheduledArrival(), IST_ZONE);

            if (delay != null && delay != 0)
                arrDt = arrDt.plusMinutes(delay);

            expArr = arrDt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        }

        String expDep = state.expDep();

        if ((expDep == null || expDep.isBlank()) && sbt.scheduledDeparture() != null) {

            ZonedDateTime depDt = ZonedDateTime.of(candDate, sbt.scheduledDeparture(), IST_ZONE);

            if (delay != null && delay != 0)
                depDt = depDt.plusMinutes(delay);

            expDep = depDt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        }

        if (actArr != null && !actArr.isBlank())
            expArr = actArr;

        if (actDep != null && !actDep.isBlank() && status == StationTrainLiveStatus.DEPARTED)
            expDep = actDep;

        if (status != StationTrainLiveStatus.DEPARTED)
            actDep = null;

        String srcCode = sbt.sourceStation() != null ? sbt.sourceStation() : stationCode;

        String destCode = sbt.destinationStation() != null ? sbt.destinationStation() : stationCode;

        return new LiveStationBoardResponse.LiveStationBoardTrain(

                sbt.trainNumber(), sbt.trainName(), sbt.trainType(),

                new LiveStationBoardResponse.StationCodeName(srcCode, srcCode),

                new LiveStationBoardResponse.StationCodeName(destCode, destCode),

                passType, schArr, schDep, expArr, expDep,

                delay, platform, status, sbt.runningDays(), actArr, actDep, expectedJourneyDate,
                sbt.rakeType(),
                disruption != null ? disruption.status() : null,
                disruption != null ? disruption.message() : null

        );

    }

    private List<LiveStationBoardResponse.LiveStationBoardTrain> collectDisappearedLedgerTrains(

            String stationCode,

            Set<String> presentTrainKeys,

            ZonedDateTime windowStart,

            ZonedDateTime windowEnd,

            List<LiveStationBoardResponse.LiveStationBoardTrain> candidateTrains) {

        List<LiveStationBoardResponse.LiveStationBoardTrain> toReconcile = new ArrayList<>();

        if (stationCode == null)
            return toReconcile;

        ConcurrentHashMap<String, SnapshotTrainEntry> ledger = stationSnapshotLedger
                .get(stationCode.trim().toUpperCase());

        if (ledger == null || ledger.isEmpty())
            return toReconcile;

        ZonedDateTime cutoff = windowStart.minusMinutes(LEDGER_RETENTION_MINUTES);

        ledger.entrySet().removeIf(e -> e.getValue() == null || e.getValue().lastSeenAt() == null
                || e.getValue().lastSeenAt().isBefore(cutoff));

        for (SnapshotTrainEntry entry : ledger.values()) {

            LiveStationBoardResponse.LiveStationBoardTrain lt = entry.train();

            if (lt == null || lt.trainNumber() == null)
                continue;

            String normNum = lt.trainNumber().trim().toUpperCase();

            String jDate = lt.journeyDate() != null && !lt.journeyDate().isBlank() ? lt.journeyDate().trim()
                    : windowStart.toLocalDate().toString();

            String pTime = lt.scheduledArrival() != null && !lt.scheduledArrival().isBlank()
                    ? lt.scheduledArrival().trim()
                    : (lt.scheduledDeparture() != null ? lt.scheduledDeparture().trim() : "");

            String compKey = normNum + "_" + jDate + "_" + pTime;

            String jKey = normNum + "_" + jDate;

            if (presentTrainKeys.contains(compKey) || presentTrainKeys.contains(jKey))
                continue;

            if (lt.liveStatus() == StationTrainLiveStatus.DEPARTED && lt.actualDeparture() != null
                    && !lt.actualDeparture().isBlank()) {

                if (shouldIncludeInLiveBoard(lt, windowStart, windowEnd)) {

                    candidateTrains.add(lt);

                    presentTrainKeys.add(compKey);

                    presentTrainKeys.add(jKey);

                }

            } else {

                toReconcile.add(lt);

            }

        }

        return toReconcile;

    }

    private void updateStationSnapshotLedger(

            String stationCode,

            List<LiveStationBoardResponse.LiveStationBoardTrain> trains,

            ZonedDateTime nowIst) {

        if (stationCode == null || trains == null)
            return;

        String stationKey = stationCode.trim().toUpperCase();

        ConcurrentHashMap<String, SnapshotTrainEntry> ledger =

                stationSnapshotLedger.computeIfAbsent(stationKey, k -> new ConcurrentHashMap<>());

        ZonedDateTime cutoff = nowIst.minusMinutes(LEDGER_RETENTION_MINUTES);

        ledger.entrySet().removeIf(e -> e.getValue() == null || e.getValue().lastSeenAt() == null
                || e.getValue().lastSeenAt().isBefore(cutoff));

        for (LiveStationBoardResponse.LiveStationBoardTrain t : trains) {

            if (t == null || t.trainNumber() == null)
                continue;

            String jDate = t.journeyDate() != null && !t.journeyDate().isBlank() ? t.journeyDate().trim()
                    : nowIst.toLocalDate().toString();

            String key = t.trainNumber().trim().toUpperCase() + "_" + jDate;

            ledger.put(key, new SnapshotTrainEntry(t, nowIst));

        }

    }

    public void setCacheManager(org.springframework.cache.CacheManager cacheManager) {

        this.cacheManager = cacheManager;

    }

    public void clearStationSnapshotLedger() {

        stationSnapshotLedger.clear();

    }

    @Autowired

    public StationServiceImpl(

            StationRepository stationRepository,

            RailwayDataProvider railwayDataProvider,

            TrainStationRepository trainStationRepository,

            TrainRepository trainRepository,

            @Lazy TrainService trainService) {

        this.stationRepository = stationRepository;

        this.railwayDataProvider = railwayDataProvider;

        this.trainStationRepository = trainStationRepository;

        this.trainRepository = trainRepository;

        this.trainService = trainService;

    }

    // Overloaded constructor for tests or callers without TrainService

    public StationServiceImpl(

            StationRepository stationRepository,

            RailwayDataProvider railwayDataProvider,

            TrainStationRepository trainStationRepository,

            TrainRepository trainRepository) {

        this(stationRepository, railwayDataProvider, trainStationRepository, trainRepository, null);

    }

    @Override

    @Transactional

    @Cacheable(value = "station:lookup", key = "#query")

    public List<StationDto> searchStations(String query) {

        if (query == null || query.trim().isEmpty()) {

            return List.of();

        }

        String cleanQuery = query.trim();

        logger.debug("Searching stations locally with query: {}", cleanQuery);

        List<Station> localStations = stationRepository.searchStations(cleanQuery, PageRequest.of(0, 25));

        if (!localStations.isEmpty()) {

            return localStations.stream()

                    .map(this::mapToDto)

                    .collect(Collectors.toList());

        }

        logger.info("No local stations found. Fetching from external provider for query: {}", query);

        try {

            List<StationDto> externalStations = railwayDataProvider.searchStations(query);
            if (externalStations != null && !externalStations.isEmpty()) {
                java.util.Set<String> codes = new java.util.LinkedHashSet<>();
                for (StationDto dto : externalStations) {
                    if (dto != null && dto.stationCode() != null && !dto.stationCode().isBlank()) {
                        codes.add(dto.stationCode().trim());
                    }
                }
                java.util.Set<String> existingCodes = new java.util.HashSet<>();
                if (codes.size() == 1) {
                    String onlyCode = codes.iterator().next();
                    stationRepository.findByStationCode(onlyCode)
                            .ifPresent(s -> existingCodes.add(s.getStationCode().trim().toUpperCase()));
                } else if (!codes.isEmpty()) {
                    for (Station s : stationRepository.findByStationCodeIn(codes)) {
                        if (s != null && s.getStationCode() != null) {
                            existingCodes.add(s.getStationCode().trim().toUpperCase());
                        }
                    }
                }
                java.util.List<Station> toSave = new java.util.ArrayList<>();
                java.util.Set<String> pendingCodes = new java.util.HashSet<>();
                for (StationDto dto : externalStations) {
                    if (dto == null || dto.stationCode() == null || dto.stationCode().isBlank()) continue;
                    String normCode = dto.stationCode().trim().toUpperCase();
                    if (!existingCodes.contains(normCode) && pendingCodes.add(normCode)) {
                        toSave.add(new Station(
                                dto.stationCode(),
                                dto.stationName(),
                                dto.city(),
                                dto.state(),
                                dto.latitude(),
                                dto.longitude()
                        ));
                    }
                }
                if (!toSave.isEmpty()) {
                    stationRepository.saveAll(toSave);
                    logger.debug("Batch saved {} new stations locally", toSave.size());
                }
            }

            return externalStations != null ? externalStations : List.of();

        } catch (Exception e) {

            logger.error("Failed to fetch stations externally", e);

            return List.of();

        }

    }

    @Override

    @Transactional

    public StationDto getStationDetails(String stationCode) {

        if (stationCode == null || stationCode.trim().isEmpty()) {

            throw new ResourceNotFoundException("Station code cannot be empty");

        }

        String cleanCode = stationCode.trim().toUpperCase();

        logger.debug("Retrieving details for station: {}", cleanCode);

        return stationRepository.findByStationCode(cleanCode)

                .map(this::mapToDto)

                .orElseGet(() -> {

                    Long lastMiss = missingStationLookupCooldownMs.get(cleanCode);
                    if (lastMiss != null && (System.currentTimeMillis() - lastMiss) < MISSING_STATION_COOLDOWN_MS) {
                        return new StationDto(cleanCode, cleanCode, null, null, null, null, true, null, null, null, null,
                                null, null);
                    }

                    logger.info("Station {} not found locally. Searching externally.", cleanCode);

                    try {

                        List<StationDto> searchResults = railwayDataProvider.searchStations(cleanCode);

                        StationDto foundDto = searchResults.stream()

                                .filter(s -> s.stationCode() != null && s.stationCode().equalsIgnoreCase(cleanCode))

                                .findFirst()

                                .orElse(null);

                        if (foundDto != null) {

                            missingStationLookupCooldownMs.remove(cleanCode);

                            Station station = new Station(

                                    foundDto.stationCode().toUpperCase(),

                                    foundDto.stationName(),

                                    foundDto.city(),

                                    foundDto.state(),

                                    foundDto.latitude(),

                                    foundDto.longitude()

                );

                            stationRepository.save(station);

                            return foundDto;

                        }

                        missingStationLookupCooldownMs.put(cleanCode, System.currentTimeMillis());

                    } catch (Exception e) {

                        missingStationLookupCooldownMs.put(cleanCode, System.currentTimeMillis());

                        logger.warn("External lookup failed for station {}: {}", cleanCode, e.getMessage());

                    }

                    return new StationDto(cleanCode, cleanCode, null, null, null, null, true, null, null, null, null,
                            null, null);

                });

    }

    @Override

    public List<StationBoardTrainDto> getStationTrains(String stationCode, String type) {

        return getStationTrains(stationCode, type, false);

    }

    private List<StationBoardTrainDto> filterTrainsByType(List<StationBoardTrainDto> allTrains, String type) {

        if (allTrains == null)
            return List.of();

        if (type == null || type.equalsIgnoreCase("ALL")) {

            return allTrains;

        } else if (type.equalsIgnoreCase("STOPPING")) {

            return allTrains.stream().filter(StationBoardTrainDto::isHalt).collect(Collectors.toList());

        } else if (type.equalsIgnoreCase("NON_STOP")) {

            return allTrains.stream().filter(t -> !t.isHalt()).collect(Collectors.toList());

        }

        return allTrains;

    }

    @Override

    public List<StationBoardTrainDto> getStationTrains(String stationCode, String type, boolean forceRefresh) {

        logger.debug("Retrieving trains for station: {} with filter: {} (forceRefresh={})", stationCode, type,
                forceRefresh);

        String cleanCode = stationCode != null ? stationCode.trim().toUpperCase() : "";

        String normType = (type != null && !type.isBlank()) ? type.trim().toUpperCase() : "ALL";

        String cacheKey = cleanCode + ":" + normType;

        String allCacheKey = cleanCode + ":ALL";

        if (!forceRefresh && cacheManager != null) {

            try {

                var cache = cacheManager.getCache("station:trains");

                if (cache != null) {

                    var wrapper = cache.get(cacheKey);

                    if (wrapper != null && wrapper.get() instanceof List<?> cachedList) {

                        logger.debug("Cache hit for station:trains key: {}", cacheKey);

                        @SuppressWarnings("unchecked")

                        List<StationBoardTrainDto> typed = (List<StationBoardTrainDto>) cachedList;

                        return enrichStationBoardWithDbRakeTypes(typed);

                    }

                    if (!"ALL".equals(normType)) {

                        var allWrapper = cache.get(allCacheKey);

                        if (allWrapper != null && allWrapper.get() instanceof List<?> allCachedList) {

                            logger.debug("Derived cache hit for station:trains key: {} from {}", cacheKey, allCacheKey);

                            @SuppressWarnings("unchecked")

                            List<StationBoardTrainDto> typedAll = (List<StationBoardTrainDto>) allCachedList;

                            return enrichStationBoardWithDbRakeTypes(filterTrainsByType(typedAll, normType));

                        }

                    }

                }

            } catch (Exception e) {

                logger.warn("Cache read error for station:trains: {}", e.getMessage());

            }

        }

        Object lock = stationTrainsLocks.computeIfAbsent(cleanCode, k -> new Object());

        synchronized (lock) {

            if (!forceRefresh && cacheManager != null) {

                try {

                    var cache = cacheManager.getCache("station:trains");

                    if (cache != null) {

                        var wrapper = cache.get(allCacheKey);

                        if (wrapper != null && wrapper.get() instanceof List<?> allCachedList) {

                            @SuppressWarnings("unchecked")

                            List<StationBoardTrainDto> typedAll = (List<StationBoardTrainDto>) allCachedList;

                            return enrichStationBoardWithDbRakeTypes(filterTrainsByType(typedAll, normType));

                        }

                    }

                } catch (Exception ignored) {
                }

            }

            List<StationBoardTrainDto> allTrains = null;

            try {

                try {

                    getStationDetails(stationCode);

                } catch (ResourceNotFoundException e) {

                    logger.warn(
                            "Station {} is not available in lookup data. Continuing with empty/remote board lookup.",
                            stationCode, e);

                }

                allTrains = railwayDataProvider.getStationBoard(stationCode, true);

                if (allTrains != null) {

                    allTrains = allTrains.stream()

                            .map(t -> ensureOriginDestHalts(t, stationCode))

                            .collect(Collectors.toList());

                    saveStationTrainsIfMissing(allTrains);

                }

                allTrains = enrichArrivalDays(allTrains, stationCode);

                List<StationBoardTrainDto> result = filterTrainsByType(allTrains, normType);

                if (cacheManager != null && allTrains != null && !allTrains.isEmpty()) {

                    try {

                        var cache = cacheManager.getCache("station:trains");

                        if (cache != null) {

                            cache.put(allCacheKey, allTrains);

                            if (!"ALL".equals(normType) && result != null && !result.isEmpty()) {

                                cache.put(cacheKey, result);

                            }

                        }

                    } catch (Exception e) {

                        logger.warn("Cache write error for station:trains: {}", e.getMessage());

                    }

                }

                return enrichStationBoardWithDbRakeTypes(result);

            } catch (Exception e) {

                if (forceRefresh && cacheManager != null) {

                    try {

                        var cache = cacheManager.getCache("station:trains");

                        if (cache != null) {

                            var wrapper = cache.get(cacheKey);

                            if (wrapper != null && wrapper.get() instanceof List<?> cachedList) {

                                logger.warn("Preserving existing cached station:trains on error for key {}: {}",
                                        cacheKey, e.getMessage());

                                @SuppressWarnings("unchecked")

                                List<StationBoardTrainDto> typed = (List<StationBoardTrainDto>) cachedList;

                                return enrichStationBoardWithDbRakeTypes(typed);

                            }

                        }

                    } catch (Exception ignored) {
                    }

                }

                throw e;

            }

        }

    }

    @Override

    @Cacheable(value = "station:live", key = "#stationCode + '-' + #hoursAhead + '-' + #type")

    public List<StationBoardTrainDto> getStationLiveBoard(String stationCode, int hoursAhead, String type) {

        logger.debug("Retrieving live board for station: {} with hoursAhead: {} and filter: {}", stationCode,
                hoursAhead, type);

        try {

            getStationDetails(stationCode);

        } catch (ResourceNotFoundException e) {

            logger.warn("Station {} is not available in lookup data. Continuing with empty/remote live board lookup.",
                    stationCode, e);

        }

        List<StationBoardTrainDto> liveBoard = railwayDataProvider.getStationLiveBoard(stationCode, hoursAhead, type);

        if (liveBoard != null) {

            liveBoard = liveBoard.stream()

                    .map(t -> ensureOriginDestHalts(t, stationCode))

                    .collect(Collectors.toList());

            saveStationTrainsIfMissing(liveBoard);

        }

        return enrichStationBoardWithDbRakeTypes(enrichArrivalDays(liveBoard, stationCode));

    }

    @Override

    public LiveStationBoardResponse getLiveStationBoardDetails(String stationCode, int hours) {

        return getLiveStationBoardDetails(stationCode, hours, false);

    }

    @Override

    public LiveStationBoardResponse getLiveStationBoardDetails(String stationCode, int hours, boolean forceRefresh) {

        logger.debug("Retrieving live board details for station: {} for next {} hours (forceRefresh={})", stationCode,
                hours, forceRefresh);

        String cacheKey = (stationCode != null ? stationCode.trim().toUpperCase() : "") + ":" + hours;

        if (!forceRefresh && cacheManager != null) {

            try {

                var cache = cacheManager.getCache("live-station");

                if (cache != null) {

                    var wrapper = cache.get(cacheKey);

                    if (wrapper != null && wrapper.get() instanceof LiveStationBoardResponse cachedRes) {

                        logger.debug("Cache hit for live-station key: {}", cacheKey);

                        return enrichLiveBoardWithDbRakeTypes(overlayWarmTrainLiveCache(cachedRes, stationCode));

                    }

                }

            } catch (Exception e) {

                logger.warn("Cache read error for live-station: {}", e.getMessage());

            }

        }

        StationDto st = null;

        try {

            st = getStationDetails(stationCode);

        } catch (ResourceNotFoundException e) {

            logger.warn("Station {} is not available in lookup data. Continuing.", stationCode);

        }

        DateTimeFormatter timeFmt = DateTimeFormatter.ofPattern("HH:mm");

        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);

        ZonedDateTime windowStart = nowIst;

        ZonedDateTime windowEnd = nowIst.plusHours(hours);

        String fromWindow = windowStart.format(timeFmt);

        String toWindow = windowEnd.format(timeFmt);

        LiveStationBoardResponse.WindowInfo windowInfo = new LiveStationBoardResponse.WindowInfo(

                fromWindow,

                toWindow,

                hours,

                windowStart.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),

                windowEnd.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

        );

        LiveStationBoardResponse rawResponse = null;

        try {

            rawResponse = railwayDataProvider.getLiveStationBoardDetails(stationCode, hours);

        } catch (Exception e) {

            logger.debug("Live station endpoint /stations/{}/live not accessible on current tier: {}", stationCode,
                    e.getMessage());

        }

        List<LiveStationBoardResponse.LiveStationBoardTrain> candidateTrains = new ArrayList<>();

        Set<String> presentTrainKeys = new HashSet<>();

        if (rawResponse != null && rawResponse.trains() != null && !rawResponse.trains().isEmpty()) {

            for (LiveStationBoardResponse.LiveStationBoardTrain t : rawResponse.trains()) {

                candidateTrains.add(t);

                if (t.trainNumber() != null) {

                    String normNum = t.trainNumber().trim().toUpperCase();

                    String jDate = t.journeyDate() != null && !t.journeyDate().isBlank() ? t.journeyDate().trim()
                            : windowStart.toLocalDate().toString();

                    String passageTime = t.scheduledArrival() != null && !t.scheduledArrival().isBlank()
                            ? t.scheduledArrival().trim()
                            : (t.scheduledDeparture() != null ? t.scheduledDeparture().trim() : "");

                    presentTrainKeys.add(normNum + "_" + jDate + "_" + passageTime);

                    presentTrainKeys.add(normNum + "_" + jDate);

                }

            }

        }

        // Rolling Station Snapshot Ledger: recover trains RailRadar dropped upon
        // arrival/departure

        int liveLookupsRemaining = MAX_LIVE_PROBES_PER_REFRESH;

        List<LiveStationBoardResponse.LiveStationBoardTrain> disappearedLedgerTrains =

                collectDisappearedLedgerTrains(stationCode, presentTrainKeys, windowStart, windowEnd, candidateTrains);

        for (LiveStationBoardResponse.LiveStationBoardTrain lt : disappearedLedgerTrains) {

            if (lt.trainNumber() == null)
                continue;

            String normNum = lt.trainNumber().trim().toUpperCase();

            String jDate = lt.journeyDate() != null && !lt.journeyDate().isBlank() ? lt.journeyDate().trim()
                    : windowStart.toLocalDate().toString();

            String pTime = lt.scheduledArrival() != null && !lt.scheduledArrival().isBlank()
                    ? lt.scheduledArrival().trim()
                    : (lt.scheduledDeparture() != null ? lt.scheduledDeparture().trim() : "");

            String jKey = normNum + "_" + jDate;

            String compKey = normNum + "_" + jDate + "_" + pTime;

            if (presentTrainKeys.contains(jKey) || presentTrainKeys.contains(compKey))
                continue;

            TrainLiveStatusDto live = getCachedTrainLiveStatus(normNum, jDate);

            if (live == null && liveLookupsRemaining > 0 && trainService != null) {

                boolean wasHolding = lt.liveStatus() == StationTrainLiveStatus.ARRIVED
                        || lt.liveStatus() == StationTrainLiveStatus.AT_STATION;

                ZonedDateTime estPass = resolvePassageDateTime(lt, windowStart);

                long minsDiff = Math.abs(Duration.between(estPass, windowStart).toMinutes());

                if (wasHolding || minsDiff <= 120) {

                    try {

                        live = trainService.getTrainLiveStatus(normNum, jDate);

                        liveLookupsRemaining--;

                        logger.info("Priority snapshot reconciliation for disappeared train {} at {}", normNum,
                                stationCode);

                    } catch (Exception ex) {

                        logger.debug("Priority snapshot probe for {} failed: {}", normNum, ex.getMessage());

                    }

                }

            }

            LiveStationBoardResponse.LiveStationBoardTrain reconciled = lt;

            if (live != null) {

                LiveTelemetryState state = resolveFromLiveDto(

                        live, stationCode, lt.passType(), lt.liveStatus(),

                        lt.delayMinutes(), lt.actualArrival(), lt.actualDeparture(),

                        lt.expectedArrival(), lt.expectedDeparture(), lt.platform(), windowStart

                );

                reconciled = new LiveStationBoardResponse.LiveStationBoardTrain(

                        lt.trainNumber(), lt.trainName(), lt.trainType(),

                        lt.source(), lt.destination(), lt.passType(),

                        lt.scheduledArrival(), lt.scheduledDeparture(),

                        state.expArr(), state.expDep(), state.delay(), state.platform(),

                        state.status(), lt.runningDays(), state.actArr(), state.actDep(), jDate

                );

            }

            boolean isConfirmedActiveOrDeparted = reconciled.liveStatus() == StationTrainLiveStatus.ARRIVED

                    || reconciled.liveStatus() == StationTrainLiveStatus.AT_STATION

                    || reconciled.liveStatus() == StationTrainLiveStatus.DEPARTED;

            if ((live != null || isConfirmedActiveOrDeparted)
                    && shouldIncludeInLiveBoard(reconciled, windowStart, windowEnd)) {

                candidateTrains.add(reconciled);

                presentTrainKeys.add(compKey);

                presentTrainKeys.add(jKey);

            }

        }

        List<StationBoardTrainDto> scheduledTrains = null;

        try {

            scheduledTrains = getStationTrains(stationCode, "ALL", false);

        } catch (Exception e) {

            logger.debug("Scheduled timetable lookup for station {} failed: {}", stationCode, e.getMessage());

        }

        Map<String, Integer> arrivalDayMap = new HashMap<>();

        Map<String, Integer> departureDayMap = new HashMap<>();

        Map<String, List<TrainExceptionDTO>> liveDisruptionIdx = disruptionLookupHelper != null
                ? disruptionLookupHelper.loadActiveIndex()
                : Map.of();

        if (scheduledTrains != null) {

            for (StationBoardTrainDto sbt : scheduledTrains) {

                if (sbt.trainNumber() != null) {

                    String tn = sbt.trainNumber().trim().toUpperCase();

                    if (sbt.arrivalDay() != null)
                        arrivalDayMap.put(tn, sbt.arrivalDay());

                    if (sbt.departureDay() != null)
                        departureDayMap.put(tn, sbt.departureDay());

                }

            }

        }

        // Merge valid scheduled timetable trains (Pass 1: zero-API cache up to 36h
        // lookback; Pass 2: priority probes)

        if (scheduledTrains != null && !scheduledTrains.isEmpty()) {

            final ZonedDateTime refStart = windowStart;

            final ZonedDateTime refEnd = windowEnd;

            LocalDate baseDate = refStart.toLocalDate();

            List<PendingLiveProbe> pendingProbes = new ArrayList<>();
            List<PendingLiveProbe> delayedStoppingProbes = new ArrayList<>();
            List<PendingLiveProbe> deferredFallbackProbes = new ArrayList<>();
            List<LiveStationBoardResponse.LiveStationBoardTrain> deferredFallbacks = new ArrayList<>();
            List<PendingLiveProbe> rescheduledProbes = new ArrayList<>();

            for (StationBoardTrainDto sbt : scheduledTrains) {

                if (sbt == null || sbt.trainNumber() == null)
                    continue;

                LocalTime schedTime = null;

                Integer passageDay = null;

                if (sbt.scheduledArrival() != null) {

                    schedTime = sbt.scheduledArrival();

                    passageDay = sbt.arrivalDay() != null && sbt.arrivalDay() > 0 ? sbt.arrivalDay()
                            : sbt.departureDay();

                } else if (sbt.scheduledDeparture() != null) {

                    schedTime = sbt.scheduledDeparture();

                    passageDay = sbt.departureDay() != null && sbt.departureDay() > 0 ? sbt.departureDay()
                            : sbt.arrivalDay();

                }

                if (schedTime == null)
                    continue;

                LocalDate[] candDates = new LocalDate[] {

                        baseDate.minusDays(2),

                        baseDate.minusDays(1),

                        baseDate,

                        baseDate.plusDays(1)

                };

                for (LocalDate candDate : candDates) {

                    ZonedDateTime candPassage = ZonedDateTime.of(candDate, schedTime, IST_ZONE);

                    if (candPassage.isAfter(refEnd.plusMinutes(15)))
                        continue;

                    // Support up to 48h lookback (e.g., 24h-36h+ delayed or rescheduled trains)

                    if (candPassage.isBefore(refStart.minusHours(48)))
                        continue;

                    int dayOffset = (passageDay != null && passageDay > 1) ? passageDay - 1 : 0;

                    LocalDate journeyStartDate = candDate.minusDays(dayOffset);

                    if (!isOperatingOnDate(sbt.runningDays(), journeyStartDate))
                        continue;

                    String normNum = sbt.trainNumber().trim().toUpperCase();

                    String expectedJourneyDate = journeyStartDate.toString();

                    String passageTimeStr = schedTime.format(timeFmt);

                    String compKey = normNum + "_" + expectedJourneyDate + "_" + passageTimeStr;

                    String jKey = normNum + "_" + expectedJourneyDate;

                    if (presentTrainKeys.contains(compKey) || presentTrainKeys.contains(jKey))
                        continue;

                    TrainLiveStatusDto cachedLive = getCachedTrainLiveStatus(normNum, expectedJourneyDate, stationCode,
                            candDate, schedTime);

                    DisruptionLookupHelper.ResolvedDisruption dis = null;
                    Integer reschedDelay = null;
                    if (!liveDisruptionIdx.isEmpty() && disruptionLookupHelper != null) {
                        dis = disruptionLookupHelper.resolve(liveDisruptionIdx, normNum, expectedJourneyDate, false);
                        reschedDelay = DisruptionLookupHelper.resolveRescheduledDelayMinutes(dis, schedTime);
                    }

                    boolean hasActiveReschedule = reschedDelay != null && reschedDelay > 0;
                    ZonedDateTime effectivePassage = hasActiveReschedule
                            ? candPassage.plusMinutes(reschedDelay)
                            : candPassage;
                    boolean isPastEffective = effectivePassage.isBefore(refStart.minusMinutes(2));
                    boolean isReschedStillInsideWindow = hasActiveReschedule
                            && !effectivePassage.isBefore(refStart.minusMinutes(2))
                            && !effectivePassage.isAfter(refEnd);

                    boolean knownFullCancel = dis != null
                            && dis.status() != null
                            && dis.status().toUpperCase().contains("CANCEL")
                            && !dis.status().toUpperCase().contains("PARTIAL");
                    boolean isCancelledInWindow = knownFullCancel
                            && !candPassage.isBefore(refStart.minusMinutes(CANCELLED_BOARD_RETENTION_MINUTES))
                            && !candPassage.isAfter(refEnd);

                    if (cachedLive == null && isReschedStillInsideWindow && candPassage.isBefore(refStart.minusMinutes(2))) {
                        // Original scheduled passage is already past (e.g. multi-hour en-route delay on top of origin reschedule).
                        // Always queue Pass 2A live probing so real delay replaces the origin-only reschedule estimate.
                        long minsSinceOrig = Math.max(0L, Duration.between(candPassage, refStart).toMinutes());
                        if (!knownFullCancel && minsSinceOrig <= 48L * 60L
                                && !isPastTrainClearedForStation(stationCode, normNum, expectedJourneyDate)) {
                            PendingLiveProbe rp = new PendingLiveProbe(
                                    sbt, candDate, schedTime, candPassage,
                                    expectedJourneyDate, compKey, jKey, 0, minsSinceOrig, reschedDelay
                            );
                            rescheduledProbes.add(rp);
                            LiveStationBoardResponse.LiveStationBoardTrain fallbackCand = tryBuildScheduledCandidate(
                                    sbt, candDate, schedTime, expectedJourneyDate, stationCode,
                                    null, refStart, refEnd, timeFmt, reschedDelay, dis
                            );
                            if (fallbackCand != null) {
                                deferredFallbackProbes.add(rp);
                                deferredFallbacks.add(fallbackCand);
                            }
                            continue;
                        }
                    }

                    if (cachedLive == null && isPastEffective && !isReschedStillInsideWindow && !isCancelledInWindow) {

                        if (!knownFullCancel && !isPastTrainClearedForStation(stationCode, normNum, expectedJourneyDate)) {

                            long minsInPast = Duration.between(effectivePassage, refStart).toMinutes();

                            if (hasActiveReschedule && minsInPast >= 0 && minsInPast <= 48L * 60L) {
                                rescheduledProbes.add(new PendingLiveProbe(
                                        sbt, candDate, schedTime, candPassage,
                                        expectedJourneyDate, compKey, jKey, 0, minsInPast, reschedDelay
                                ));
                            } else if (Boolean.TRUE.equals(sbt.isHalt()) && minsInPast > 240L && minsInPast <= 15L * 60L) {
                                delayedStoppingProbes.add(new PendingLiveProbe(
                                        sbt, candDate, schedTime, candPassage,
                                        expectedJourneyDate, compKey, jKey, 1, minsInPast, null
                                ));
                            } else if (minsInPast >= 0 && minsInPast <= 240L) {
                                int stopPriority = Boolean.TRUE.equals(sbt.isHalt()) ? 1 : 2;
                                pendingProbes.add(new PendingLiveProbe(
                                        sbt, candDate, schedTime, candPassage,
                                        expectedJourneyDate, compKey, jKey, stopPriority, minsInPast, null
                                ));
                            }

                        }

                        continue;

                    }

                    LiveStationBoardResponse.LiveStationBoardTrain candTrain = tryBuildScheduledCandidate(

                            sbt, candDate, schedTime, expectedJourneyDate, stationCode,

                            cachedLive, refStart, refEnd, timeFmt, reschedDelay, dis

                    );

                    if (candTrain != null) {

                        String effectiveJDate = candTrain.journeyDate() != null ? candTrain.journeyDate()
                                : expectedJourneyDate;

                        String finalJKey = normNum + "_" + effectiveJDate;

                        String finalCompKey = finalJKey + "_" + passageTimeStr;

                        if (!presentTrainKeys.contains(finalCompKey) && !presentTrainKeys.contains(finalJKey)) {

                            candidateTrains.add(candTrain);

                            presentTrainKeys.add(finalCompKey);

                            presentTrainKeys.add(finalJKey);

                        }

                    }

                }

            }

            // Pass 2A: Probe actively RESCHEDULED past trains with dedicated slots (never starves normal trains)
            Set<String> resolvedReschedLiveKeys = new HashSet<>();
            if (trainService != null && !rescheduledProbes.isEmpty()) {
                executePastCandidateProbes(
                        rescheduledProbes, MAX_RESCHEDULED_LIVE_PROBES_PER_REFRESH, stationCode,
                        refStart, refEnd, timeFmt, presentTrainKeys, candidateTrains, resolvedReschedLiveKeys
                );
            }

            // Re-insert origin-reschedule fallbacks ONLY for trains where Pass 2A did NOT get a live response
            // (never re-inserting stale 9:40 PM origin estimates when /live confirmed 12:07 AM outside window!)
            for (int fi = 0; fi < deferredFallbacks.size(); fi++) {
                PendingLiveProbe fp = deferredFallbackProbes.get(fi);
                LiveStationBoardResponse.LiveStationBoardTrain fb = deferredFallbacks.get(fi);
                String fbNorm = fp.sbt().trainNumber() != null ? fp.sbt().trainNumber().trim().toUpperCase() : "";
                String effJDate = fb.journeyDate() != null ? fb.journeyDate() : fp.journeyStartDate();
                String fJKey = fbNorm + "_" + effJDate;
                String fCompKey = fJKey + "_" + fp.schedTime().format(timeFmt);
                if (!presentTrainKeys.contains(fCompKey) && !presentTrainKeys.contains(fJKey)
                        && !resolvedReschedLiveKeys.contains(fp.jKey()) && !resolvedReschedLiveKeys.contains(fp.compKey())) {
                    candidateTrains.add(fb);
                    presentTrainKeys.add(fCompKey);
                    presentTrainKeys.add(fJKey);
                }
            }

            // Pass 2B: Execute prioritized normal/recent live probes (stopping first, closest first)
            if (liveLookupsRemaining > 0 && trainService != null && !pendingProbes.isEmpty()) {
                executePastCandidateProbes(
                        pendingProbes, liveLookupsRemaining, stationCode,
                        refStart, refEnd, timeFmt, presentTrainKeys, candidateTrains
                );
            }

            // Pass 2C: Dedicated lane for deeply delayed stopping trains (4h..12h past schedule)
            // so busy junctions like KZJ never starve late Express/SF trains (e.g. 4h 45m late 17405).
            if (trainService != null && !delayedStoppingProbes.isEmpty()) {
                executePastCandidateProbes(
                        delayedStoppingProbes, MAX_DELAYED_LIVE_PROBES_PER_REFRESH, stationCode,
                        refStart, refEnd, timeFmt, presentTrainKeys, candidateTrains
                );
            }

        }

        saveLiveTrainsIfMissing(candidateTrains);

        final ZonedDateTime finalWindowStart = windowStart;

        final ZonedDateTime finalWindowEnd = windowEnd;

        // Batch station name lookup in ONE query

        Set<String> codesToFetch = new HashSet<>();

        for (LiveStationBoardResponse.LiveStationBoardTrain t : candidateTrains) {

            if (t.source() != null && t.source().code() != null)
                codesToFetch.add(t.source().code().trim().toUpperCase());

            if (t.destination() != null && t.destination().code() != null)
                codesToFetch.add(t.destination().code().trim().toUpperCase());

        }

        Map<String, String> stationNameMap = codesToFetch.isEmpty() ? Map.of() :

                stationRepository.findByStationCodeIn(codesToFetch).stream()

                        .collect(Collectors.toMap(

                                s -> s.getStationCode().toUpperCase(),

                                com.example.railtracker.entity.Station::getStationName,

                                (existing, rep) -> existing

                        ));

        List<LiveStationBoardResponse.LiveStationBoardTrain> enrichedTrains = candidateTrains.stream()

                .map(t -> {

                    String srcCode = t.source().code();

                    String srcName = stationNameMap.getOrDefault(srcCode != null ? srcCode.toUpperCase() : "", srcCode);

                    String destCode = t.destination().code();

                    String destName = stationNameMap.getOrDefault(destCode != null ? destCode.toUpperCase() : "",
                            destCode);

                    boolean isOriginOrDest = stationCode.equalsIgnoreCase(srcCode)
                            || stationCode.equalsIgnoreCase(destCode);

                    StationPassType resolvedPassType = isOriginOrDest ? StationPassType.STOPPING : t.passType();

                    StationTrainLiveStatus resolvedStatus = t.liveStatus() != null ? t.liveStatus()
                            : StationTrainLiveStatus.SCHEDULED;

                    String actArr = t.actualArrival();

                    String actDep = t.actualDeparture();

                    String expArr = t.expectedArrival();

                    String expDep = t.expectedDeparture();

                    Integer delay = t.delayMinutes();

                    String platform = t.platform();

                    String effectiveJourneyDate = t.journeyDate();

                    // Check arrival/departure day maps if journeyDate needs to be corrected for
                    // multi-rake trains

                    if (effectiveJourneyDate == null || effectiveJourneyDate.isBlank()) {

                        LocalDate stDate = finalWindowStart.toLocalDate();

                        LocalTime pTime = parseLocalTime(t.expectedArrival() != null ? t.expectedArrival()
                                : (t.expectedDeparture() != null ? t.expectedDeparture() : t.scheduledArrival()));

                        if (pTime != null) {

                            ZonedDateTime pToday = ZonedDateTime.of(stDate, pTime, IST_ZONE);

                            if (pToday.isBefore(finalWindowStart.minusMinutes(30))) {

                                stDate = stDate.plusDays(1);

                            }

                        }

                        int offset = 0;

                        if (t.trainNumber() != null) {

                            String tn = t.trainNumber().trim().toUpperCase();

                            Integer dbDay = (t.scheduledArrival() != null)

                                    ? (arrivalDayMap.get(tn) != null ? arrivalDayMap.get(tn) : departureDayMap.get(tn))

                                    : (departureDayMap.get(tn) != null ? departureDayMap.get(tn)
                                            : arrivalDayMap.get(tn));

                            if (dbDay != null && dbDay > 1) {

                                offset = dbDay - 1;

                            }

                        }

                        effectiveJourneyDate = stDate.minusDays(offset).toString();

                    }

                    // Reconcile against zero-API train:live cache across
                    // AT_STATION/ARRIVED/UPCOMING/SCHEDULED

                    // to pick up live arrival, departure, downstream station progression, or stale
                    // pass-through halts.

                    if (resolvedStatus == StationTrainLiveStatus.AT_STATION

                            || resolvedStatus == StationTrainLiveStatus.ARRIVED

                            || resolvedStatus == StationTrainLiveStatus.UPCOMING

                            || resolvedStatus == StationTrainLiveStatus.SCHEDULED) {

                        TrainLiveStatusDto cachedLive = getCachedTrainLiveStatus(t.trainNumber(), effectiveJourneyDate);

                        LiveTelemetryState liveState = resolveFromLiveDto(

                                cachedLive, stationCode, resolvedPassType, resolvedStatus,

                                delay, actArr, actDep, expArr, expDep, platform, finalWindowStart

                );

                        resolvedStatus = liveState.status();

                        delay = liveState.delay();

                        actArr = liveState.actArr();

                        actDep = liveState.actDep();

                        expArr = liveState.expArr();

                        expDep = liveState.expDep();

                        platform = liveState.platform();

                    }

                    String resolvedDisStatus = t.disruptionStatus();
                    String resolvedDisMsg = t.disruptionMessage();
                    DisruptionLookupHelper.ResolvedDisruption resolvedDis = null;
                    if (!liveDisruptionIdx.isEmpty() && disruptionLookupHelper != null && t.trainNumber() != null) {
                        resolvedDis = disruptionLookupHelper.resolve(
                                liveDisruptionIdx, t.trainNumber().trim(), effectiveJourneyDate, false);
                        if (resolvedDis != null) {
                            resolvedDisStatus = resolvedDis.status();
                            resolvedDisMsg = resolvedDis.message();
                        }
                    }

                    if ((delay == null || delay <= 0)
                            && resolvedStatus != StationTrainLiveStatus.ARRIVED
                            && resolvedStatus != StationTrainLiveStatus.AT_STATION
                            && resolvedStatus != StationTrainLiveStatus.DEPARTED
                            && resolvedDis != null) {
                        LocalTime schRef = parseLocalTime(t.scheduledArrival());
                        if (schRef == null) {
                            schRef = parseLocalTime(t.scheduledDeparture());
                        }
                        Integer reschedDelay = DisruptionLookupHelper.resolveRescheduledDelayMinutes(resolvedDis, schRef);
                        if (reschedDelay != null && reschedDelay > 0) {
                            delay = reschedDelay;
                        }
                    }

                    if (resolvedDisStatus != null
                            && resolvedDisStatus.toUpperCase().contains("CANCEL")
                            && !resolvedDisStatus.toUpperCase().contains("PARTIAL")) {
                        resolvedStatus = StationTrainLiveStatus.STATUS_UNAVAILABLE;
                        actArr = null;
                        actDep = null;
                        expArr = null;
                        expDep = null;
                        delay = null;
                        platform = null;
                    }

                    // Precedence 1: Confirmed departure telemetry -> DEPARTED

                    if (actDep != null && !actDep.isBlank()) {

                        resolvedStatus = StationTrainLiveStatus.DEPARTED;

                    } else if (resolvedStatus == StationTrainLiveStatus.DEPARTED) {

                        // Passed downstream or cleared without departure timestamp

                    } else if (actArr != null && !actArr.isBlank()) {

                        resolvedStatus = (resolvedStatus == StationTrainLiveStatus.ARRIVED)

                                ? StationTrainLiveStatus.ARRIVED

                                : StationTrainLiveStatus.AT_STATION;

                        actDep = null;

                    } else if (resolvedStatus == StationTrainLiveStatus.AT_STATION
                            || resolvedStatus == StationTrainLiveStatus.ARRIVED) {

                        actDep = null;

                    } else if (resolvedStatus == StationTrainLiveStatus.NOT_STARTED) {

                        actDep = null;

                    } else {

                        actDep = null;

                    }

                    LocalTime sArrTime = parseLocalTime(t.scheduledArrival());

                    LocalTime eArrTime = parseLocalTime(expArr);

                    boolean delayUpdatedFromRaw = !java.util.Objects.equals(delay, t.delayMinutes()) && delay != null && delay != 0;

                    boolean expArrStillStale = expArr == null || expArr.isBlank()
                            || expArr.equalsIgnoreCase(t.scheduledArrival())
                            || (sArrTime != null && sArrTime.equals(eArrTime))
                            || (delayUpdatedFromRaw && java.util.Objects.equals(expArr, t.expectedArrival()));

                    if (expArrStillStale) {

                        if (actArr != null && !actArr.isBlank()) {

                            expArr = actArr;

                        } else if (delay != null && delay != 0 && sArrTime != null) {

                            expArr = formatDelayedIso(sArrTime, delay, finalWindowStart);

                        }

                    }

                    LocalTime sDepTime = parseLocalTime(t.scheduledDeparture());

                    LocalTime eDepTime = parseLocalTime(expDep);

                    boolean expDepStillStale = expDep == null || expDep.isBlank()
                            || expDep.equalsIgnoreCase(t.scheduledDeparture())
                            || (sDepTime != null && sDepTime.equals(eDepTime))
                            || (delayUpdatedFromRaw && java.util.Objects.equals(expDep, t.expectedDeparture()));

                    if (expDepStillStale) {

                        if (actDep != null && !actDep.isBlank() && resolvedStatus == StationTrainLiveStatus.DEPARTED) {

                            expDep = actDep;

                        } else if (delay != null && delay != 0 && sDepTime != null) {

                            expDep = formatDelayedIso(sDepTime, delay, finalWindowStart);

                        }

                    }

                    return new LiveStationBoardResponse.LiveStationBoardTrain(

                            t.trainNumber(),

                            t.trainName(),

                            t.trainType(),

                            new LiveStationBoardResponse.StationCodeName(srcCode, srcName),

                            new LiveStationBoardResponse.StationCodeName(destCode, destName),

                            resolvedPassType,

                            t.scheduledArrival(),

                            t.scheduledDeparture(),

                            expArr,

                            expDep,

                            delay,

                            platform,

                            resolvedStatus,

                            t.runningDays(),

                            actArr,

                            actDep,

                            effectiveJourneyDate,

                            t.rakeType(),

                            resolvedDisStatus,

                            resolvedDisMsg

                );

                })

                .filter(t -> shouldIncludeInLiveBoard(t, finalWindowStart, finalWindowEnd))

                .sorted((t1, t2) -> {

                    int p1 = getLiveStatusPriority(t1.liveStatus());

                    int p2 = getLiveStatusPriority(t2.liveStatus());

                    if (p1 != p2) {

                        return Integer.compare(p1, p2);

                    }

                    ZonedDateTime dt1 = resolvePassageDateTime(t1, finalWindowStart);

                    ZonedDateTime dt2 = resolvePassageDateTime(t2, finalWindowStart);

                    return dt1.compareTo(dt2);

                })

                .collect(Collectors.toList());

        LiveStationBoardResponse.StationInfo resolvedStation = new LiveStationBoardResponse.StationInfo(

                st != null ? st.stationCode() : stationCode,

                st != null ? st.stationName() : stationCode,

                st != null ? st.city() : null,

                st != null && st.latitude() != null ? st.latitude() : 0.0,

                st != null && st.longitude() != null ? st.longitude() : 0.0

        );

        LiveStationBoardResponse result = new LiveStationBoardResponse(resolvedStation, windowInfo, enrichedTrains);

        updateStationSnapshotLedger(stationCode, enrichedTrains, finalWindowStart);

        if (cacheManager != null && result != null) {

            try {

                var cache = cacheManager.getCache("live-station");

                if (cache != null) {

                    cache.put(cacheKey, result);

                }

            } catch (Exception e) {

                logger.warn("Cache write error for live-station: {}", e.getMessage());

            }

        }

        return enrichLiveBoardWithDbRakeTypes(result);

    }

    private TrainLiveStatusDto getCachedTrainLiveStatus(String trainNumber, String journeyDate) {

        return getCachedTrainLiveStatus(trainNumber, journeyDate, null, null, null);

    }

    private TrainLiveStatusDto getCachedTrainLiveStatus(String trainNumber, String journeyDate, String stationCode,
            LocalDate candDate, LocalTime schedTime) {

        if (cacheManager == null || trainNumber == null || trainNumber.isBlank()) {

            return null;

        }

        try {

            var cache = cacheManager.getCache("train:live");

            if (cache == null)
                return null;

            String key = trainNumber.trim() + "_"
                    + (journeyDate != null && !journeyDate.isBlank() ? journeyDate.trim() : "current");

            var wrapper = cache.get(key);

            if (wrapper != null && wrapper.get() instanceof TrainLiveStatusDto cachedDto) {

                if (isLiveCacheValid(cachedDto, journeyDate)) {

                    return cachedDto;

                }

            }

            if (journeyDate != null && !journeyDate.isBlank()) {

                var currentWrapper = cache.get(trainNumber.trim() + "_current");

                if (currentWrapper != null && currentWrapper.get() instanceof TrainLiveStatusDto currDto) {

                    if (isLiveCacheValid(currDto, journeyDate)) {

                        return currDto;

                    }

                    // Multi-day station stop matching: if journeyDate didn't match origin
                    // startDate,

                    // verify if currDto has a stop for stationCode matching candidate date/time at
                    // this station.

                    if (stationCode != null && candDate != null && currDto.stations() != null) {

                        for (TrainLiveStatusDto.StationStatusDto stop : currDto.stations()) {

                            if (stop.stationCode() != null && stop.stationCode().equalsIgnoreCase(stationCode)) {

                                String stopTimeStr = stop.scheduledArrival() != null ? stop.scheduledArrival()
                                        : stop.scheduledDeparture();

                                if (stopTimeStr != null && !stopTimeStr.isBlank()) {

                                    try {

                                        ZonedDateTime stopDt = ZonedDateTime.parse(stopTimeStr);

                                        if (stopDt.toLocalDate().equals(candDate)) {

                                            if (schedTime == null || Math.abs(Duration
                                                    .between(stopDt.toLocalTime(), schedTime).toMinutes()) <= 15) {

                                                if (currDto.lastUpdatedAt() != null) {

                                                    long minutesOld = java.time.Duration
                                                            .between(currDto.lastUpdatedAt(),
                                                                    java.time.LocalDateTime.now(IST_ZONE))
                                                            .toMinutes();

                                                    if (minutesOld <= 45 && minutesOld >= -5) {

                                                        return currDto;

                                                    }

                                                } else {

                                                    return currDto;

                                                }

                                            }

                                        }

                                    } catch (Exception e) {

                                        // Ignore parse error on stop time

                                    }

                                }

                                break;

                            }

                        }

                    }

                }

            }

        } catch (Exception e) {

            logger.debug("Cache lookup for train:live {}_{} failed: {}", trainNumber, journeyDate, e.getMessage());

        }

        return null;

    }

    private boolean isLiveCacheValid(TrainLiveStatusDto dto, String requestedJourneyDate) {

        if (dto == null)
            return false;

        if (requestedJourneyDate != null && !requestedJourneyDate.isBlank()) {

            if (dto.startDate() != null && !dto.startDate().isBlank()) {

                String req = requestedJourneyDate.replaceAll("[^0-9]", "");

                String resp = dto.startDate().replaceAll("[^0-9]", "");

                if (!req.isEmpty() && !resp.isEmpty() && !req.equals(resp)) {

                    return false;

                }

            }

        }

        // Telemetry freshness validation: cached live telemetry older than 15 minutes
        // is considered stale

        if (dto.lastUpdatedAt() != null) {

            long minutesOld = java.time.Duration.between(dto.lastUpdatedAt(), java.time.LocalDateTime.now(IST_ZONE))
                    .toMinutes();

            if (minutesOld > 15 || minutesOld < -5) {

                return false;

            }

        }

        return true;

    }

    public boolean isOperatingOnDate(String runningDays, LocalDate journeyStartDate) {

        if (journeyStartDate == null) {

            return true;

        }

        if (runningDays == null || runningDays.isBlank()) {

            return true;

        }

        String days = runningDays.trim().toUpperCase();

        if (days.equals("DAILY") || days.equals("ALL") || days.equals("EVERYDAY") || days.contains("DAILY")) {

            return true;

        }

        DayOfWeek dow = journeyStartDate.getDayOfWeek();

        String dowName = dow.name(); // e.g. "SUNDAY", "MONDAY"

        String dowShort3 = dowName.substring(0, 3); // "SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"

        String dowShort2 = dowName.substring(0, 2); // "SU", "MO", "TU", "WE", "TH", "FR", "SA"

        String[] tokens = days.split("[,\\s/|]+");

        for (String token : tokens) {

            String t = token.trim();

            if (t.isEmpty())
                continue;

            if (t.equals("DAILY") || t.equals("ALL"))
                return true;

            if (t.equals(dowName) || t.equals(dowShort3) || t.equals(dowShort2)) {

                return true;

            }

            // Strict ISO-8601 numeric weekday parsing: 1=Monday, ..., 7=Sunday

            if (t.equals(String.valueOf(dow.getValue()))) {

                return true;

            }

        }

        if (days.contains(dowShort3)) {

            return true;

        }

        return false;

    }

    private boolean isTimeInWindow(LocalTime arr, LocalTime dep, LocalTime start, LocalTime end) {

        LocalTime t = arr != null ? arr : dep;

        if (t == null)
            return true;

        if (start.isBefore(end)) {

            return !t.isBefore(start) && !t.isAfter(end);

        } else {

            return !t.isBefore(start) || !t.isAfter(end);

        }

    }

    private int getMinutesFromNow(LocalTime arr, LocalTime dep, LocalTime now) {

        LocalTime t = arr != null ? arr : dep;

        if (t == null)
            return 1440;

        int diff = (int) java.time.Duration.between(now, t).toMinutes();

        return diff < 0 ? diff + 1440 : diff;

    }

    private LocalTime parseLocalTime(String timeStr) {

        if (timeStr == null || timeStr.isBlank())
            return null;

        try {

            String clean = timeStr.trim();

            if (clean.contains("T")) {

                int tIdx = clean.indexOf('T');

                if (clean.length() >= tIdx + 6) {

                    clean = clean.substring(tIdx + 1, tIdx + 6);

                }

            } else if (clean.length() > 5) {

                clean = clean.substring(0, 5);

            }

            return LocalTime.parse(clean);

        } catch (Exception e) {

            return null;

        }

    }

    private ZonedDateTime resolvePassageDateTime(LiveStationBoardResponse.LiveStationBoardTrain t,
            ZonedDateTime refStart) {

        if (t == null)
            return refStart.plusYears(1);

        boolean isScheduledFallback = (t.expectedArrival() == null || t.expectedArrival().isBlank())
                && (t.expectedDeparture() == null || t.expectedDeparture().isBlank())
                && (t.actualArrival() == null || t.actualArrival().isBlank())
                && (t.actualDeparture() == null || t.actualDeparture().isBlank());

        String timeStr = t.expectedArrival() != null && !t.expectedArrival().isBlank() ? t.expectedArrival() :

                t.expectedDeparture() != null && !t.expectedDeparture().isBlank() ? t.expectedDeparture() :

                        t.actualArrival() != null && !t.actualArrival().isBlank() ? t.actualArrival() :

                                t.actualDeparture() != null && !t.actualDeparture().isBlank() ? t.actualDeparture() :

                                        t.scheduledArrival() != null && !t.scheduledArrival().isBlank()
                                                ? t.scheduledArrival()
                                                :

                                                t.scheduledDeparture();

        if (timeStr == null || timeStr.isBlank())
            return refStart.plusYears(1);

        if (timeStr.contains("T")) {

            return parsePassageDateTime(timeStr, refStart);

        }

        ZonedDateTime parsed = parsePassageDateTime(timeStr, refStart);

        if (isScheduledFallback && t.delayMinutes() != null && t.delayMinutes() > 0) {

            return parsed.plusMinutes(t.delayMinutes());

        }

        return parsed;

    }

    public boolean shouldIncludeInLiveBoard(LiveStationBoardResponse.LiveStationBoardTrain t, ZonedDateTime nowIst,
            ZonedDateTime windowEnd) {

        if (t == null)
            return false;

        StationTrainLiveStatus status = t.liveStatus() != null ? t.liveStatus() : StationTrainLiveStatus.SCHEDULED;

        switch (status) {

            case DEPARTED: {

                String actDep = t.actualDeparture();

                if (actDep == null || actDep.isBlank()) {

                    return false;

                }

                ZonedDateTime actualDepTime = parsePassageDateTime(actDep, nowIst);

                long elapsedMinutes = Duration.between(actualDepTime, nowIst).toMinutes();

                // Retain recently departed trains for 20 minutes (with -2m clock-skew buffer)

                return elapsedMinutes >= -2 && elapsedMinutes <= DEPARTED_RETENTION_MINUTES;

            }

            case ARRIVED:

            case AT_STATION: {

                if (t.actualDeparture() != null && !t.actualDeparture().isBlank()) {

                    ZonedDateTime actualDepTime = parsePassageDateTime(t.actualDeparture(), nowIst);

                    long elapsedMinutes = Duration.between(actualDepTime, nowIst).toMinutes();

                    return elapsedMinutes >= -2 && elapsedMinutes <= DEPARTED_RETENTION_MINUTES;

                }

                ZonedDateTime depTime = resolveDepartureDateTime(t, nowIst);

                ZonedDateTime arrTime = resolveArrivalDateTime(t, nowIst);

                // Non-stopping train halted unusually (crossing/signal): bounded to 20m to
                // avoid stale ghosts

                if (t.passType() == StationPassType.PASS_THROUGH) {

                    ZonedDateTime refPass = arrTime != null ? arrTime
                            : (depTime != null ? depTime : resolvePassageDateTime(t, nowIst));

                    long elapsed = Duration.between(refPass, nowIst).toMinutes();

                    return elapsed >= -5 && elapsed <= PASS_THROUGH_DWELL_RETENTION_MINUTES;

                }

                // Continuing stopping train holding on platform: retain up to 2 hours while not
                // departed

                boolean hasScheduledDeparture = t.scheduledDeparture() != null && !t.scheduledDeparture().isBlank();

                if (hasScheduledDeparture || depTime != null) {

                    ZonedDateTime dwellRef = depTime != null ? depTime : arrTime;

                    if (dwellRef == null)
                        return false;

                    boolean withinArrSanity = arrTime == null || Duration.between(arrTime, nowIst).toMinutes() <= 180;

                    return !dwellRef.isBefore(nowIst.minusMinutes(STOPPING_DWELL_RETENTION_MINUTES)) && withinArrSanity;

                }

                // Terminating trains without departure: retain for 30 mins

                if (arrTime != null) {

                    long elapsed = Duration.between(arrTime, nowIst).toMinutes();

                    return elapsed >= -5 && elapsed <= TERMINATING_DWELL_RETENTION_MINUTES;

                }

                return false;

            }

            case UPCOMING: {

                ZonedDateTime passageTime = resolvePassageDateTime(t, nowIst);

                return !passageTime.isBefore(nowIst.minusMinutes(5)) && !passageTime.isAfter(windowEnd);

            }

            case STATUS_UNAVAILABLE: {

                ZonedDateTime passageTime = resolvePassageDateTime(t, nowIst);

                String disUpper = t.disruptionStatus() != null ? t.disruptionStatus().toUpperCase() : "";
                boolean isFullCancel = disUpper.contains("CANCEL") && !disUpper.contains("PARTIAL");
                long pastGraceMins = isFullCancel ? CANCELLED_BOARD_RETENTION_MINUTES : 2L;

                return !passageTime.isBefore(nowIst.minusMinutes(pastGraceMins)) && !passageTime.isAfter(windowEnd);

            }

            case SCHEDULED:

            case NOT_STARTED:

            case UNKNOWN:

            default: {

                ZonedDateTime passageTime = resolvePassageDateTime(t, nowIst);

                return !passageTime.isBefore(nowIst.minusMinutes(2)) && !passageTime.isAfter(windowEnd);

            }

        }

    }

    ZonedDateTime resolveDepartureDateTime(LiveStationBoardResponse.LiveStationBoardTrain t, ZonedDateTime refStart) {

        if (t == null)
            return null;

        String timeStr = t.expectedDeparture() != null && !t.expectedDeparture().isBlank() ? t.expectedDeparture() :

                t.scheduledDeparture() != null && !t.scheduledDeparture().isBlank() ? t.scheduledDeparture() : null;

        if (timeStr == null || timeStr.isBlank())
            return null;

        return parsePassageDateTime(timeStr, refStart);

    }

    ZonedDateTime resolveArrivalDateTime(LiveStationBoardResponse.LiveStationBoardTrain t, ZonedDateTime refStart) {

        if (t == null)
            return null;

        String timeStr = t.actualArrival() != null && !t.actualArrival().isBlank() ? t.actualArrival() :

                t.expectedArrival() != null && !t.expectedArrival().isBlank() ? t.expectedArrival() :

                        t.scheduledArrival() != null && !t.scheduledArrival().isBlank() ? t.scheduledArrival() : null;

        if (timeStr == null || timeStr.isBlank())
            return null;

        return parsePassageDateTime(timeStr, refStart);

    }

    ZonedDateTime parsePassageDateTime(String timeStr, ZonedDateTime refStart) {

        if (timeStr == null || timeStr.isBlank()) {

            return refStart.plusYears(1);

        }

        String clean = timeStr.trim();

        if (clean.contains("T")) {

            try {

                return ZonedDateTime.parse(clean).withZoneSameInstant(IST_ZONE);

            } catch (Exception e) {

                try {

                    return java.time.OffsetDateTime.parse(clean).atZoneSameInstant(IST_ZONE);

                } catch (Exception ex) {

                    try {

                        return java.time.LocalDateTime.parse(clean).atZone(IST_ZONE);

                    } catch (Exception exc) {

                        int tIdx = clean.indexOf('T');

                        if (clean.length() >= tIdx + 6) {

                            clean = clean.substring(tIdx + 1, tIdx + 6);

                        }

                    }

                }

            }

        }

        if (clean.length() > 5) {

            clean = clean.substring(0, 5);

        }

        try {

            LocalTime lt = LocalTime.parse(clean);

            LocalDate baseDate = refStart.toLocalDate();

            ZonedDateTime dtToday = ZonedDateTime.of(baseDate, lt, IST_ZONE);

            long diffToday = Duration.between(refStart, dtToday).toMinutes();

            if (diffToday < -180) {

                ZonedDateTime dtTomorrow = dtToday.plusDays(1);

                long diffTomorrow = Duration.between(refStart, dtTomorrow).toMinutes();

                if (Math.abs(diffTomorrow) < Math.abs(diffToday)) {

                    return dtTomorrow;

                }

            } else if (diffToday > 720) {

                ZonedDateTime dtYesterday = dtToday.minusDays(1);

                long diffYesterday = Duration.between(refStart, dtYesterday).toMinutes();

                if (Math.abs(diffYesterday) < Math.abs(diffToday)) {

                    return dtYesterday;

                }

            }

            return dtToday;

        } catch (Exception e) {

            return refStart.plusYears(1);

        }

    }

    private String formatDelayedIso(LocalTime sch, int delayMinutes, ZonedDateTime refStart) {

        if (sch == null)
            return null;

        LocalDate baseDate = refStart.toLocalDate();

        LocalDate bestDate = baseDate;

        long minDiff = Long.MAX_VALUE;

        for (int d = -2; d <= 1; d++) {

            LocalDate cand = baseDate.plusDays(d);

            ZonedDateTime dt = ZonedDateTime.of(cand, sch, IST_ZONE).plusMinutes(delayMinutes);

            long diff = Math.abs(Duration.between(refStart, dt).toMinutes());

            if (diff < minDiff) {

                minDiff = diff;

                bestDate = cand;

            }

        }

        ZonedDateTime bestDt = ZonedDateTime.of(bestDate, sch, IST_ZONE).plusMinutes(delayMinutes);

        return bestDt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

    }

    private int getMinutesFromZoned(LocalTime arr, LocalTime dep, ZonedDateTime refStart) {

        LocalTime t = arr != null ? arr : dep;

        if (t == null)
            return 1440;

        int diff = (int) Duration.between(refStart.toLocalTime(), t).toMinutes();

        return diff < 0 ? diff + 1440 : diff;

    }

    private int getLiveStatusPriority(com.example.railtracker.dto.StationTrainLiveStatus status) {

        if (status == null)
            return 4;

        switch (status) {

            case ARRIVED:

            case AT_STATION:
                return 1;

            case DEPARTED:
                return 2;

            case UPCOMING:

            case SCHEDULED:

            case NOT_STARTED:

            case STATUS_UNAVAILABLE:

            case UNKNOWN:
                return 3;

            default:
                return 4;

        }

    }

    private String getSortTime(LiveStationBoardResponse.LiveStationBoardTrain t) {

        String exp = t.expectedArrival() != null ? t.expectedArrival() : t.expectedDeparture();

        if (exp != null && !exp.trim().isEmpty()) {

            return exp;

        }

        String sch = t.scheduledArrival() != null ? t.scheduledArrival() : t.scheduledDeparture();

        return sch;

    }

    private StationBoardTrainDto ensureOriginDestHalts(StationBoardTrainDto t, String stationCode) {

        if (t == null)
            return null;

        boolean isOriginOrDest = stationCode != null && (

        stationCode.equalsIgnoreCase(t.sourceStation()) ||

                stationCode.equalsIgnoreCase(t.destinationStation())

        );

        if (isOriginOrDest && !t.isHalt()) {

            return new StationBoardTrainDto(

                    t.trainNumber(),

                    t.trainName(),

                    t.trainType(),

                    t.runningDays(),

                    t.sourceStation(),

                    t.destinationStation(),

                    t.scheduledArrival(),

                    t.scheduledDeparture(),

                    t.actualArrival(),

                    t.actualDeparture(),

                    t.delayMinutes(),

                    "STOPPING",

                    true,

                    t.currentStatus(),

                    t.arrivalDay()

            );

        }

        return t;

    }

    private Map<String, String> resolveStationNamesBatch(List<StationBoardTrainDto> trains) {

        if (trains == null || trains.isEmpty())
            return Map.of();

        Set<String> codes = new HashSet<>();

        for (StationBoardTrainDto t : trains) {

            if (t == null)
                continue;

            if (t.sourceStation() != null) {

                String cleanSrc = t.sourceStation().trim();

                if (cleanSrc.matches("^[A-Za-z0-9]{1,6}$"))
                    codes.add(cleanSrc.toUpperCase());

            }

            if (t.destinationStation() != null) {

                String cleanDst = t.destinationStation().trim();

                if (cleanDst.matches("^[A-Za-z0-9]{1,6}$"))
                    codes.add(cleanDst.toUpperCase());

            }

        }

        if (codes.isEmpty())
            return Map.of();

        Map<String, String> resolved = new HashMap<>();

        List<Station> found = stationRepository.findByStationCodeIn(codes);

        if (found != null) {

            for (Station st : found) {

                if (st != null && st.getStationCode() != null) {

                    String upper = st.getStationCode().trim().toUpperCase();

                    resolved.putIfAbsent(upper, formatStationDisplayName(st.getStationName(), st.getStationCode()));

                }

            }

        }

        return resolved;

    }

    private String resolveStationNameFromMap(String codeOrName, Map<String, String> stationNamesByCode) {

        if (codeOrName == null || codeOrName.isBlank()) {

            return codeOrName;

        }

        String clean = codeOrName.trim();

        if (clean.matches("^[A-Za-z0-9]{1,6}$")) {

            return stationNamesByCode.getOrDefault(clean.toUpperCase(), clean);

        }

        return clean;

    }

    private List<StationBoardTrainDto> enrichArrivalDays(List<StationBoardTrainDto> trains, String stationCode) {

        if (trains == null)
            return List.of();

        Map<String, String> stationNamesByCode = Map.of();

        try {

            stationNamesByCode = resolveStationNamesBatch(trains);

            final Map<String, String> nameMap = stationNamesByCode;

            List<TrainStation> savedStations = trainStationRepository.findByStationCodeWithDetails(stationCode);

            Map<String, Integer> arrivalDayMap = (savedStations != null && !savedStations.isEmpty())

                    ? savedStations.stream()
                            .filter(ts -> ts.getTrain() != null && ts.getTrain().getTrainNumber() != null
                                    && ts.getArrivalDay() != null)

                            .collect(Collectors.toMap(

                                    ts -> ts.getTrain().getTrainNumber().trim().toUpperCase(),

                                    ts -> ts.getArrivalDay(),

                                    (existing, replacement) -> existing

                            ))

                    : Map.of();

            Map<String, Integer> departureDayMap = (savedStations != null && !savedStations.isEmpty())

                    ? savedStations.stream()
                            .filter(ts -> ts.getTrain() != null && ts.getTrain().getTrainNumber() != null
                                    && ts.getDepartureDay() != null)

                            .collect(Collectors.toMap(

                                    ts -> ts.getTrain().getTrainNumber().trim().toUpperCase(),

                                    ts -> ts.getDepartureDay(),

                                    (existing, replacement) -> existing

                            ))

                    : Map.of();

            return trains.stream()

                    .map(t -> {

                        String tn = t.trainNumber() != null ? t.trainNumber().trim().toUpperCase() : "";

                        Integer dbArrivalDay = arrivalDayMap.get(tn);

                        Integer finalArrivalDay = (dbArrivalDay != null) ? dbArrivalDay : t.arrivalDay();

                        Integer dbDepDay = departureDayMap.get(tn);

                        Integer finalDepDay = (dbDepDay != null) ? dbDepDay
                                : (t.departureDay() != null ? t.departureDay() : finalArrivalDay);

                        return new StationBoardTrainDto(

                                t.trainNumber(),

                                t.trainName(),

                                t.trainType(),

                                t.runningDays(),

                                resolveStationNameFromMap(t.sourceStation(), nameMap),

                                resolveStationNameFromMap(t.destinationStation(), nameMap),

                                t.scheduledArrival(),

                                t.scheduledDeparture(),

                                t.actualArrival(),

                                t.actualDeparture(),

                                t.delayMinutes(),

                                t.stopType(),

                                t.isHalt(),

                                t.currentStatus(),

                                finalArrivalDay,

                                finalDepDay,

                                t.platform()

                    );

                    })

                    .collect(Collectors.toList());

        } catch (Exception e) {

            logger.warn("Failed to enrich arrival days from database for station: {}", stationCode, e);

            final Map<String, String> fallbackNameMap = stationNamesByCode;

            return trains.stream()

                    .map(t -> new StationBoardTrainDto(

                            t.trainNumber(),

                            t.trainName(),

                            t.trainType(),

                            t.runningDays(),

                            resolveStationNameFromMap(t.sourceStation(), fallbackNameMap),

                            resolveStationNameFromMap(t.destinationStation(), fallbackNameMap),

                            t.scheduledArrival(),

                            t.scheduledDeparture(),

                            t.actualArrival(),

                            t.actualDeparture(),

                            t.delayMinutes(),

                            t.stopType(),

                            t.isHalt(),

                            t.currentStatus(),

                            t.arrivalDay()

                    ))

                    .collect(Collectors.toList());

        }

    }

    private void saveStationTrainsIfMissing(List<StationBoardTrainDto> trains) {

        if (trains == null || trains.isEmpty())
            return;

        try {

            Set<String> numbers = trains.stream()

                    .map(StationBoardTrainDto::trainNumber)

                    .filter(n -> n != null && !n.isBlank())

                    .map(String::trim)

                    .collect(Collectors.toSet());

            if (numbers.isEmpty())
                return;

            Set<String> existingNumbers = trainRepository.findByTrainNumberIn(numbers).stream()

                    .map(t -> t.getTrainNumber().trim())

                    .collect(Collectors.toSet());

            List<Train> newTrains = new ArrayList<>();

            for (StationBoardTrainDto t : trains) {

                String num = t.trainNumber() != null ? t.trainNumber().trim() : null;

                if (num != null && !existingNumbers.contains(num)) {

                    existingNumbers.add(num);

                    String name = t.trainName() != null ? t.trainName().trim() : "Express";

                    String type = t.trainType() != null ? t.trainType().trim() : "Express";

                    String cat = determineCategory(name, type);

                    newTrains.add(new Train(

                            num,

                            name,

                            type,

                            cat,

                            t.sourceStation() != null ? t.sourceStation().trim() : "",

                            t.destinationStation() != null ? t.destinationStation().trim() : "",

                            null,

                            null,

                            t.runningDays() != null ? t.runningDays() : "Daily"

                    ));

                }

            }

            if (!newTrains.isEmpty()) {

                trainRepository.saveAll(newTrains);

                logger.debug("Bulk saved {} new scheduled trains", newTrains.size());

            }

        } catch (Exception e) {

            logger.debug("Bulk save of scheduled trains skipped: {}", e.getMessage());

        }

    }

    private void saveLiveTrainsIfMissing(List<LiveStationBoardResponse.LiveStationBoardTrain> trains) {

        if (trains == null || trains.isEmpty())
            return;

        try {

            Set<String> numbers = trains.stream()

                    .map(LiveStationBoardResponse.LiveStationBoardTrain::trainNumber)

                    .filter(n -> n != null && !n.isBlank())

                    .map(String::trim)

                    .collect(Collectors.toSet());

            if (numbers.isEmpty())
                return;

            Set<String> existingNumbers = trainRepository.findByTrainNumberIn(numbers).stream()

                    .map(t -> t.getTrainNumber().trim())

                    .collect(Collectors.toSet());

            List<Train> newTrains = new ArrayList<>();

            for (LiveStationBoardResponse.LiveStationBoardTrain t : trains) {

                String num = t.trainNumber() != null ? t.trainNumber().trim() : null;

                if (num != null && !existingNumbers.contains(num)) {

                    existingNumbers.add(num);

                    String name = t.trainName() != null ? t.trainName().trim() : "Express";

                    String type = t.trainType() != null ? t.trainType().trim() : "Express";

                    String cat = determineCategory(name, type);

                    String src = t.source() != null && t.source().name() != null ? t.source().name().trim()
                            : (t.source() != null ? t.source().code() : "");

                    String dest = t.destination() != null && t.destination().name() != null
                            ? t.destination().name().trim()
                            : (t.destination() != null ? t.destination().code() : "");

                    newTrains.add(new Train(

                            num,

                            name,

                            type,

                            cat,

                            src,

                            dest,

                            null,

                            null,

                            t.runningDays() != null ? t.runningDays() : "Daily"

                    ));

                }

            }

            if (!newTrains.isEmpty()) {

                trainRepository.saveAll(newTrains);

                logger.debug("Bulk saved {} new live board trains", newTrains.size());

            }

        } catch (Exception e) {

            logger.debug("Bulk save of live trains skipped: {}", e.getMessage());

        }

    }

    private void saveTrainIfMissing(StationBoardTrainDto t) {

        if (t == null || t.trainNumber() == null || t.trainNumber().isBlank())
            return;

        try {

            String num = t.trainNumber().trim();

            var existingOpt = trainRepository.findByTrainNumber(num);

            if (existingOpt.isEmpty()) {

                String name = t.trainName() != null ? t.trainName().trim() : "Express";

                String type = t.trainType() != null ? t.trainType().trim() : "Express";

                String cat = determineCategory(name, type);

                Train train = new Train(

                        num,

                        name,

                        type,

                        cat,

                        t.sourceStation() != null ? t.sourceStation().trim() : "",

                        t.destinationStation() != null ? t.destinationStation().trim() : "",

                        null,

                        null,

                        t.runningDays() != null ? t.runningDays() : "Daily"

                );

                trainRepository.save(train);

                logger.info("Auto-populated new train {} ({}) from station board into database", num, name);

            } else {

                Train train = existingOpt.get();

                boolean changed = false;

                if (t.trainName() != null && !t.trainName().isBlank()

                        && !t.trainName().trim().equalsIgnoreCase(train.getTrainName())) {

                    logger.info("Auto-updating train name for {} from station board: '{}' -> '{}'",

                            num, train.getTrainName(), t.trainName().trim());

                    train.setTrainName(t.trainName().trim());

                    changed = true;

                }

                if (t.trainType() != null && !t.trainType().isBlank()

                        && !t.trainType().trim().equalsIgnoreCase(train.getTrainType())) {

                    train.setTrainType(t.trainType().trim());

                    train.setCategory(determineCategory(train.getTrainName(), train.getTrainType()));

                    changed = true;

                }

                if (t.sourceStation() != null && !t.sourceStation().isBlank()

                        && !t.sourceStation().trim().equalsIgnoreCase(train.getSourceStation())) {

                    logger.info("Auto-updating source station for train {} from station board: '{}' -> '{}'",

                            num, train.getSourceStation(), t.sourceStation().trim());

                    train.setSourceStation(t.sourceStation().trim());

                    changed = true;

                }

                if (t.destinationStation() != null && !t.destinationStation().isBlank()

                        && !t.destinationStation().trim().equalsIgnoreCase(train.getDestinationStation())) {

                    logger.info("Auto-updating destination station for train {} from station board: '{}' -> '{}'",

                            num, train.getDestinationStation(), t.destinationStation().trim());

                    train.setDestinationStation(t.destinationStation().trim());

                    changed = true;

                }

                if (changed) {

                    trainRepository.save(train);

                }

            }

        } catch (Exception e) {

            logger.warn("Failed to auto-populate train {}: {}", t.trainNumber(), e.getMessage());

        }

    }

    private String resolveStationName(String codeOrName) {

        if (codeOrName == null || codeOrName.isBlank()) {

            return codeOrName;

        }

        String clean = codeOrName.trim();

        if (clean.matches("^[A-Za-z0-9]{1,6}$")) {

            return stationRepository.findByStationCode(clean.toUpperCase())

                    .map(s -> formatStationDisplayName(s.getStationName(), s.getStationCode()))

                    .orElse(clean);

        }

        return clean;

    }

    private String formatStationDisplayName(String rawName, String code) {

        if (rawName == null || rawName.isBlank())
            return code;

        String titleCased = toTitleCase(rawName.trim());

        if (titleCased.toUpperCase().endsWith("(" + code.toUpperCase() + ")")) {

            return titleCased;

        }

        return titleCased + " (" + code.toUpperCase() + ")";

    }

    private String toTitleCase(String text) {

        if (text == null || text.isBlank())
            return text;

        String[] words = text.split("\\s+");

        StringBuilder sb = new StringBuilder();

        for (int i = 0; i < words.length; i++) {

            String word = words[i];

            if (word.isEmpty())
                continue;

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

    private void saveTrainIfMissing(LiveStationBoardResponse.LiveStationBoardTrain t) {

        if (t == null || t.trainNumber() == null || t.trainNumber().isBlank())
            return;

        try {

            String num = t.trainNumber().trim();

            String src = t.source() != null && t.source().name() != null ? t.source().name().trim()
                    : (t.source() != null ? t.source().code() : "");

            String dest = t.destination() != null && t.destination().name() != null ? t.destination().name().trim()
                    : (t.destination() != null ? t.destination().code() : "");

            var existingOpt = trainRepository.findByTrainNumber(num);

            if (existingOpt.isEmpty()) {

                String name = t.trainName() != null ? t.trainName().trim() : "Express";

                String type = t.trainType() != null ? t.trainType().trim() : "Express";

                String cat = determineCategory(name, type);

                Train train = new Train(

                        num,

                        name,

                        type,

                        cat,

                        src,

                        dest,

                        null,

                        null,

                        t.runningDays() != null ? t.runningDays() : "Daily"

                );

                trainRepository.save(train);

                logger.info("Auto-populated new train {} ({}) from live station board into database", num, name);

            } else {

                Train train = existingOpt.get();

                boolean changed = false;

                if (!src.isBlank() && !src.equalsIgnoreCase(train.getSourceStation())) {

                    logger.info("Auto-updating source station for train {} from live board: '{}' -> '{}'",

                            num, train.getSourceStation(), src);

                    train.setSourceStation(src);

                    changed = true;

                }

                if (!dest.isBlank() && !dest.equalsIgnoreCase(train.getDestinationStation())) {

                    logger.info("Auto-updating destination station for train {} from live board: '{}' -> '{}'",

                            num, train.getDestinationStation(), dest);

                    train.setDestinationStation(dest);

                    changed = true;

                }

                if (changed) {

                    trainRepository.save(train);

                }

            }

        } catch (Exception e) {

            logger.warn("Failed to auto-populate train {}: {}", t.trainNumber(), e.getMessage());

        }

    }

    private String determineCategory(String trainName, String trainType) {

        String text = ((trainName != null ? trainName : "") + " " + (trainType != null ? trainType : "")).toUpperCase();

        if (text.contains("VANDE BHARAT"))
            return "VANDE_BHARAT";

        if (text.contains("RAJDHANI"))
            return "RAJDHANI";

        if (text.contains("SHATABDI"))
            return "SHATABDI";

        if (text.contains("DURONTO"))
            return "DURONTO";

        if (text.contains("GARIB RATH"))
            return "GARIB_RATH";

        if (text.contains("HUMSAFAR"))
            return "HUMSAFAR";

        if (text.contains("TEJAS"))
            return "TEJAS";

        if (text.contains("SUPERFAST") || text.contains("SF"))
            return "SUPERFAST";

        if (text.contains("PASSENGER"))
            return "PASSENGER";

        if (text.contains("MEMU") || text.contains("DEMU") || text.contains("EMU"))
            return "SUBURBAN";

        if (text.contains("MAIL"))
            return "MAIL";

        return "EXPRESS";

    }

    private List<StationBoardTrainDto> enrichStationBoardWithDbRakeTypes(List<StationBoardTrainDto> list) {
        if (list == null || list.isEmpty()) {
            return list;
        }
        try {
            Map<String, String> rakeByNum = new HashMap<>();
            if (trainRepository != null) {
                long nowMs = System.currentTimeMillis();
                Set<String> missingNums = new HashSet<>();
                for (StationBoardTrainDto t : list) {
                    if (t.trainNumber() == null || t.trainNumber().isBlank()) continue;
                    String num = t.trainNumber().trim();
                    CachedRakeType cached = rakeTypeCache.get(num);
                    if (cached != null && nowMs < cached.expiresAtMs()) {
                        if (!cached.value().isEmpty()) {
                            rakeByNum.put(num, cached.value());
                        }
                    } else {
                        missingNums.add(num);
                    }
                }
                if (!missingNums.isEmpty()) {
                    if (rakeTypeCache.size() > MAX_RAKE_TYPE_CACHE_ENTRIES) {
                        rakeTypeCache.entrySet().removeIf(e -> nowMs >= e.getValue().expiresAtMs());
                        if (rakeTypeCache.size() > MAX_RAKE_TYPE_CACHE_ENTRIES) {
                            rakeTypeCache.clear();
                        }
                    }
                    long expiresAt = nowMs + RAKE_TYPE_CACHE_TTL_MS;
                    List<com.example.railtracker.entity.Train> dbTrains = trainRepository.findByTrainNumberIn(missingNums);
                    Set<String> foundNums = new HashSet<>();
                    if (dbTrains != null) {
                        for (com.example.railtracker.entity.Train dbTrain : dbTrains) {
                            if (dbTrain == null || dbTrain.getTrainNumber() == null) continue;
                            String num = dbTrain.getTrainNumber().trim();
                            foundNums.add(num);
                            String rake = TrainCategoryHelper.resolveSavedRakeType(dbTrain);
                            if (rake != null && !rake.isBlank()) {
                                rakeByNum.put(num, rake);
                                rakeTypeCache.put(num, new CachedRakeType(rake, expiresAt));
                            } else {
                                rakeTypeCache.put(num, new CachedRakeType("", expiresAt));
                            }
                        }
                    }
                    for (String num : missingNums) {
                        if (!foundNums.contains(num)) {
                            rakeTypeCache.put(num, new CachedRakeType("", expiresAt));
                        }
                    }
                }
            }

            Map<String, List<TrainExceptionDTO>> disIdx = disruptionLookupHelper != null
                    ? disruptionLookupHelper.loadActiveIndex()
                    : Map.of();
            String todayIst = disruptionLookupHelper != null ? disruptionLookupHelper.todayIst() : null;

            return list.stream().map(t -> {
                String normNum = t.trainNumber() != null ? t.trainNumber().trim() : null;
                String rake = normNum != null ? rakeByNum.get(normNum) : null;
                DisruptionLookupHelper.ResolvedDisruption dis = null;
                if (normNum != null && !disIdx.isEmpty() && disruptionLookupHelper != null) {
                    Integer dayOffset = (t.departureDay() != null && t.departureDay() > 0)
                            ? t.departureDay()
                            : t.arrivalDay();
                    String expectedOrigin = DisruptionLookupHelper.computeOriginDate(todayIst, dayOffset);
                    dis = disruptionLookupHelper.resolveForStationTimetable(disIdx, normNum, expectedOrigin, todayIst);
                }
                String resolvedRake = rake != null ? rake
                        : (t.rakeType() != null ? t.rakeType()
                        : TrainCategoryHelper.inferGuaranteedBoardRakeType(t.trainName(), t.trainType()));
                String resolvedDisStatus = dis != null ? dis.status() : t.disruptionStatus();
                String resolvedDisMsg = dis != null ? dis.message() : t.disruptionMessage();
                String resolvedDisStartDate = dis != null ? dis.startDate() : t.disruptionStartDate();
                if (Objects.equals(resolvedRake, t.rakeType())
                        && Objects.equals(resolvedDisStatus, t.disruptionStatus())
                        && Objects.equals(resolvedDisMsg, t.disruptionMessage())
                        && Objects.equals(resolvedDisStartDate, t.disruptionStartDate())) {
                    return t;
                }
                return new StationBoardTrainDto(
                        t.trainNumber(), t.trainName(), t.trainType(), t.runningDays(),
                        t.sourceStation(), t.destinationStation(),
                        t.scheduledArrival(), t.scheduledDeparture(),
                        t.actualArrival(), t.actualDeparture(),
                        t.delayMinutes(), t.stopType(), t.isHalt(), t.currentStatus(),
                        t.arrivalDay(), t.departureDay(), t.platform(),
                        resolvedRake, resolvedDisStatus, resolvedDisMsg, resolvedDisStartDate);
            }).collect(Collectors.toList());
        } catch (Exception e) {
            logger.debug("Skipped DB rakeType/disruption enrichment for station board: {}", e.getMessage());
            return list;
        }
    }

    /**
     * Zero-quota overlay on 5-min `live-station` cache hits:
     * merges any fresher 2-min `train:live` cache entry (e.g. 67771 viewed after MCI board load)
     * so per-station propagated ETAs, delays, platforms, and departures update without extra API calls.
     */
    private LiveStationBoardResponse overlayWarmTrainLiveCache(LiveStationBoardResponse response, String stationCode) {
        if (response == null || response.trains() == null || response.trains().isEmpty()
                || cacheManager == null || stationCode == null || stationCode.isBlank()) {
            return response;
        }
        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);
        int windowHours = (response.window() != null && response.window().hours() != null && response.window().hours() > 0)
                ? response.window().hours()
                : 4;
        ZonedDateTime windowStart = nowIst;
        ZonedDateTime windowEnd = nowIst.plusHours(windowHours);
        if (response.window() != null) {
            try {
                if (response.window().fromDateTime() != null && !response.window().fromDateTime().isBlank()) {
                    windowStart = ZonedDateTime.parse(response.window().fromDateTime()).withZoneSameInstant(IST_ZONE);
                }
                if (response.window().toDateTime() != null && !response.window().toDateTime().isBlank()) {
                    windowEnd = ZonedDateTime.parse(response.window().toDateTime()).withZoneSameInstant(IST_ZONE);
                }
            } catch (Exception ignored) {
                windowStart = nowIst;
                windowEnd = nowIst.plusHours(windowHours);
            }
        }

        boolean anyChanged = false;
        List<LiveStationBoardResponse.LiveStationBoardTrain> overlaid = new ArrayList<>(response.trains().size());
        for (LiveStationBoardResponse.LiveStationBoardTrain t : response.trains()) {
            if (t == null || t.trainNumber() == null || t.trainNumber().isBlank()) {
                overlaid.add(t);
                continue;
            }
            boolean isFullCancel = t.liveStatus() == StationTrainLiveStatus.STATUS_UNAVAILABLE
                    && t.disruptionStatus() != null
                    && t.disruptionStatus().toUpperCase().contains("CANCEL")
                    && !t.disruptionStatus().toUpperCase().contains("PARTIAL");
            if (isFullCancel || t.liveStatus() == StationTrainLiveStatus.DEPARTED) {
                overlaid.add(t);
                continue;
            }

            LocalDate candDate = resolvePassageDateTime(t, windowStart).toLocalDate();
            LocalTime schedTime = parseLocalTime(
                    (t.scheduledArrival() != null && !t.scheduledArrival().isBlank())
                            ? t.scheduledArrival()
                            : t.scheduledDeparture()
            );
            TrainLiveStatusDto cachedLive = getCachedTrainLiveStatus(
                    t.trainNumber(), t.journeyDate(), stationCode, candDate, schedTime
            );
            if (cachedLive == null || Boolean.TRUE.equals(cachedLive.isCancelled())) {
                overlaid.add(t);
                continue;
            }

            LiveTelemetryState liveState = resolveFromLiveDto(
                    cachedLive, stationCode, t.passType(), t.liveStatus(),
                    t.delayMinutes(), t.actualArrival(), t.actualDeparture(),
                    t.expectedArrival(), t.expectedDeparture(), t.platform(), windowStart
            );
            StationTrainLiveStatus resolvedStatus = liveState.status();
            Integer delay = liveState.delay();
            String actArr = liveState.actArr();
            String actDep = liveState.actDep();
            String expArr = liveState.expArr();
            String expDep = liveState.expDep();
            String platform = liveState.platform();

            if (actDep != null && !actDep.isBlank()) {
                resolvedStatus = StationTrainLiveStatus.DEPARTED;
            }
            boolean delayUpdated = !java.util.Objects.equals(delay, t.delayMinutes()) && delay != null && delay != 0;
            LocalTime sArrTime = parseLocalTime(t.scheduledArrival());
            LocalTime eArrTime = parseLocalTime(expArr);
            if ((expArr == null || expArr.isBlank()
                    || expArr.equalsIgnoreCase(t.scheduledArrival())
                    || (sArrTime != null && sArrTime.equals(eArrTime))
                    || (delayUpdated && java.util.Objects.equals(expArr, t.expectedArrival())))) {
                if (actArr != null && !actArr.isBlank()) {
                    expArr = actArr;
                } else if (delay != null && delay != 0 && sArrTime != null) {
                    expArr = formatDelayedIso(sArrTime, delay, windowStart);
                }
            }
            LocalTime sDepTime = parseLocalTime(t.scheduledDeparture());
            LocalTime eDepTime = parseLocalTime(expDep);
            if ((expDep == null || expDep.isBlank()
                    || expDep.equalsIgnoreCase(t.scheduledDeparture())
                    || (sDepTime != null && sDepTime.equals(eDepTime))
                    || (delayUpdated && java.util.Objects.equals(expDep, t.expectedDeparture())))) {
                if (actDep != null && !actDep.isBlank() && resolvedStatus == StationTrainLiveStatus.DEPARTED) {
                    expDep = actDep;
                } else if (delay != null && delay != 0 && sDepTime != null) {
                    expDep = formatDelayedIso(sDepTime, delay, windowStart);
                }
            }

            boolean rowChanged = resolvedStatus != t.liveStatus()
                    || !java.util.Objects.equals(delay, t.delayMinutes())
                    || !java.util.Objects.equals(actArr, t.actualArrival())
                    || !java.util.Objects.equals(actDep, t.actualDeparture())
                    || !java.util.Objects.equals(expArr, t.expectedArrival())
                    || !java.util.Objects.equals(expDep, t.expectedDeparture())
                    || !java.util.Objects.equals(platform, t.platform());
            if (!rowChanged) {
                overlaid.add(t);
                continue;
            }
            anyChanged = true;
            LiveStationBoardResponse.LiveStationBoardTrain updated = new LiveStationBoardResponse.LiveStationBoardTrain(
                    t.trainNumber(), t.trainName(), t.trainType(), t.source(), t.destination(),
                    t.passType(), t.scheduledArrival(), t.scheduledDeparture(),
                    expArr, expDep, delay, platform, resolvedStatus, t.runningDays(),
                    actArr, actDep, t.journeyDate(), t.rakeType(),
                    t.disruptionStatus(), t.disruptionMessage()
            );
            if (shouldIncludeInLiveBoard(updated, windowStart, windowEnd)) {
                overlaid.add(updated);
            }
        }
        if (!anyChanged) {
            return response;
        }
        ZonedDateTime sortRef = windowStart;
        overlaid.sort((t1, t2) -> {
            int p1 = getLiveStatusPriority(t1.liveStatus());
            int p2 = getLiveStatusPriority(t2.liveStatus());
            if (p1 != p2) return Integer.compare(p1, p2);
            return resolvePassageDateTime(t1, sortRef).compareTo(resolvePassageDateTime(t2, sortRef));
        });
        return new LiveStationBoardResponse(response.station(), response.window(), overlaid);
    }

    private LiveStationBoardResponse enrichLiveBoardWithDbRakeTypes(LiveStationBoardResponse response) {
        if (response == null || response.trains() == null || response.trains().isEmpty()) {
            return response;
        }
        try {
            Map<String, String> rakeByNum = new HashMap<>();
            if (trainRepository != null) {
                Set<String> nums = new HashSet<>();
                for (LiveStationBoardResponse.LiveStationBoardTrain t : response.trains()) {
                    if (t.trainNumber() != null && !t.trainNumber().isBlank()) {
                        nums.add(t.trainNumber().trim());
                    }
                }
                if (!nums.isEmpty()) {
                    List<com.example.railtracker.entity.Train> dbTrains = trainRepository.findByTrainNumberIn(nums);
                    if (dbTrains != null) {
                        for (com.example.railtracker.entity.Train dbTrain : dbTrains) {
                            String rake = TrainCategoryHelper.resolveSavedRakeType(dbTrain);
                            if (rake != null && dbTrain.getTrainNumber() != null) {
                                rakeByNum.put(dbTrain.getTrainNumber().trim(), rake);
                            }
                        }
                    }
                }
            }

            Map<String, List<TrainExceptionDTO>> disIdx = disruptionLookupHelper != null
                    ? disruptionLookupHelper.loadActiveIndex()
                    : Map.of();

            ZonedDateTime sortRefNow = ZonedDateTime.now(IST_ZONE);
            List<LiveStationBoardResponse.LiveStationBoardTrain> enriched = response.trains().stream().map(t -> {
                String normNum = t.trainNumber() != null ? t.trainNumber().trim() : null;
                String rake = normNum != null ? rakeByNum.get(normNum) : null;
                DisruptionLookupHelper.ResolvedDisruption dis = null;
                if (normNum != null && !disIdx.isEmpty() && disruptionLookupHelper != null) {
                    dis = disruptionLookupHelper.resolve(disIdx, normNum, t.journeyDate(), false);
                }
                String resolvedRake = rake != null ? rake
                        : (t.rakeType() != null ? t.rakeType()
                        : TrainCategoryHelper.inferGuaranteedBoardRakeType(t.trainName(), t.trainType()));
                String resolvedDisStatus = dis != null ? dis.status() : t.disruptionStatus();
                String resolvedDisMsg = dis != null ? dis.message() : t.disruptionMessage();
                boolean isFullCancel = resolvedDisStatus != null
                        && resolvedDisStatus.toUpperCase().contains("CANCEL")
                        && !resolvedDisStatus.toUpperCase().contains("PARTIAL");

                StationTrainLiveStatus resolvedLiveStatus = isFullCancel ? StationTrainLiveStatus.STATUS_UNAVAILABLE : t.liveStatus();
                String resolvedExpArr = isFullCancel ? null : t.expectedArrival();
                String resolvedExpDep = isFullCancel ? null : t.expectedDeparture();
                String resolvedActArr = isFullCancel ? null : t.actualArrival();
                String resolvedActDep = isFullCancel ? null : t.actualDeparture();
                Integer resolvedDelay = isFullCancel ? null : t.delayMinutes();
                String resolvedPlatform = isFullCancel ? null : t.platform();

                if (Objects.equals(resolvedRake, t.rakeType())
                        && Objects.equals(resolvedDisStatus, t.disruptionStatus())
                        && Objects.equals(resolvedDisMsg, t.disruptionMessage())
                        && Objects.equals(resolvedLiveStatus, t.liveStatus())
                        && Objects.equals(resolvedExpArr, t.expectedArrival())
                        && Objects.equals(resolvedExpDep, t.expectedDeparture())
                        && Objects.equals(resolvedActArr, t.actualArrival())
                        && Objects.equals(resolvedActDep, t.actualDeparture())
                        && Objects.equals(resolvedDelay, t.delayMinutes())
                        && Objects.equals(resolvedPlatform, t.platform())) {
                    return t;
                }
                return new LiveStationBoardResponse.LiveStationBoardTrain(
                        t.trainNumber(), t.trainName(), t.trainType(), t.source(), t.destination(),
                        t.passType(), t.scheduledArrival(), t.scheduledDeparture(),
                        resolvedExpArr, resolvedExpDep, resolvedDelay,
                        resolvedPlatform, resolvedLiveStatus, t.runningDays(),
                        resolvedActArr, resolvedActDep, t.journeyDate(),
                        resolvedRake, resolvedDisStatus, resolvedDisMsg);
            }).sorted((t1, t2) -> {
                int p1 = getLiveStatusPriority(t1.liveStatus());
                int p2 = getLiveStatusPriority(t2.liveStatus());
                if (p1 != p2) {
                    return Integer.compare(p1, p2);
                }
                return resolvePassageDateTime(t1, sortRefNow).compareTo(resolvePassageDateTime(t2, sortRefNow));
            }).collect(Collectors.toList());

            return new LiveStationBoardResponse(response.station(), response.window(), enriched);
        } catch (Exception e) {
            logger.debug("Skipped DB rakeType/disruption enrichment for live station board: {}", e.getMessage());
            return response;
        }
    }

    private StationDto mapToDto(Station station) {

        return new StationDto(

                station.getStationCode(),

                station.getStationName(),

                station.getCity() != null ? station.getCity() : station.getDistrict(),

                station.getState(),

                station.getLatitude(),

                station.getLongitude(),

                station.getActive(),

                station.getSerialNumber(),

                station.getOldCategory(),

                station.getNewCategory(),

                station.getDivision(),

                station.getZone(),

                station.getDistrict()

        );

    }

}
