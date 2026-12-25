package com.example.railtracker.ai;

import com.example.railtracker.dto.*;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainItemDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainsResponseDto;
import com.example.railtracker.service.JourneyService;
import com.example.railtracker.service.StationService;
import com.example.railtracker.service.SuburbanTrainService;
import com.example.railtracker.service.TrainCorridorService;
import com.example.railtracker.service.TrainDisruptionService;
import com.example.railtracker.service.TrainService;
import com.example.railtracker.util.StationPlatformCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Executes RailAI tool calls by delegating to existing backend services.
 * Formats clocks as 12-hour AM/PM and durations/delays as Xh Ym so Gemini stays consistent with the UI.
 */
@Component
public class RailAiToolExecutor implements GeminiClient.ToolExecutorCallback {

    private static final Logger logger = LoggerFactory.getLogger(RailAiToolExecutor.class);
    private static final DateTimeFormatter TIME_12H_FMT = DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH);

    private final TrainService trainService;
    private final StationService stationService;
    private final JourneyService journeyService;
    private final TrainDisruptionService disruptionService;
    private final TrainCorridorService corridorService;
    private final SuburbanTrainService suburbanTrainService;

    public RailAiToolExecutor(TrainService trainService, StationService stationService, JourneyService journeyService) {
        this(trainService, stationService, journeyService, null, null, null);
    }

    @Autowired
    public RailAiToolExecutor(
            TrainService trainService,
            StationService stationService,
            JourneyService journeyService,
            @Autowired(required = false) TrainDisruptionService disruptionService,
            @Autowired(required = false) TrainCorridorService corridorService,
            @Autowired(required = false) SuburbanTrainService suburbanTrainService) {
        this.trainService = trainService;
        this.stationService = stationService;
        this.journeyService = journeyService;
        this.disruptionService = disruptionService;
        this.corridorService = corridorService;
        this.suburbanTrainService = suburbanTrainService;
    }

    @Override
    public Map<String, Object> execute(String functionName, Map<String, Object> args) {
        logger.info("Executing RailAI tool: {} with args: {}", functionName, args);

        try {
            return switch (functionName) {
                case "get_train_live_status" -> executeGetTrainLiveStatus(args);
                case "get_train_route" -> executeGetTrainRoute(args);
                case "get_station_board" -> executeGetStationBoard(args);
                case "get_trains_between_stations" -> executeGetTrainsBetweenStations(args);
                case "search_trains" -> executeSearchTrains(args);
                case "search_stations" -> executeSearchStations(args);
                case "get_live_station_board" -> executeGetLiveStationBoard(args);
                case "get_train_disruptions" -> executeGetTrainDisruptions(args);
                case "get_corridor_and_crossings" -> executeGetCorridorAndCrossings(args);
                case "get_coach_composition" -> executeGetCoachComposition(args);
                case "get_train_delay_report" -> executeGetTrainDelayReport(args);
                case "get_train_fare" -> executeGetTrainFare(args);
                case "get_local_and_memu_trains" -> executeGetLocalAndMemuTrains(args);
                case "get_station_platform_info" -> executeGetStationPlatformInfo(args);
                default -> Map.of("error", "Unknown tool: " + functionName);
            };
        } catch (Exception e) {
            logger.error("Tool execution failed for {}: {}", functionName, e.getMessage(), e);
            return Map.of("error", "Failed to execute " + functionName + ": " + e.getMessage());
        }
    }

    // ==================== Tool Implementations ====================

    private Map<String, Object> executeGetTrainLiveStatus(Map<String, Object> args) {
        String trainNumber = getStringArg(args, "train_number");
        String journeyDate = getOptionalStringArg(args, "journey_date");
        TrainLiveStatusDto status = (journeyDate != null && !journeyDate.isBlank())
                ? trainService.getTrainLiveStatus(trainNumber, journeyDate)
                : trainService.getTrainLiveStatus(trainNumber);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("train_number", status.trainNumber());
        result.put("train_name", status.trainName());
        if (status.startDate() != null) result.put("rake_start_date", status.startDate());
        boolean isSpecial = isSpecialTrain(status.trainNumber(), status.trainName(), null);
        result.put("is_special_train", isSpecial);
        if (isSpecial) {
            result.put("train_priority", "LOW (Special Train)");
            result.put("priority_explanation", "This is an Indian Railways Special train (starts with 0 or marked Special). Special trains have very low operational track priority compared to regular scheduled express/superfast/Rajdhani trains. Rail traffic controllers frequently hold special trains in loop lines to allow regular scheduled trains to pass/overtake, which causes delays to accumulate gradually along the route.");
        }
        result.put("run_status", status.runStatus());
        result.put("delay_minutes", status.delayMinutes());
        result.put("delay_formatted", formatDelayHours(status.delayMinutes()));
        result.put("current_station_code", status.currentStationCode());
        result.put("current_station_name", status.currentStationName());
        result.put("next_station_code", status.nextStationCode());
        result.put("next_station_name", status.nextStationName());
        if (status.platform() != null) result.put("platform", status.platform());
        result.put("latitude", status.latitude());
        result.put("longitude", status.longitude());
        result.put("speed_kmph", status.speed());
        result.put("route_progress_percent", status.routeProgress());
        result.put("last_location_info", status.lastLocationInfo());
        result.put("is_cancelled", Boolean.TRUE.equals(status.isCancelled()));
        result.put("is_diverted", Boolean.TRUE.equals(status.isDiverted()));
        result.put("is_rescheduled", Boolean.TRUE.equals(status.isRescheduled()));
        if (status.disruptionMessage() != null && !status.disruptionMessage().isBlank()) {
            result.put("disruption_message", status.disruptionMessage());
        }
        if (status.skippedStations() != null && !status.skippedStations().isEmpty()) {
            result.put("skipped_stations", status.skippedStations());
        }
        result.put("last_updated_at", status.lastUpdatedAt() != null ? status.lastUpdatedAt().toString() : null);

        if (status.stations() != null && !status.stations().isEmpty()) {
            List<Map<String, Object>> stationProgress = new ArrayList<>();
            int total = status.stations().size();
            for (int i = 0; i < total; i++) {
                var st = status.stations().get(i);
                boolean isFirst = (i == 0);
                boolean isLast = (i == total - 1);
                boolean hasDelay = (st.delayMinutes() != null && st.delayMinutes() != 0);
                boolean isDepartedOrArrived = "DEPARTED".equals(st.status()) || "ARRIVED".equals(st.status()) || "AT_STATION".equals(st.status());
                boolean isSkipped = "SKIPPED".equalsIgnoreCase(st.status());
                if (isFirst || isLast || hasDelay || isDepartedOrArrived || isSkipped) {
                    Map<String, Object> stMap = new LinkedHashMap<>();
                    stMap.put("station", st.stationCode() + " - " + st.stationName());
                    stMap.put("seq", st.sequenceNumber());
                    if (st.scheduledArrival() != null) stMap.put("sched_arr", formatTimeString12h(st.scheduledArrival()));
                    if (st.actualArrival() != null) stMap.put("actual_arr", formatTimeString12h(st.actualArrival()));
                    else if (st.expectedArrival() != null) stMap.put("exp_arr", formatTimeString12h(st.expectedArrival()));
                    if (st.scheduledDeparture() != null) stMap.put("sched_dep", formatTimeString12h(st.scheduledDeparture()));
                    if (st.actualDeparture() != null) stMap.put("actual_dep", formatTimeString12h(st.actualDeparture()));
                    if (st.platform() != null && !st.platform().isBlank() && !"null".equalsIgnoreCase(st.platform())) {
                        stMap.put("platform", st.platform());
                    }
                    if (st.delayMinutes() != null) {
                        stMap.put("delay", formatDelayHours(st.delayMinutes()));
                    }
                    stMap.put("status", st.status());
                    stationProgress.add(stMap);
                }
            }
            result.put("station_count", total);
            result.put("key_stations", stationProgress);
        }

        return result;
    }

    private Map<String, Object> executeGetTrainRoute(Map<String, Object> args) {
        String trainNumber = getStringArg(args, "train_number");
        TrainRouteDto route = trainService.getTrainRoute(trainNumber);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("train_number", route.trainNumber());
        result.put("train_name", route.trainName());
        result.put("train_type", route.trainType());
        boolean isSpecial = isSpecialTrain(route.trainNumber(), route.trainName(), route.trainType());
        result.put("is_special_train", isSpecial);
        if (isSpecial) {
            result.put("train_priority", "LOW (Special Train)");
            result.put("priority_note", "Special train with lower operational track priority compared to regular scheduled trains.");
        }
        result.put("source_station", route.sourceStation());
        result.put("destination_station", route.destinationStation());
        result.put("total_distance_km", route.distance());
        result.put("total_duration", formatDurationHours(route.duration()));
        result.put("running_days", route.runningDays());
        result.put("total_stops", route.stations() != null ? route.stations().size() : 0);

        if (route.stations() != null) {
            List<Map<String, Object>> stations = new ArrayList<>();
            for (RouteStationDto st : route.stations()) {
                if (st.isHalt() == null || st.isHalt()) {
                    Map<String, Object> stMap = new LinkedHashMap<>();
                    stMap.put("station", st.stationCode() + " - " + st.stationName());
                    stMap.put("seq", st.sequenceNumber());
                    stMap.put("arr", formatTime(st.arrivalTime()));
                    stMap.put("dep", formatTime(st.departureTime()));
                    if (st.haltMinutes() != null && st.haltMinutes() > 0) stMap.put("halt", formatDurationHours(st.haltMinutes()));
                    if (st.distance() != null) stMap.put("dist_km", st.distance());
                    stations.add(stMap);
                }
            }
            result.put("stopping_stations", stations);
        }

        return result;
    }

    private Map<String, Object> executeGetStationBoard(Map<String, Object> args) {
        String stationCode = getStringArg(args, "station_code").toUpperCase(Locale.ROOT);
        String type = getStringArgOrDefault(args, "type", "all");

        List<StationBoardTrainDto> trains = stationService.getStationTrains(stationCode, type);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("station_code", stationCode);
        result.put("filter_type", type);
        result.put("total_trains", trains.size());

        List<Map<String, Object>> trainList = new ArrayList<>();
        for (StationBoardTrainDto t : trains.subList(0, Math.min(40, trains.size()))) {
            Map<String, Object> tMap = new LinkedHashMap<>();
            tMap.put("train_number", t.trainNumber());
            tMap.put("train_name", t.trainName());
            tMap.put("train_type", t.trainType());
            tMap.put("source", t.sourceStation());
            tMap.put("destination", t.destinationStation());
            tMap.put("scheduled_arrival", formatTime(t.scheduledArrival()));
            tMap.put("scheduled_departure", formatTime(t.scheduledDeparture()));
            tMap.put("delay", formatDelayHours(t.delayMinutes()));
            if (t.platform() != null) tMap.put("platform", t.platform());
            if (t.disruptionStatus() != null) tMap.put("disruption_status", t.disruptionStatus());
            if (t.disruptionStartDate() != null) tMap.put("disruption_start_date", t.disruptionStartDate());
            if (t.disruptionMessage() != null) tMap.put("disruption_message", t.disruptionMessage());
            tMap.put("current_status", t.currentStatus());
            trainList.add(tMap);
        }
        result.put("trains", trainList);

        return result;
    }

    private Map<String, Object> executeGetLiveStationBoard(Map<String, Object> args) {
        String stationCode = getStringArg(args, "station_code").toUpperCase(Locale.ROOT);
        int hoursAhead = getIntArgOrDefault(args, "hours_ahead", 4);
        String type = getStringArgOrDefault(args, "type", "all");

        List<StationBoardTrainDto> trains = stationService.getStationLiveBoard(stationCode, hoursAhead, type);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("station_code", stationCode);
        result.put("hours_ahead", hoursAhead);
        result.put("filter_type", type);
        result.put("total_trains", trains.size());

        List<Map<String, Object>> trainList = new ArrayList<>();
        for (StationBoardTrainDto t : trains.subList(0, Math.min(40, trains.size()))) {
            Map<String, Object> tMap = new LinkedHashMap<>();
            tMap.put("train_number", t.trainNumber());
            tMap.put("train_name", t.trainName());
            tMap.put("source", t.sourceStation());
            tMap.put("destination", t.destinationStation());
            tMap.put("scheduled_arrival", formatTime(t.scheduledArrival()));
            tMap.put("actual_arrival", formatTime(t.actualArrival()));
            tMap.put("scheduled_departure", formatTime(t.scheduledDeparture()));
            tMap.put("actual_departure", formatTime(t.actualDeparture()));
            tMap.put("delay", formatDelayHours(t.delayMinutes()));
            if (t.platform() != null) tMap.put("platform", t.platform());
            if (t.disruptionStatus() != null) tMap.put("disruption_status", t.disruptionStatus());
            if (t.disruptionMessage() != null) tMap.put("disruption_message", t.disruptionMessage());
            tMap.put("current_status", t.currentStatus());
            trainList.add(tMap);
        }
        result.put("trains", trainList);

        return result;
    }

    private Map<String, Object> executeGetTrainsBetweenStations(Map<String, Object> args) {
        String from = getStringArg(args, "from_station").toUpperCase(Locale.ROOT);
        String to = getStringArg(args, "to_station").toUpperCase(Locale.ROOT);

        List<JourneyOptionDto> options = journeyService.planJourney(from, to, null);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("from_station", from);
        result.put("to_station", to);
        result.put("total_options", options.size());

        List<Map<String, Object>> trainList = new ArrayList<>();
        for (JourneyOptionDto opt : options.subList(0, Math.min(30, options.size()))) {
            Map<String, Object> tMap = new LinkedHashMap<>();
            tMap.put("is_direct", opt.direct());
            tMap.put("train_number", opt.firstTrainNumber());
            tMap.put("train_name", opt.firstTrainName());
            tMap.put("origin_station", opt.originStationCode());
            tMap.put("destination_station", opt.destinationStationCode());
            tMap.put("departure_time", formatTime(opt.originDepartureTime()));
            tMap.put("arrival_time", formatTime(opt.destinationArrivalTime()));
            tMap.put("total_duration", formatDurationHours(opt.totalDurationMinutes()));
            tMap.put("running_days", opt.firstTrainRunDays());
            if (opt.firstTrainDisruptionStatus() != null) {
                tMap.put("disruption_status", opt.firstTrainDisruptionStatus());
                tMap.put("disruption_message", opt.firstTrainDisruptionMessage());
            }
            if (!opt.direct() && opt.secondTrainNumber() != null) {
                tMap.put("second_train_number", opt.secondTrainNumber());
                tMap.put("second_train_name", opt.secondTrainName());
                tMap.put("transfer_station", opt.transferStationCode());
                tMap.put("layover", formatDurationHours(opt.layoverMinutes()));
                if (opt.secondTrainDisruptionStatus() != null) {
                    tMap.put("second_disruption_status", opt.secondTrainDisruptionStatus());
                }
            }
            trainList.add(tMap);
        }
        result.put("trains", trainList);

        return result;
    }

    private Map<String, Object> executeSearchTrains(Map<String, Object> args) {
        String query = getStringArg(args, "query");
        List<TrainDto> trains = trainService.searchTrains(query);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", query);
        result.put("total_results", trains.size());

        List<Map<String, Object>> trainList = new ArrayList<>();
        for (TrainDto t : trains.subList(0, Math.min(25, trains.size()))) {
            Map<String, Object> tMap = new LinkedHashMap<>();
            tMap.put("train_number", t.trainNumber());
            tMap.put("train_name", t.trainName());
            tMap.put("train_type", t.trainType());
            tMap.put("source", t.sourceStation());
            tMap.put("destination", t.destinationStation());
            tMap.put("running_days", t.runningDays());
            trainList.add(tMap);
        }
        result.put("trains", trainList);

        return result;
    }

    private Map<String, Object> executeSearchStations(Map<String, Object> args) {
        String query = getStringArg(args, "query");
        List<StationDto> stations = stationService.searchStations(query);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("query", query);
        result.put("total_results", stations.size());

        List<Map<String, Object>> stationList = new ArrayList<>();
        for (StationDto s : stations.subList(0, Math.min(25, stations.size()))) {
            Map<String, Object> sMap = new LinkedHashMap<>();
            sMap.put("station_code", s.stationCode());
            sMap.put("station_name", s.stationName());
            sMap.put("city", s.city());
            sMap.put("state", s.state());
            sMap.put("zone", s.zone());
            Integer verifiedPf = StationPlatformCatalog.getVerifiedPlatformCount(s.stationCode());
            if (verifiedPf != null) sMap.put("verified_platforms", verifiedPf);
            stationList.add(sMap);
        }
        result.put("stations", stationList);

        return result;
    }

    private Map<String, Object> executeGetTrainDisruptions(Map<String, Object> args) {
        if (disruptionService == null) {
            return Map.of("error", "Disruption service is unavailable.");
        }
        String trainNumber = getOptionalStringArg(args, "train_number");
        String type = getStringArgOrDefault(args, "type", "ALL");
        String date = getOptionalStringArg(args, "date");

        Map<String, Object> result = new LinkedHashMap<>();
        if (trainNumber != null && !trainNumber.isBlank()) {
            Optional<TrainExceptionDTO> found = disruptionService.findDisruptionForTrainOnDate(trainNumber, date);
            result.put("train_number", trainNumber);
            result.put("date", date != null ? date : "today");
            if (found.isEmpty()) {
                result.put("disrupted", false);
                result.put("message", "No recorded disruption found for this train on the requested date.");
                return result;
            }
            TrainExceptionDTO dto = found.get();
            result.put("disrupted", true);
            result.put("record", mapException(dto));
            return result;
        }

        TrainExceptionSummaryDTO summary = disruptionService.getExceptionsSummary();
        if (summary != null) {
            result.put("summary", Map.of(
                    "total", summary.total(),
                    "cancelled", summary.cancelled(),
                    "partially_cancelled", summary.partiallyCancelled(),
                    "diverted", summary.diverted(),
                    "rescheduled", summary.rescheduled()
            ));
        }

        List<TrainExceptionDTO> list = disruptionService.getExceptions(type, date, false);
        result.put("filter_type", type);
        result.put("date", date != null ? date : "active_today");
        result.put("matching_count", list.size());
        List<Map<String, Object>> items = new ArrayList<>();
        for (TrainExceptionDTO dto : list.subList(0, Math.min(25, list.size()))) {
            items.add(mapException(dto));
        }
        result.put("disruptions", items);
        return result;
    }

    private Map<String, Object> mapException(TrainExceptionDTO dto) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("train_number", dto.trainNumber());
        m.put("train_name", dto.trainName());
        m.put("primary_type", dto.primaryType());
        m.put("status", dto.status());
        m.put("start_date", dto.startDate());
        m.put("source", dto.sourceStationCode());
        m.put("destination", dto.destinationStationCode());
        m.put("message", dto.message());
        if (dto.skippedStations() != null && !dto.skippedStations().isEmpty()) {
            m.put("skipped_stations", dto.skippedStations());
        }
        return m;
    }

    private Map<String, Object> executeGetCorridorAndCrossings(Map<String, Object> args) {
        if (corridorService == null) {
            return Map.of("error", "Corridor & Crossings service is unavailable.");
        }
        String trainNumber = getStringArg(args, "train_number");
        String centerStation = getOptionalStringArg(args, "center_station");
        String journeyDate = getOptionalStringArg(args, "journey_date");

        TrainCorridorDto corridor = corridorService.getTrainCorridor(trainNumber, centerStation, 4, journeyDate);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("train_number", corridor.trainNumber());
        result.put("train_name", corridor.trainName());
        result.put("current_station", corridor.currentStationCode() + " - " + corridor.currentStationName());
        if (corridor.focalHubCode() != null) {
            result.put("focal_hub", corridor.focalHubCode() + " - " + corridor.focalHubName());
        }
        result.put("hub_cache_hit", corridor.hubCacheHit());

        List<Map<String, Object>> trains = new ArrayList<>();
        for (TrainCorridorDto.CorridorTrainDto tr : corridor.trains()) {
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("train_number", tr.trainNumber());
            tm.put("train_name", tr.trainName());
            tm.put("relation", tr.relation());
            tm.put("location", tr.locationLabel());
            tm.put("status", tr.status());
            tm.put("delay", formatDelayHours(tr.delayMinutes()));
            if (tr.platform() != null) tm.put("platform", tr.platform());
            if (tr.timeLabel() != null) tm.put("time", formatTimeString12h(tr.timeLabel()));
            tm.put("source", tr.dataSource());
            trains.add(tm);
        }
        result.put("corridor_trains", trains);

        List<Map<String, Object>> stations = new ArrayList<>();
        for (TrainCorridorDto.CorridorStationDto st : corridor.stations()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("station", st.stationCode() + " - " + st.stationName());
            sm.put("platform_count", st.platformCount());
            sm.put("platform_source", st.platformSource());
            if (st.assignedPlatformForCurrent() != null) sm.put("assigned_pf", st.assignedPlatformForCurrent());
            stations.add(sm);
        }
        result.put("stations", stations);

        List<Map<String, Object>> segments = new ArrayList<>();
        if (corridor.segments() != null) {
            for (TrainCorridorDto.CorridorSegmentDto seg : corridor.segments()) {
                segments.add(Map.of(
                        "from", seg.fromCode(),
                        "to", seg.toCode(),
                        "tracks", seg.trackCount(),
                        "source", seg.trackSource()
                ));
            }
        }
        result.put("track_segments", segments);
        return result;
    }

    private Map<String, Object> executeGetCoachComposition(Map<String, Object> args) {
        String trainNumber = getStringArg(args, "train_number");
        String stationCode = getOptionalStringArg(args, "station_code");
        CoachCompositionDto dto = (stationCode != null && !stationCode.isBlank())
                ? trainService.getTrainCoachesAtStation(trainNumber, stationCode.toUpperCase(Locale.ROOT), false)
                : trainService.getTrainCoaches(trainNumber, false);

        if (dto == null) {
            return Map.of("available", false, "message", "Coach composition is not available for train " + trainNumber);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("train_number", dto.trainNumber());
        result.put("train_name", dto.trainName());
        result.put("rake_type", dto.rakeType() != null ? dto.rakeType() : "Unknown");
        result.put("rake_type_inferred", dto.rakeTypeInferred());
        result.put("total_coaches", dto.totalCoaches());
        result.put("coach_position", dto.coachPosition());
        result.put("summary", dto.summary());
        if (dto.stationCode() != null) result.put("station_code", dto.stationCode());
        if (dto.platform() != null) result.put("platform", dto.platform());
        if (dto.reversal() != null) result.put("reversal_at_station", dto.reversal());
        result.put("source", dto.source());
        if (dto.coaches() != null && !dto.coaches().isEmpty()) {
            List<Map<String, Object>> coaches = new ArrayList<>();
            for (CoachCompositionDto.CoachItemDto c : dto.coaches().subList(0, Math.min(30, dto.coaches().size()))) {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("pos", c.position());
                cm.put("code", c.code());
                cm.put("class", c.classType());
                if (c.totalBerths() != null) cm.put("berths", c.totalBerths());
                coaches.add(cm);
            }
            result.put("coaches", coaches);
        }
        return result;
    }

    private Map<String, Object> executeGetTrainDelayReport(Map<String, Object> args) {
        String trainNumber = getStringArg(args, "train_number");
        TrainDelayReportDTO report = trainService.getTrainDelayReport(trainNumber);
        if (report == null) {
            return Map.of("available", false, "message", "Historical delay report is not available for train " + trainNumber);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("train_number", report.trainNumber());
        result.put("train_name", report.trainName());
        result.put("punctuality_grade", report.punctualityGrade());
        result.put("on_time_percentage", report.ontimePercentage());
        result.put("avg_arrival_delay", formatDelayHours(report.avgArrivalDelayMinutes()));
        result.put("avg_departure_delay", formatDelayHours(report.avgDepartureDelayMinutes()));
        result.put("total_runs_sampled", report.totalRunsSampled());
        result.put("max_arrival_delay", formatDelayHours(report.maxArrivalDelayMinutes()));
        result.put("worst_station", report.maxDelayStationCode() != null
                ? report.maxDelayStationCode() + " - " + report.maxDelayStationName() : null);
        result.put("remarks", report.remarks());
        if (report.stationDelays() != null && !report.stationDelays().isEmpty()) {
            List<TrainDelayReportDTO.StationDelayDTO> sorted = new ArrayList<>(report.stationDelays());
            sorted.sort(Comparator.comparingInt(s -> -(s.averageArrivalDelayMinutes() != null ? s.averageArrivalDelayMinutes() : 0)));
            List<Map<String, Object>> topDelayed = new ArrayList<>();
            for (TrainDelayReportDTO.StationDelayDTO sd : sorted.subList(0, Math.min(8, sorted.size()))) {
                topDelayed.add(Map.of(
                        "station", sd.stationCode() + " - " + sd.stationName(),
                        "avg_arr_delay", formatDelayHours(sd.averageArrivalDelayMinutes()),
                        "on_time_pct", sd.onTimePercentage() != null ? sd.onTimePercentage() : 0.0
                ));
            }
            result.put("most_delayed_stops", topDelayed);
        }
        return result;
    }

    private Map<String, Object> executeGetTrainFare(Map<String, Object> args) {
        String trainNumber = getStringArg(args, "train_number");
        String source = getStringArg(args, "source").toUpperCase(Locale.ROOT);
        String destination = getStringArg(args, "destination").toUpperCase(Locale.ROOT);
        TrainFareDTO fare = trainService.getTrainFare(trainNumber, source, destination);
        if (fare == null || fare.classFares() == null || fare.classFares().isEmpty()) {
            return Map.of("available", false, "message", "Official fare data is currently unavailable for " + trainNumber + " (" + source + " to " + destination + "). Do not guess fares.");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("available", true);
        result.put("train_number", fare.trainNumber());
        result.put("train_name", fare.trainName());
        result.put("source", fare.sourceStation());
        result.put("destination", fare.destinationStation());
        result.put("distance_km", fare.distanceKm());
        result.put("class_fares", fare.classFares());
        return result;
    }

    private Map<String, Object> executeGetLocalAndMemuTrains(Map<String, Object> args) {
        if (suburbanTrainService == null) {
            return Map.of("error", "Suburban / Local train service is unavailable.");
        }
        String city = getOptionalStringArg(args, "city");
        String stationCode = getOptionalStringArg(args, "station_code");
        String query = getOptionalStringArg(args, "query");

        SuburbanTrainsResponseDto resp = (stationCode != null && !stationCode.isBlank())
                ? suburbanTrainService.getLocalTrainsForAnyStation(stationCode.toUpperCase(Locale.ROOT), query, 25)
                : suburbanTrainService.getLocalTrains(city != null && !city.isBlank() ? city : "Hyderabad", query, 25);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scope", resp.city());
        result.put("network", resp.networkName());
        result.put("total_count", resp.totalCount());
        List<Map<String, Object>> trains = new ArrayList<>();
        if (resp.trains() != null) {
            for (SuburbanTrainItemDto tr : resp.trains().subList(0, Math.min(25, resp.trains().size()))) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("train_number", tr.trainNumber());
                tm.put("train_name", tr.trainName());
                tm.put("line", tr.lineTag());
                tm.put("source", tr.sourceStation());
                tm.put("destination", tr.destinationStation());
                if (tr.scheduledTime() != null) tm.put("time", formatTimeString12h(tr.scheduledTime()));
                if (tr.disruptionStatus() != null) {
                    tm.put("disruption_status", tr.disruptionStatus());
                    tm.put("disruption_message", tr.disruptionMessage());
                }
                trains.add(tm);
            }
        }
        result.put("trains", trains);
        return result;
    }

    private Map<String, Object> executeGetStationPlatformInfo(Map<String, Object> args) {
        String code = getStringArg(args, "station_code").toUpperCase(Locale.ROOT);
        Integer verified = StationPlatformCatalog.getVerifiedPlatformCount(code);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("station_code", code);
        if (verified != null) {
            result.put("verified", true);
            result.put("platform_count", verified);
            result.put("source", "Wikipedia-verified StationPlatformCatalog");
        } else {
            result.put("verified", false);
            result.put("platform_count", null);
            result.put("source", "AUTO (unlisted — expands dynamically only from real observed PF assignments)");
        }
        return result;
    }

    // ==================== Utility Methods ====================

    private String getStringArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val == null) {
            throw new IllegalArgumentException("Missing required argument: " + key);
        }
        return val.toString().trim();
    }

    private String getOptionalStringArg(Map<String, Object> args, String key) {
        Object val = args.get(key);
        if (val == null) return null;
        String s = val.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private String getStringArgOrDefault(Map<String, Object> args, String key, String defaultVal) {
        Object val = args.get(key);
        return val != null ? val.toString().trim() : defaultVal;
    }

    private int getIntArgOrDefault(Map<String, Object> args, String key, int defaultVal) {
        Object val = args.get(key);
        if (val == null) return defaultVal;
        if (val instanceof Number) return ((Number) val).intValue();
        try {
            return Integer.parseInt(val.toString().trim());
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private String formatTime(LocalTime time) {
        return time != null ? time.format(TIME_12H_FMT) : null;
    }

    private String formatTimeString12h(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim();
        if (clean.toUpperCase(Locale.ROOT).contains("AM") || clean.toUpperCase(Locale.ROOT).contains("PM")) {
            return clean;
        }
        try {
            String hhmm = clean.length() >= 5 ? clean.substring(0, 5) : clean;
            if (hhmm.matches("\\d{1,2}:\\d{2}")) {
                String[] parts = hhmm.split(":");
                LocalTime t = LocalTime.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                return t.format(TIME_12H_FMT);
            }
        } catch (Exception ignored) {
        }
        return clean;
    }

    public static String formatDelayHours(Integer mins) {
        if (mins == null || mins == 0) return "On Time";
        int abs = Math.abs(mins);
        String span = (abs / 60) + "h " + (abs % 60) + "m";
        return mins < 0 ? span + " early" : span + " late";
    }

    public static String formatDurationHours(Integer mins) {
        if (mins == null || mins <= 0) return "0h 0m";
        return (mins / 60) + "h " + (mins % 60) + "m";
    }

    public static boolean isSpecialTrain(String trainNumber, String trainName, String trainType) {
        if (trainNumber != null && !trainNumber.isBlank()) {
            String num = trainNumber.trim();
            if (num.startsWith("0")) {
                return true;
            }
        }
        if (trainName != null && !trainName.isBlank()) {
            String upper = trainName.toUpperCase(Locale.ROOT);
            if (upper.contains("SPECIAL") || upper.contains(" SPL") || upper.contains("SPL ") || upper.contains("TOD") || upper.contains("SUVIDHA") || upper.contains("CLONE")) {
                return true;
            }
        }
        if (trainType != null && !trainType.isBlank()) {
            String upper = trainType.toUpperCase(Locale.ROOT);
            if (upper.contains("SPECIAL") || upper.contains("SPL")) {
                return true;
            }
        }
        return false;
    }
}
