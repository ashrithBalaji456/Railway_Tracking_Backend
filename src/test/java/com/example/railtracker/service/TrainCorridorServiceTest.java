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

    @Test
    void prioritizesOnCorridorTrainsChecksYesterdayCacheGuardsDelayedHubRowAndClampsAheadEta() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        // Corridor: MLY(0) -> LGD(1) -> SC(2) -> JET(3)
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("MLY", "Maula Ali", 1, LocalTime.of(17, 10), LocalTime.of(17, 11), 1, 1, 1, "PASS_THROUGH", false, 17.46, 78.56, 0.0, 60.0),
                new RouteStationDto("LGD", "Lallaguda", 2, LocalTime.of(17, 15), LocalTime.of(17, 16), 1, 1, 1, "PASS_THROUGH", false, 17.45, 78.53, 3.0, 60.0),
                new RouteStationDto("SC", "Secunderabad", 3, LocalTime.of(17, 25), LocalTime.of(17, 35), 1, 1, 10, "STOPPING", true, 17.44, 78.50, 6.0, 60.0),
                new RouteStationDto("JET", "James St", 4, LocalTime.of(17, 40), LocalTime.of(17, 41), 1, 1, 1, "PASS_THROUGH", false, 17.44, 78.48, 8.0, 60.0)
        );
        when(trainService.getTrainRoute("22692")).thenReturn(new TrainRouteDto(
                "22692", "Rajdhani", "Rajdhani", "NZM", "SBC", 2375, 2000, "DAILY", null, stops
        ));

        // Own train 22692 is stored under YESTERDAY's origin date (2026-12-24), at SC departing 18:59
        // while upstream prediction for JET is earlier (18:50) -> must clamp JET >= 19:00!
        cacheManager.getCache("train:live").put("22692_2026-12-24", new TrainLiveStatusDto(
                "22692", "Rajdhani", "RUNNING", "SC", "Secunderabad", "JET", "James St", 84,
                17.44, 78.50, 0.0, 6.0, 2369.0, "At SC", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("SC", "Secunderabad", 3, "17:25", "17:35", "18:49", "18:59", 84, "AT_STATION", true, "10"),
                        new TrainLiveStatusDto.StationStatusDto("JET", "James St", 4, "17:40", "17:41", "18:50", "18:51", 70, "UPCOMING", false, null)
                )
        ));

        Station sMly = mkStation("MLY", "Maula Ali", "NSG5");
        Station sLgd = mkStation("LGD", "Lallaguda", "NSG5");
        Station sSc = mkStation("SC", "Secunderabad", "NSG1");
        Train t12760 = mkTrain("12760", "Charminar SF", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12760, sMly, 1, LocalTime.of(19, 10), LocalTime.of(19, 11)),
                mkTs(t12760, sLgd, 2, LocalTime.of(19, 15), LocalTime.of(19, 16)),
                mkTs(t12760, sSc, 3, LocalTime.of(19, 25), LocalTime.of(19, 30))
        ));

        // 12760 is running on YESTERDAY's cache key too, confirmed at MLY -> MUST appear despite 12 MMTS hub-only trains!
        cacheManager.getCache("train:live").put("12760_2026-12-24", new TrainLiveStatusDto(
                "12760", "Charminar SF", "RUNNING", "MLY", "Maula Ali", "LGD", "Lallaguda", 10,
                17.46, 78.56, 65.0, 0.0, 8.0, "At MLY", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MLY", "Maula Ali", 1, "19:10", "19:11", "19:20", null, 10, "AT_STATION", true, "2"))
        ));

        // 12 perpendicular MMTS hub-only trains at SC (plus 1 delayed UPCOMING train with NO actualDeparture:
        // scheduled 18:15, delay 90m => expected 19:45, now is 19:00 -> MUST stay UPCOMING, NOT DEPARTED!)
        List<StationBoardTrainDto> hubList = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String num = String.valueOf(47100 + i);
            hubList.add(new StationBoardTrainDto(num, "City MMTS " + i, "Suburban", "DAILY", "FM", "LPI",
                    LocalTime.of(18, 15), LocalTime.of(18, 17), null, null, 90, "STOPPING", true, "UPCOMING", 1, 1, "3", "TRAINSET"));
        }
        when(stationService.getStationLiveBoard(eq("SC"), eq(2), eq("ALL"))).thenReturn(hubList);
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("22692", "SC", 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(19, 0));

        // 1) Yesterday's cached 12760 MUST be included on the corridor (not crowded out by 12 SC MMTS locals!)
        assertTrue(dto.trains().stream().anyMatch(t -> t.trainNumber().equals("12760") && "LIVE_CACHE".equals(t.dataSource())));

        // 2) Delayed hub-only train (no actualDeparture, sched 18:15 + 90m = 19:45 > 19:00) MUST stay UPCOMING
        CorridorTrainDto hubSample = dto.trains().stream().filter(t -> t.trainNumber().startsWith("471")).findFirst().orElseThrow();
        assertEquals("UPCOMING", hubSample.status());
        assertFalse(hubSample.locationLabel().startsWith("Departed "));

        // 3) Ahead station JET must NOT display 18:50 earlier than SC's 18:59 -> clamped >= 19:00
        CorridorStationDto jet = dto.stations().stream().filter(s -> s.stationCode().equals("JET")).findFirst().orElseThrow();
        assertEquals("Exp 19:00", jet.actualOrExpectedTime());
    }

    @Test
    void filtersOutFarFutureHubLiveTrainsAndNormalizesTruncatedTrainName() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("BN", "Bibinagar", 1, LocalTime.of(19, 20), LocalTime.of(19, 22), 1, 1, 2, "STOPPING", true, 17.46, 78.79, 0.0, 60.0),
                new RouteStationDto("BG", "Bhongir", 2, LocalTime.of(19, 35), LocalTime.of(19, 37), 1, 1, 2, "STOPPING", true, 17.51, 78.89, 13.0, 60.0)
        );
        when(trainService.getTrainRoute("12760")).thenReturn(new TrainRouteDto(
                "12760", "Charminar SF", "Superfast", "HYB", "TBM", 821, 800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12760_current", new TrainLiveStatusDto(
                "12760", "Charminar SF", "RUNNING", "BN", "Bibinagar", "BG", "Bhongir", 5,
                17.46, 78.79, 60.0, 0.0, 13.0, "At Bibinagar", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("BN", "Bibinagar", 1, "19:20", "19:22", "19:25", null, 5, "AT_STATION", true, "2"))
        ));

        Station sBg = mkStation("BG", "Bhongir", "NSG3");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(mkTrain("17321", "da-Gama - Jasidih Weekly Express", "Mail/Express", "DAILY"), sBg, 1, LocalTime.of(19, 50), LocalTime.of(19, 52))
        ));
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        // Now is 19:25 (7:25 PM):
        // - 17321 at 19:50 (+25m) -> KEEP & normalize name to "Vasco-da-Gama - Jasidih Weekly Express"
        // - 12720 Raipur SF at 22:40 (+195m) -> DROP (too far ahead!)
        // - 17434 delayed to 03:50 AM (+505m) -> DROP (too far ahead!)
        // - 12799 departed at 18:10 (-75m) -> DROP (departed > 35m ago!)
        when(stationService.getStationLiveBoard(eq("BG"), eq(2), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("17321", "da-Gama - Jasidih Weekly Express", "Mail/Express", "DAILY", "VSG", "JSME",
                        LocalTime.of(19, 50), LocalTime.of(19, 52), null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "1", "LHB"),
                new StationBoardTrainDto("12720", "Raipur SF Express", "Superfast", "DAILY", "HYB", "R",
                        LocalTime.of(22, 40), LocalTime.of(22, 42), null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "2", "LHB"),
                new StationBoardTrainDto("17434", "Tirupati Weekly Express", "Mail/Express", "DAILY", "TPTY", "SC",
                        LocalTime.of(17, 54), LocalTime.of(17, 56), null, null, 596, "STOPPING", true, "UPCOMING", 1, 1, "2", "ICF"),
                new StationBoardTrainDto("12799", "Old Departed Exp", "Mail/Express", "DAILY", "SC", "KZJ",
                        LocalTime.of(18, 8), LocalTime.of(18, 10), LocalTime.of(18, 8), LocalTime.of(18, 10), 0, "STOPPING", true, "DEPARTED", 1, 1, "1", "ICF")
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12760", "BN", 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(19, 25));

        CorridorTrainDto kept = dto.trains().stream().filter(t -> t.trainNumber().equals("17321")).findFirst().orElseThrow();
        assertEquals("Vasco-da-Gama - Jasidih Weekly Express", kept.trainName());
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("12720")));
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("17434")));
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("12799")));
    }

    @Test
    void skipsHubBoardWhenOwnTrainAlreadyCompletedOrCancelled() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("KCG", "Kacheguda", 1, LocalTime.of(5, 0), LocalTime.of(5, 5), 1, 1, 5, "STOPPING", true, 17.39, 78.50, 0.0, 60.0),
                new RouteStationDto("SC", "Secunderabad Jn", 2, LocalTime.of(8, 30), LocalTime.of(8, 30), 1, 1, 0, "STOPPING", true, 17.44, 78.50, 120.0, 0.0)
        );
        when(trainService.getTrainRoute(eq("12701"), anyString())).thenReturn(new TrainRouteDto(
                "12701", "Morning Exp", "EXPRESS", "KCG", "SC", 120, 210, "DAILY", null, stops
        ));

        // Completed rake that already arrived at SC this morning
        cacheManager.getCache("train:live").put("12701_2026-12-25", new TrainLiveStatusDto(
                "12701", "Morning Exp", "COMPLETED", "SC", "Secunderabad Jn", null, null, 0,
                17.44, 78.50, 0.0, 0.0, 120.0, "Reached SC", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("SC", "Secunderabad Jn", 2, "08:30", null, "08:32", null, 2, "ARRIVED", true, "4"))
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager);
        TrainCorridorDto completedDto = svc.getTrainCorridor("12701", "SC", 4, "2026-12-25", LocalDate.of(2026, 12, 25), LocalTime.of(20, 0));
        assertTrue(completedDto.stations().isEmpty());
        assertTrue(completedDto.trains().isEmpty());
        assertEquals("SC", completedDto.currentStationCode());
        verify(stationService, never()).getStationLiveBoard(anyString(), anyInt(), anyString());

        // Cancelled rake -> also 0 hub board calls
        cacheManager.getCache("train:live").put("12701_2026-12-24", new TrainLiveStatusDto(
                "12701", "Morning Exp", "CANCELLED", "KCG", "Kacheguda", null, null, 0,
                17.39, 78.50, 0.0, 0.0, 0.0, "Cancelled", LocalDateTime.now(),
                List.of(), true, false, false, "Train Cancelled", List.of()
        ));
        TrainCorridorDto cancelledDto = svc.getTrainCorridor("12701", "KCG", 4, "2026-12-24", LocalDate.of(2026, 12, 25), LocalTime.of(20, 0));
        assertTrue(cancelledDto.stations().isEmpty());
        assertTrue(cancelledDto.trains().isEmpty());
        verify(stationService, never()).getStationLiveBoard(anyString(), anyInt(), anyString());
    }

    @Test
    void skipsHubBoardForNotStartedFutureRescheduledShortTerminatedAndOffRouteDivertedRakes() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("SRC", "Source", 1, LocalTime.of(14, 0), LocalTime.of(14, 0), 1, 1, 0, "STOPPING", true, 17.39, 78.50, 0.0, 60.0),
                new RouteStationDto("MID", "Middle", 2, LocalTime.of(16, 0), LocalTime.of(16, 5), 1, 1, 5, "STOPPING", true, 17.44, 78.60, 100.0, 60.0),
                new RouteStationDto("DST", "Dest", 3, LocalTime.of(18, 0), LocalTime.of(18, 0), 1, 1, 0, "STOPPING", true, 17.50, 78.70, 200.0, 0.0)
        );
        when(trainService.getTrainRoute(eq("12999"), anyString())).thenReturn(new TrainRouteDto(
                "12999", "Edge Exp", "EXPRESS", "SRC", "DST", 200, 240, "DAILY", null, stops
        ));
        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager);

        // 1) Starts at 2:00 PM, checked at 10:00 AM -> 0 hub calls
        cacheManager.getCache("train:live").put("12999_2026-12-25", new TrainLiveStatusDto(
                "12999", "Edge Exp", "NOT_STARTED", "SRC", "Source", "MID", "Middle", 0,
                17.39, 78.50, 0.0, 0.0, 0.0, "Yet to start", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("SRC", "Source", 1, "14:00", "14:00", null, null, 0, "UPCOMING", true, "1", null, "14:00", true))
        ));
        assertTrue(svc.getTrainCorridor("12999", "SRC", 4, "2026-12-25", LocalDate.of(2026, 12, 25), LocalTime.of(10, 0)).trains().isEmpty());

        // 2) Starts tomorrow (2026-12-26) -> 0 hub calls
        assertTrue(svc.getTrainCorridor("12999", "SRC", 4, "2026-12-26", LocalDate.of(2026, 12, 25), LocalTime.of(10, 0)).trains().isEmpty());

        // 3) Rescheduled 14:00 -> 18:30, checked at 14:30 -> 0 hub calls
        cacheManager.getCache("train:live").put("12999_2026-12-25", new TrainLiveStatusDto(
                "12999", "Edge Exp", "SCHEDULED", "SRC", "Source", "MID", "Middle", 270,
                17.39, 78.50, 0.0, 0.0, 0.0, "Rescheduled", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("SRC", "Source", 1, "14:00", "14:00", null, null, 270, "UPCOMING", true, "1", null, "18:30", true)),
                false, false, true, "Rescheduled to 18:30", List.of(), "2026-12-25"
        ));
        assertTrue(svc.getTrainCorridor("12999", "SRC", 4, "2026-12-25", LocalDate.of(2026, 12, 25), LocalTime.of(14, 30)).trains().isEmpty());

        // 4) Short-terminated at MID (DST skipped), actual arrival confirmed at MID -> 0 hub calls
        cacheManager.getCache("train:live").put("12999_2026-12-25", new TrainLiveStatusDto(
                "12999", "Edge Exp", "RUNNING", "MID", "Middle", null, null, 0,
                17.44, 78.60, 0.0, 0.0, 100.0, "At Middle", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MID", "Middle", 2, "16:00", "16:05", "16:02", null, 2, "ARRIVED", true, "2")),
                false, false, false, "Partially Cancelled between MID and DST", List.of("DST"), "2026-12-25"
        ));
        TrainCorridorDto shortTermDto = svc.getTrainCorridor("12999", "MID", 4, "2026-12-25", LocalDate.of(2026, 12, 25), LocalTime.of(17, 0));
        assertTrue(shortTermDto.trains().isEmpty());
        assertEquals("MID", shortTermDto.currentStationCode());

        // 5) Diverted and currently at off-route station NDL -> 0 hub calls
        cacheManager.getCache("train:live").put("12999_2026-12-25", new TrainLiveStatusDto(
                "12999", "Edge Exp", "RUNNING", "NDL", "Nandalur", "KOU", "Koduru", 30,
                14.27, 79.12, 65.0, 0.0, 120.0, "At Nandalur", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("NDL", "Nandalur", 2, "16:30", "16:32", "17:00", null, 30, "AT_STATION", true, "1")),
                false, true, false, "Diverted via NDL", List.of(), "2026-12-25"
        ));
        assertTrue(svc.getTrainCorridor("12999", "NDL", 4, "2026-12-25", LocalDate.of(2026, 12, 25), LocalTime.of(17, 5)).trains().isEmpty());

        verify(stationService, never()).getStationLiveBoard(anyString(), anyInt(), anyString());
    }
}
