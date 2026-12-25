package com.example.railtracker.ai;

import com.example.railtracker.dto.*;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainItemDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainsResponseDto;
import com.example.railtracker.service.*;
import com.example.railtracker.service.impl.RailAiServiceImpl;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RailAiToolExecutorTest {

    @Test
    void registryDeclaresAll14Tools() {
        RailAiToolRegistry registry = new RailAiToolRegistry();
        List<Map<String, Object>> tools = registry.getToolDefinitions();
        assertEquals(14, tools.size());
        List<String> names = tools.stream().map(t -> String.valueOf(t.get("name"))).toList();
        assertTrue(names.containsAll(List.of(
                "get_train_live_status",
                "get_train_route",
                "get_station_board",
                "get_trains_between_stations",
                "search_trains",
                "search_stations",
                "get_live_station_board",
                "get_train_disruptions",
                "get_corridor_and_crossings",
                "get_coach_composition",
                "get_train_delay_report",
                "get_train_fare",
                "get_local_and_memu_trains",
                "get_station_platform_info"
        )));
    }

    @Test
    void executorHandlesAllNewToolsAndFormats12hAndXhYm() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        JourneyService journeyService = mock(JourneyService.class);
        TrainDisruptionService disruptionService = mock(TrainDisruptionService.class);
        TrainCorridorService corridorService = mock(TrainCorridorService.class);
        SuburbanTrainService suburbanService = mock(SuburbanTrainService.class);

        TrainLiveStatusDto.StationStatusDto st = new TrainLiveStatusDto.StationStatusDto(
                "KZJ", "Kazipet Jn", 1, "22:50", "22:55", "00:15", null, 85, "AT_STATION", true, "3", null, null, false);
        TrainLiveStatusDto live = new TrainLiveStatusDto(
                "17035", "Balharshah Express", "AT_STATION", "KZJ", "Kazipet Jn", "OPL", "Uppal",
                85, 17.97, 79.51, 0.0, 0.0, 20.0, "At Kazipet Jn", LocalDateTime.of(2026, 12, 26, 0, 15),
                List.of(st), false, false, false, "Partially cancelled beyond BPQ", List.of("SKZR"), "2026-12-25");
        when(trainService.getTrainLiveStatus("17035", "2026-12-25")).thenReturn(live);

        TrainExceptionDTO ex = new TrainExceptionDTO(
                "17035", "Balharshah Express", "Express", "2026-12-26", "KZJ", "Kazipet Jn",
                "BPQ", "Balharshah", "CANCELLED", "CANCELLED", "Train is Cancelled", List.of(), null);
        when(disruptionService.findDisruptionForTrainOnDate("17035", "2026-12-26")).thenReturn(Optional.of(ex));

        TrainCorridorDto corridor = new TrainCorridorDto(
                "12760", "Charminar SF", "SUF", "GT", "Ghatkesar", "SC", "Secunderabad Jn", true, 0L,
                List.of(new TrainCorridorDto.CorridorStationDto("SC", "Secunderabad Jn", "NSG1", 1, 0.0, true, false, 10, "VERIFIED", 10, "06:00", "06:05", null)),
                List.of(new TrainCorridorDto.CorridorTrainDto("12764", "Padmavathi SF", "SUF", "SUF", "AHEAD", 1, 1.0, "BG", "ALER", "At BHONGIR", "AT_STATION", 15, "2", "19:30", "HUB_LIVE")),
                List.of(new TrainCorridorDto.CorridorSegmentDto("SC", "MLY", 4, "OSM"))
        );
        when(corridorService.getTrainCorridor("12760", "GT", 4, "2026-12-25")).thenReturn(corridor);

        CoachCompositionDto coach = new CoachCompositionDto(
                "12760", "Charminar SF", "LHB", false, 22, "ENG-EOG-A1-B1-S1-EOG",
                Map.of("3A", 1, "SL", 1), List.of(), "SC", "Secunderabad Jn", "10", false, Instant.now(), "database");
        when(trainService.getTrainCoachesAtStation("12760", "SC", false)).thenReturn(coach);

        TrainDelayReportDTO report = new TrainDelayReportDTO(
                "12760", "Charminar SF", 45, 40, 72.0, 30, "B", "Moderate delays", 130, "WL", "Warangal", List.of());
        when(trainService.getTrainDelayReport("12760")).thenReturn(report);

        when(trainService.getTrainFare("12760", "SC", "MAS")).thenReturn(null);

        SuburbanTrainsResponseDto localResp = new SuburbanTrainsResponseDto(
                "Hyderabad", "Hyderabad MMTS", 1, 1, true, 0L,
                List.of(new SuburbanTrainItemDto("47188", "Falaknuma MMTS", "Hyderabad", "MMTS", "LPI", "FM", "18:30", true, null, null)));
        when(suburbanService.getLocalTrains("Hyderabad", null, 25)).thenReturn(localResp);

        RailAiToolExecutor executor = new RailAiToolExecutor(
                trainService, stationService, journeyService, disruptionService, corridorService, suburbanService);

        Map<String, Object> liveRes = executor.execute("get_train_live_status", Map.of("train_number", "17035", "journey_date", "2026-12-25"));
        assertEquals("1h 25m late", liveRes.get("delay_formatted"));
        assertEquals("3", liveRes.get("platform"));
        assertEquals("Partially cancelled beyond BPQ", liveRes.get("disruption_message"));

        Map<String, Object> disruptRes = executor.execute("get_train_disruptions", Map.of("train_number", "17035", "date", "2026-12-26"));
        assertEquals(true, disruptRes.get("disrupted"));

        Map<String, Object> corrRes = executor.execute("get_corridor_and_crossings", Map.of("train_number", "12760", "center_station", "GT", "journey_date", "2026-12-25"));
        assertEquals("SC - Secunderabad Jn", corrRes.get("focal_hub"));
        assertEquals(1, ((List<?>) corrRes.get("corridor_trains")).size());

        Map<String, Object> coachRes = executor.execute("get_coach_composition", Map.of("train_number", "12760", "station_code", "SC"));
        assertEquals("LHB", coachRes.get("rake_type"));
        assertEquals("10", coachRes.get("platform"));

        Map<String, Object> delayRes = executor.execute("get_train_delay_report", Map.of("train_number", "12760"));
        assertEquals("0h 45m late", delayRes.get("avg_arrival_delay"));
        assertEquals("2h 10m late", delayRes.get("max_arrival_delay"));

        Map<String, Object> fareRes = executor.execute("get_train_fare", Map.of("train_number", "12760", "source", "SC", "destination", "MAS"));
        assertEquals(false, fareRes.get("available"));

        Map<String, Object> localRes = executor.execute("get_local_and_memu_trains", Map.of("city", "Hyderabad"));
        assertEquals(1, ((List<?>) localRes.get("trains")).size());

        Map<String, Object> verifiedPf = executor.execute("get_station_platform_info", Map.of("station_code", "SC"));
        assertEquals(true, verifiedPf.get("verified"));
        assertEquals(10, verifiedPf.get("platform_count"));

        Map<String, Object> unlistedPf = executor.execute("get_station_platform_info", Map.of("station_code", "ZZZZ"));
        assertEquals(false, unlistedPf.get("verified"));
        assertNull(unlistedPf.get("platform_count"));

        // Verify fallback formatting uses Xh Ym + platform + disruption message
        GeminiClient gemini = mock(GeminiClient.class);
        when(gemini.isConfigured()).thenReturn(false);
        RailAiServiceImpl svc = new RailAiServiceImpl(trainService, gemini, new RailAiToolRegistry(), executor);
        RailAiResponse fallback = svc.getAiResponse("guest", new RailAiRequest("delay status?", "17035", null, "2026-12-25"));
        assertTrue(fallback.response().contains("1h 25m late"));
        assertTrue(fallback.response().contains("PF 3"));
        assertTrue(fallback.response().contains("Partially cancelled beyond BPQ"));

        // Verify informal/Tenglish/typo fallback matching
        RailAiResponse tenglish = svc.getAiResponse("guest", new RailAiRequest("17035 eppudu vastundi dely ah?", "17035", null, "2026-12-25"));
        assertTrue(tenglish.response().contains("1h 25m late"));
        RailAiResponse hinglishCancel = svc.getAiResponse("guest", new RailAiRequest("kal train radd hai kya", null));
        assertTrue(hinglishCancel.response().contains("/disruptions"));
    }
}
