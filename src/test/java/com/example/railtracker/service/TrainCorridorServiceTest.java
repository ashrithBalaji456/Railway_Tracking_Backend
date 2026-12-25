package com.example.railtracker.service;

import com.example.railtracker.dto.*;
import com.example.railtracker.dto.TrainCorridorDto.CorridorStationDto;
import com.example.railtracker.dto.TrainCorridorDto.CorridorTrainDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.repository.TrainStationRepository;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TrainCorridorServiceTest {

    private static Station mkStation(String code, String name, String category) {
        Station s = new Station(code, name, name, "TS", 17.4, 78.6);
        s.setNewCategory(category);
        return s;
    }

    private static Train mkTrain(String num, String name, String type, String runningDays) {
        Train t = new Train();
        t.setTrainNumber(num);
        t.setTrainName(name);
        t.setTrainType(type);
        t.setRunningDays(runningDays);
        return t;
    }

    private static TrainStation mkTs(Train train, Station station, int seq, LocalTime arr, LocalTime dep) {
        TrainStation ts = new TrainStation();
        ts.setTrain(train);
        ts.setStation(station);
        ts.setSequenceNumber(seq);
        ts.setArrivalTime(arr);
        ts.setDepartureTime(dep);
        ts.setArrivalDay(1);
        ts.setDepartureDay(1);
        ts.setIsHalt(true);
        return ts;
    }

    @Test
    void detectsAheadBehindCrossingUsesWarmCacheAndAutoExpandsPlatforms() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        // Corridor: MLY -> CHZ (verified 9 PF) -> GT (unlisted, expands to 4 PF from live board!) -> BN -> PGDP
        List<RouteStationDto> ownRouteStops = List.of(
                new RouteStationDto("MLY", "Moula Ali", 1, LocalTime.of(19, 0), LocalTime.of(19, 2), 1, 1, 2, "STOPPING", true, 17.4, 78.5, 0.0, 60.0),
                new RouteStationDto("CHZ", "Charlapalli", 2, LocalTime.of(19, 8), LocalTime.of(19, 10), 1, 1, 2, "STOPPING", true, 17.43, 78.60, 6.0, 60.0),
                new RouteStationDto("GT", "Ghatkesar", 3, LocalTime.of(19, 18), LocalTime.of(19, 20), 1, 1, 2, "STOPPING", true, 17.45, 78.68, 18.0, 60.0),
                new RouteStationDto("BN", "Bibinagar", 4, LocalTime.of(19, 30), LocalTime.of(19, 32), 1, 1, 2, "STOPPING", true, 17.47, 78.79, 32.0, 60.0),
                new RouteStationDto("PGDP", "Pagidipalli", 5, LocalTime.of(19, 42), LocalTime.of(19, 44), 1, 1, 2, "STOPPING", true, 17.50, 78.85, 42.0, 60.0)
        );
        when(trainService.getTrainRoute("12760")).thenReturn(new TrainRouteDto(
                "12760", "Charminar SF Express", "SUPERFAST", "HYB", "MAS", 790, 840, "DAILY", null, ownRouteStops
        ));

        TrainLiveStatusDto ownLive = new TrainLiveStatusDto(
                "12760", "Charminar SF Express", "AT_STATION", "GT", "Ghatkesar", "BN", "Bibinagar", 0,
                17.45, 78.68, 0.0, 0.0, 0.5, "At Ghatkesar", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("CHZ", "Charlapalli", 2, "19:08", "19:10", "19:08", "19:10", 0, "DEPARTED", true, "3"),
                        new TrainLiveStatusDto.StationStatusDto("GT", "Ghatkesar", 3, "19:18", "19:20", "19:18", null, 0, "AT_STATION", true, "4")
                )
        );
        // Warm 12760 AND ahead train 12764 inside train:live (0 extra live API calls!)
        cacheManager.getCache("train:live").put("12760_current", ownLive);
        cacheManager.getCache("train:live").put("12764_current", new TrainLiveStatusDto(
                "12764", "Padmavathi SF Express", "RUNNING", "BN", "Bibinagar", "PGDP", "Pagidipalli", -7,
                17.47, 78.79, 80.0, 0.0, 0.7, "Departed Bibinagar", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("GT", "Ghatkesar", 3, "19:00", "19:02", "18:55", "18:57", -5, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("BN", "Bibinagar", 4, "19:15", "19:17", "19:08", "19:10", -7, "DEPARTED", true, "2")
                )
        ));

        Station sMly = mkStation("MLY", "Moula Ali", "NSG5");
        Station sChz = mkStation("CHZ", "Charlapalli", "NSG2");
        Station sGt = mkStation("GT", "Ghatkesar", "NSG5");
        Station sBn = mkStation("BN", "Bibinagar", "NSG5");
        Station sPgdp = mkStation("PGDP", "Pagidipalli", "NSG6");

        Train t12764 = mkTrain("12764", "Padmavathi SF Express", "SUPERFAST", "DAILY");
        Train t17012 = mkTrain("17012", "Sirpur Kaghaznagar Express", "MAIL/EXPRESS", "DAILY");
        Train t12862 = mkTrain("12862", "Mahbubnagar - Visakhapatnam SF", "SUPERFAST", "DAILY");
        Train t12773 = mkTrain("12773", "Shalimar - Secunderabad SF", "SUPERFAST", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                // 12764 same dir (ahead, warm cache)
                mkTs(t12764, sGt, 3, LocalTime.of(19, 0), LocalTime.of(19, 2)),
                mkTs(t12764, sBn, 4, LocalTime.of(19, 15), LocalTime.of(19, 17)),
                // 17012 opposite dir (CHZ seq 10 -> MLY seq 11, so GT->CHZ->MLY reverse!)
                mkTs(t17012, sBn, 1, LocalTime.of(19, 25), LocalTime.of(19, 27)),
                mkTs(t17012, sChz, 2, LocalTime.of(19, 40), LocalTime.of(19, 42)),
                // 12862 same dir (behind, schedule est near MLY)
                mkTs(t12862, sMly, 1, LocalTime.of(19, 10), LocalTime.of(19, 12)),
                mkTs(t12862, sChz, 2, LocalTime.of(19, 22), LocalTime.of(19, 24)),
                // 12773 opposite dir (already crossed behind at MLY)
                mkTs(t12773, sChz, 1, LocalTime.of(18, 55), LocalTime.of(18, 57)),
                mkTs(t12773, sMly, 2, LocalTime.of(19, 15), LocalTime.of(19, 17))
        ));

        // Focal hub should be CHZ (NSG2); returns live row for 17012 with PF 6
        when(stationService.getStationLiveBoard(eq("CHZ"), eq(2), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("17012", "Sirpur Kaghaznagar Express", "MAIL/EXPRESS", "DAILY",
                        "SKZR", "SC", LocalTime.of(19, 18), LocalTime.of(19, 20),
                        LocalTime.of(20, 18), null, 60, "STOPPING", true,
                        "AT_STATION", 1, 1, "6", "ICF")
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager);
        LocalDate today = LocalDate.of(2026, 12, 25);
        LocalTime now = LocalTime.of(19, 18);

        TrainCorridorDto dto = svc.getTrainCorridor("12760", null, 4, null, today, now);
        assertEquals("GT", dto.currentStationCode());
        assertEquals("CHZ", dto.focalHubCode());
        assertFalse(dto.hubCacheHit());

        Map<String, CorridorStationDto> byCode = new java.util.HashMap<>();
        dto.stations().forEach(s -> byCode.put(s.stationCode(), s));
        assertEquals(9, byCode.get("CHZ").platformCount());
        assertEquals("VERIFIED", byCode.get("CHZ").platformSource());
        assertEquals(4, byCode.get("GT").platformCount());
        assertEquals("EXPANDED", byCode.get("GT").platformSource());
        assertEquals(2, byCode.get("BN").platformCount());
        assertEquals("AUTO", byCode.get("BN").platformSource());

        Map<String, CorridorTrainDto> trainsByNum = new java.util.HashMap<>();
        dto.trains().forEach(t -> trainsByNum.put(t.trainNumber(), t));

        assertEquals("CURRENT", trainsByNum.get("12760").relation());
        assertEquals("AHEAD", trainsByNum.get("12764").relation());
        assertEquals("LIVE_CACHE", trainsByNum.get("12764").dataSource());
        assertEquals(-7, trainsByNum.get("12764").delayMinutes());
        assertEquals("HUB_LIVE", trainsByNum.get("17012").dataSource());
        assertEquals(-1, trainsByNum.get("17012").directionSign());
        assertEquals("BEHIND", trainsByNum.get("12862").relation());
        assertEquals("SCHEDULE_EST", trainsByNum.get("12862").dataSource());
        assertEquals("CROSSED", trainsByNum.get("12773").relation());

        // Second call within 5 min reuses focal hub board cache (still exactly 1 call!)
        TrainCorridorDto dto2 = svc.getTrainCorridor("12760", null, 4, null, today, now);
        assertTrue(dto2.hubCacheHit());
        verify(stationService, times(1)).getStationLiveBoard(eq("CHZ"), eq(2), eq("ALL"));
        verify(trainService, times(0)).getTrainLiveStatus(anyString());
    }

    @Test
    void skipsCancelledAndAlreadyExitedCachedTrainsAndUsesElapsedDepartureProgress() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("A", "Alpha", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 2, "STOPPING", true, 17.0, 78.0, 0.0, 60.0),
                new RouteStationDto("B", "Beta", 2, LocalTime.of(10, 20), LocalTime.of(10, 22), 1, 1, 2, "STOPPING", true, 17.1, 78.1, 20.0, 60.0),
                new RouteStationDto("C", "Gamma", 3, LocalTime.of(10, 42), LocalTime.of(10, 44), 1, 1, 2, "STOPPING", true, 17.2, 78.2, 40.0, 60.0)
        );
        when(trainService.getTrainRoute("11111")).thenReturn(new TrainRouteDto(
                "11111", "Test Exp", "EXPRESS", "A", "Z", 100, 120, "DAILY", null, stops
        ));

        // Own train departed B at 10:22, due C at 10:42, now is 10:32 -> ~50% between B(1) and C(2) => ~1.5
        cacheManager.getCache("train:live").put("11111_current", new TrainLiveStatusDto(
                "11111", "Test Exp", "RUNNING", "B", "Beta", "C", "Gamma", 0,
                17.1, 78.1, 60.0, 0.0, 0.5, "Departed Beta", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("B", "Beta", 2, "10:20", "10:22", "10:20", "10:22", 0, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("C", "Gamma", 3, "10:42", "10:44", null, null, 0, "UPCOMING", true, "2")
                )
        ));

        // Train 22222 already exited window (current at D, outside A..C) -> must NOT stick at C
        cacheManager.getCache("train:live").put("22222_current", new TrainLiveStatusDto(
                "22222", "Exited Exp", "EXPRESS", "D", "Delta", "E", "Epsilon", 0,
                17.3, 78.3, 80.0, 0.0, 0.8, "At Delta", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("C", "Gamma", 3, "09:40", "09:42", "09:40", "09:42", 0, "DEPARTED", true, "5"),
                        new TrainLiveStatusDto.StationStatusDto("D", "Delta", 4, "10:15", "10:17", "10:15", null, 0, "AT_STATION", true, "1")
                )
        ));

        // Train 33333 is CANCELLED in cache -> must NOT appear
        cacheManager.getCache("train:live").put("33333_current", new TrainLiveStatusDto(
                "33333", "Cancelled Exp", "EXPRESS", "B", "Beta", "C", "Gamma", 0,
                17.1, 78.1, 0.0, 0.0, 0.0, "Cancelled", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("B", "Beta", 2, "10:25", "10:27", null, null, 0, "CANCELLED", true, "3")),
                true, false, false, "Train Cancelled", List.of()
        ));

        Station sA = mkStation("A", "Alpha", "NSG5");
        Station sB = mkStation("B", "Beta", "NSG3");
        Station sC = mkStation("C", "Gamma", "NSG5");
        Train t22222 = mkTrain("22222", "Exited Exp", "EXPRESS", "DAILY");
        Train t33333 = mkTrain("33333", "Cancelled Exp", "EXPRESS", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t22222, sB, 2, LocalTime.of(9, 20), LocalTime.of(9, 22)),
                mkTs(t22222, sC, 3, LocalTime.of(9, 40), LocalTime.of(9, 42)),
                mkTs(t33333, sB, 2, LocalTime.of(10, 25), LocalTime.of(10, 27)),
                mkTs(t33333, sC, 3, LocalTime.of(10, 45), LocalTime.of(10, 47))
        ));
        when(stationService.getStationLiveBoard(eq("B"), eq(2), eq("ALL"))).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager);
        TrainCorridorDto dto = svc.getTrainCorridor("11111", null, 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(10, 32));

        // C auto-expanded to 5 PF from warm cache 22222 (0 extra API calls!)
        CorridorStationDto stC = dto.stations().stream().filter(s -> s.stationCode().equals("C")).findFirst().orElseThrow();
        assertEquals(5, stC.platformCount());
        assertEquals("EXPANDED", stC.platformSource());

        // Own train progressed ~50% between B(1) and C(2)
        CorridorTrainDto own = dto.trains().stream().filter(t -> t.trainNumber().equals("11111")).findFirst().orElseThrow();
        assertEquals(1.5, own.corridorPos(), 0.05);

        // Exited train 22222 and cancelled train 33333 are both absent
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("22222")));
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("33333")));
    }

    @Test
    void resolvesHubLiveDirectionGeoVectorOriginatingAndMmtsBadge() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        // Corridor travels SOUTH -> NORTH (lat 17.35 -> 17.45)
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("HYB", "Hyderabad", 1, LocalTime.of(18, 0), LocalTime.of(18, 2), 1, 1, 2, "STOPPING", true, 17.39, 78.47, 0.0, 60.0),
                new RouteStationDto("KQD", "Khairatabad", 2, LocalTime.of(18, 10), LocalTime.of(18, 11), 1, 1, 1, "STOPPING", true, 17.41, 78.46, 3.0, 60.0),
                new RouteStationDto("SC", "Secunderabad", 3, LocalTime.of(18, 20), LocalTime.of(18, 25), 1, 1, 5, "STOPPING", true, 17.44, 78.50, 10.0, 60.0)
        );
        when(trainService.getTrainRoute("12760")).thenReturn(new TrainRouteDto(
                "12760", "Charminar SF", "Superfast Express", "HYB", "TBM", 790, 800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12760_current", new TrainLiveStatusDto(
                "12760", "Charminar SF", "RUNNING", "KQD", "Khairatabad", "SC", "Secunderabad", 0,
                17.41, 78.46, 40.0, 3.0, 7.0, "At Khairatabad", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("KQD", "Khairatabad", 2, "18:10", "18:11", "18:10", null, 0, "AT_STATION", true, "1"))
        ));

        Station sSc = mkStation("SC", "Secunderabad", "NSG1");
        sSc.setLatitude(17.44);
        sSc.setLongitude(78.50);
        Station sNorth = mkStation("KZJ", "Kazipet", "NSG2");
        sNorth.setLatitude(17.98);
        sNorth.setLongitude(79.51);
        Station sSouth = mkStation("KCG", "Kacheguda", "NSG2");
        sSouth.setLatitude(17.38);
        sSouth.setLongitude(78.50);

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(mkTrain("47218", "Secunderabad - Falaknuma MMTS", "Suburban", "DAILY"), sSc, 1, LocalTime.of(18, 30), LocalTime.of(18, 35))
        ));
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of(sSc, sNorth, sSouth));

        // 1) MMTS train originating at SC -> badge "MMTS", pinned AT SC (pos 2.0), "Starting at SECUNDERABAD"
        // 2) Opposite-direction train heading NORTH -> SOUTH (KZJ -> KCG) -> geo vector dot < 0 => CROSSING (-1)
        when(stationService.getStationLiveBoard(eq("SC"), eq(2), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("47218", "Secunderabad - Falaknuma MMTS", "Suburban", "DAILY", "SC", "KCG",
                        LocalTime.of(18, 30), LocalTime.of(18, 35), null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "2", "TRAINSET"),
                new StationBoardTrainDto("17012", "Kazipet - Kacheguda Exp", "Mail/Express", "DAILY", "KZJ", "KCG",
                        LocalTime.of(18, 40), LocalTime.of(18, 45), null, null, 10, "STOPPING", true, "UPCOMING", 1, 1, "4", "ICF")
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12760", "KQD", 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(18, 12));

        CorridorTrainDto mmts = dto.trains().stream().filter(t -> t.trainNumber().equals("47218")).findFirst().orElseThrow();
        assertEquals("MMTS", mmts.categoryBadge());
        assertEquals(2.0, mmts.corridorPos(), 0.01);
        assertTrue(mmts.locationLabel().startsWith("Starting at "));

        CorridorTrainDto opp = dto.trains().stream().filter(t -> t.trainNumber().equals("17012")).findFirst().orElseThrow();
        assertEquals(-1, opp.directionSign());
        assertEquals("CROSSING", opp.relation());
        assertFalse(opp.locationLabel().contains("KHAIRATABAD"), "Unconfirmed adjacent stop must not be invented");

        // Verify Suburban fallback badge
        assertEquals("SUB", TrainCorridorService.toCategoryBadge("Suburban", "City Local"));
    }
}
