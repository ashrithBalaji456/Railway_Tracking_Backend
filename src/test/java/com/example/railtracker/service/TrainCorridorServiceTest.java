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
        when(stationService.getStationLiveBoard(eq("CHZ"), eq(4), eq("ALL"))).thenReturn(List.of(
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
        // Dual hubs: CHZ behind + BN ahead
        assertEquals("CHZ", dto.focalHubCode());
        assertEquals("Charlapalli + Bibinagar", dto.focalHubName());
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

        // Second call within 5 min reuses BOTH dual-hub board caches (still exactly 1 call each!)
        TrainCorridorDto dto2 = svc.getTrainCorridor("12760", null, 4, null, today, now);
        assertTrue(dto2.hubCacheHit());
        verify(stationService, times(1)).getStationLiveBoard(eq("CHZ"), eq(4), eq("ALL"));
        verify(stationService, times(1)).getStationLiveBoard(eq("BN"), eq(4), eq("ALL"));
        // First + second calls probe at most 18 uncached candidates per request (0 when cached)
        verify(trainService, atMost(36)).getTrainLiveStatus(anyString());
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
        when(stationService.getStationLiveBoard(eq("B"), eq(4), eq("ALL"))).thenReturn(List.of());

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

        // 1) MMTS train currently AT_STATION originating at SC -> badge "MMTS", pinned AT SC (pos 2.0), "Starting at SECUNDERABAD"
        // 2) Opposite-direction train AT_STATION heading NORTH -> SOUTH (KZJ -> KCG) -> geo vector dot < 0 => CROSSING (-1)
        // 3) Unverified future UPCOMING train (17999 at 18:40) -> MUST be dropped (no fake future pins!)
        when(stationService.getStationLiveBoard(eq("SC"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("47218", "Secunderabad - Falaknuma MMTS", "Suburban", "DAILY", "SC", "KCG",
                        LocalTime.of(18, 12), LocalTime.of(18, 15), LocalTime.of(18, 12), null, 0, "STOPPING", true, "AT_STATION", 1, 1, "2", "TRAINSET"),
                new StationBoardTrainDto("17012", "Kazipet - Kacheguda Exp", "Mail/Express", "DAILY", "KZJ", "KCG",
                        LocalTime.of(18, 2), LocalTime.of(18, 15), LocalTime.of(18, 12), null, 10, "STOPPING", true, "AT_STATION", 1, 1, "4", "ICF"),
                new StationBoardTrainDto("17999", "Future Unverified Exp", "Mail/Express", "DAILY", "KZJ", "KCG",
                        LocalTime.of(18, 40), LocalTime.of(18, 45), null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "6", "ICF")
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12760", "KQD", 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(18, 12));

        CorridorTrainDto mmts = dto.trains().stream().filter(t -> t.trainNumber().equals("47218")).findFirst().orElseThrow();
        assertEquals("MMTS", mmts.categoryBadge());
        assertEquals(2.0, mmts.corridorPos(), 0.01);
        assertTrue(mmts.locationLabel().startsWith("Starting at "));
        assertEquals("HUB_LIVE", mmts.dataSource());

        CorridorTrainDto opp = dto.trains().stream().filter(t -> t.trainNumber().equals("17012")).findFirst().orElseThrow();
        assertEquals(-1, opp.directionSign());
        assertEquals("CROSSING", opp.relation());
        assertFalse(opp.locationLabel().contains("KHAIRATABAD"), "Unconfirmed adjacent stop must not be invented");

        // Unverified future UPCOMING board row must be dropped
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("17999")));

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

        // 12 perpendicular MMTS hub-only trains at SC:
        // - 47100 departed 5m ago (18:55) -> KEPT as HUB_LIVE recently-departed
        // - 47101..47111 are delayed UPCOMING (no actualDeparture, sched 18:15 + 90m = 19:45 > 19:00) -> DROPPED!
        List<StationBoardTrainDto> hubList = new java.util.ArrayList<>();
        hubList.add(new StationBoardTrainDto("47100", "City MMTS 0", "Suburban", "DAILY", "FM", "LPI",
                LocalTime.of(18, 53), LocalTime.of(18, 55), LocalTime.of(18, 53), LocalTime.of(18, 55), 0, "STOPPING", true, "DEPARTED", 1, 1, "3", "TRAINSET"));
        for (int i = 1; i < 12; i++) {
            String num = String.valueOf(47100 + i);
            hubList.add(new StationBoardTrainDto(num, "City MMTS " + i, "Suburban", "DAILY", "FM", "LPI",
                    LocalTime.of(18, 15), LocalTime.of(18, 17), null, null, 90, "STOPPING", true, "UPCOMING", 1, 1, "3", "TRAINSET"));
        }
        when(stationService.getStationLiveBoard(eq("SC"), eq(4), eq("ALL"))).thenReturn(hubList);
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("22692", "SC", 4, null, LocalDate.of(2026, 12, 25), LocalTime.of(19, 0));

        // 1) Yesterday's cached 12760 MUST be included on the corridor (not crowded out by 12 SC MMTS locals!)
        assertTrue(dto.trains().stream().anyMatch(t -> t.trainNumber().equals("12760") && "LIVE_CACHE".equals(t.dataSource())));

        // 2) Recently departed 47100 (5m ago) stays as HUB_LIVE; unverified UPCOMING 47101..47111 are DROPPED
        CorridorTrainDto recentDep = dto.trains().stream().filter(t -> t.trainNumber().equals("47100")).findFirst().orElseThrow();
        assertEquals("DEPARTED", recentDep.status());
        assertEquals("HUB_LIVE", recentDep.dataSource());
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("47105")));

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
        // - 17321 AT_STATION at BG -> KEEP & normalize name to "Vasco-da-Gama - Jasidih Weekly Express"
        // - 12737 UPCOMING at 19:45 (+20m, no live status) -> DROP (no unverified future HUB_LIVE pins!)
        // - 12720 Raipur SF at 22:40 (+195m) -> DROP (too far ahead!)
        // - 17434 delayed to 03:50 AM (+505m) -> DROP (too far ahead!)
        // - 12799 departed at 18:10 (-75m) -> DROP (departed > 15m ago!)
        when(stationService.getStationLiveBoard(eq("BG"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("17321", "da-Gama - Jasidih Weekly Express", "Mail/Express", "DAILY", "VSG", "JSME",
                        LocalTime.of(19, 23), LocalTime.of(19, 26), LocalTime.of(19, 23), null, 0, "STOPPING", true, "AT_STATION", 1, 1, "1", "LHB"),
                new StationBoardTrainDto("12737", "Gowthami SF Express", "Superfast", "DAILY", "CCT", "LPI",
                        LocalTime.of(19, 45), LocalTime.of(19, 47), null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "1", "LHB"),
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
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("12737")));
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

    @Test
    void dualHubProbesLivePositionsPlacesSkippedIntermediateStopDropsFutureBoardRowsAndCapsAtSixProbes() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        // Exact 22075 corridor (note: 22075 skips KMPT between KZJ and HSP!)
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("KZJ", "Kazipet Jn", 1, LocalTime.of(23, 28), LocalTime.of(23, 30), 1, 1, 2, "STOPPING", true, 17.98, 79.51, 119.3, 60.0),
                new RouteStationDto("HSP", "Hasanparti Road", 2, LocalTime.of(23, 39), LocalTime.of(23, 39), 1, 1, 0, "PASS_THROUGH", false, 18.06, 79.50, 131.4, 60.0),
                new RouteStationDto("OPL", "Uppal", 3, LocalTime.of(23, 47), LocalTime.of(23, 47), 1, 1, 0, "PASS_THROUGH", false, 18.17, 79.48, 143.3, 60.0),
                new RouteStationDto("JMKT", "Jamikunta", 4, LocalTime.of(23, 56), LocalTime.of(23, 56), 1, 1, 0, "PASS_THROUGH", false, 18.28, 79.47, 155.3, 60.0),
                new RouteStationDto("PDPL", "Peddapalli", 5, LocalTime.of(0, 24), LocalTime.of(0, 25), 2, 2, 1, "STOPPING", true, 18.61, 79.38, 194.8, 60.0),
                new RouteStationDto("RDM", "Ramagundam", 6, LocalTime.of(0, 42), LocalTime.of(0, 44), 2, 2, 2, "STOPPING", true, 18.76, 79.45, 212.0, 60.0)
        );
        when(trainService.getTrainRoute("22075")).thenReturn(new TrainRouteDto(
                "22075", "Charlapalli - Gorakhpur Amrit Bharat Express", "Amrit Bharat", "CHZ", "GKP", 1810, 1900, "DAILY", null, stops
        ));

        // 22075 currently at OPL at 02:30 AM (index 2)
        cacheManager.getCache("train:live").put("22075_current", new TrainLiveStatusDto(
                "22075", "Charlapalli - Gorakhpur Amrit Bharat Express", "RUNNING", "OPL", "Uppal", "JMKT", "Jamikunta", 163,
                18.17, 79.48, 70.0, 0.0, 143.3, "Departed Uppal", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 1, "23:28", "23:30", "01:40", "01:42", 132, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("OPL", "Uppal", 3, "23:47", "23:47", "02:21", "02:21", 154, "AT_STATION", true, null),
                        new TrainLiveStatusDto.StationStatusDto("JMKT", "Jamikunta", 4, "23:56", "23:56", null, null, 155, "UPCOMING", false, null, "02:31", "02:31", true)
                )
        ));

        Station sKzj = mkStation("KZJ", "Kazipet Jn", "NSG2");
        Station sHsp = mkStation("HSP", "Hasanparti Road", "NSG5");
        Station sOpl = mkStation("OPL", "Uppal", "NSG5");
        Station sJmkt = mkStation("JMKT", "Jamikunta", "NSG5");
        Station sPdpl = mkStation("PDPL", "Peddapalli", "NSG3");
        Station sRdm = mkStation("RDM", "Ramagundam", "NSG3");

        Train t12721 = mkTrain("12721", "Dakshin SF Express", "Superfast", "DAILY");
        Train t12720 = mkTrain("12720", "Raipur SF Express", "Superfast", "DAILY");
        List<TrainStation> dbRows = new java.util.ArrayList<>();
        dbRows.add(mkTs(t12721, sKzj, 1, LocalTime.of(2, 6), LocalTime.of(2, 13)));
        dbRows.add(mkTs(t12721, sHsp, 2, LocalTime.of(2, 27), LocalTime.of(2, 27)));
        dbRows.add(mkTs(t12720, sPdpl, 1, LocalTime.of(2, 20), LocalTime.of(2, 22)));
        dbRows.add(mkTs(t12720, sRdm, 2, LocalTime.of(2, 38), LocalTime.of(2, 40)));
        // Add 8 extra scheduled corridor trains (total > 10 uncached active candidates!) to verify <= 6 probe cap
        for (int i = 0; i < 8; i++) {
            Train extra = mkTrain(String.valueOf(12800 + i), "Extra Exp " + i, "Express", "DAILY");
            Station s1 = (i % 2 == 0) ? sOpl : sPdpl;
            Station s2 = (i % 2 == 0) ? sJmkt : sRdm;
            dbRows.add(mkTs(extra, s1, 1, LocalTime.of(2, 35 + i), LocalTime.of(2, 37 + i)));
            dbRows.add(mkTs(extra, s2, 2, LocalTime.of(2, 50 + i), LocalTime.of(2, 52 + i)));
        }
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(dbRows);
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        // KZJ board (behind): 12721 left 20m ago + future UPCOMING rows 12737/12763 that must be DROPPED
        when(stationService.getStationLiveBoard(eq("KZJ"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("12721", "Dakshin SF Express", "Superfast", "DAILY", "HYB", "NZM",
                        LocalTime.of(2, 6), LocalTime.of(2, 10), LocalTime.of(2, 6), LocalTime.of(2, 10), 53, "STOPPING", true, "DEPARTED", 1, 1, "1", "LHB"),
                new StationBoardTrainDto("12737", "Gowthami SF Express", "Superfast", "DAILY", "CCT", "LPI",
                        LocalTime.of(2, 20), LocalTime.of(2, 22), null, null, 46, "STOPPING", true, "UPCOMING", 1, 1, "2", "LHB"),
                new StationBoardTrainDto("12763", "Padmavathi SF Express", "Superfast", "DAILY", "TPTY", "SC",
                        LocalTime.of(2, 55), LocalTime.of(2, 57), null, null, 50, "STOPPING", true, "UPCOMING", 1, 1, "3", "LHB")
        ));
        // PDPL board (ahead): 12720 Raipur SF departed 8m ago -> appears ahead!
        when(stationService.getStationLiveBoard(eq("PDPL"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("12720", "Raipur SF Express", "Superfast", "DAILY", "HYB", "R",
                        LocalTime.of(2, 20), LocalTime.of(2, 22), LocalTime.of(2, 20), LocalTime.of(2, 22), 10, "STOPPING", true, "DEPARTED", 1, 1, "1", "LHB")
        ));

        // Live probe for 12721 returns intermediate non-stopping station KMPT (absent from 22075's route!)
        when(trainService.getTrainLiveStatus("12721")).thenReturn(new TrainLiveStatusDto(
                "12721", "Dakshin SF Express", "RUNNING", "KMPT", "Komati Palli", "HSP", "Hasanparti Road", 53,
                18.01, 79.50, 57.2, 0.0, 148.0, "Passed Komati Palli", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 1, "01:13", "01:20", "02:06", "02:13", 53, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("KMPT", "Komati Palli", 2, "01:27", "01:27", "02:20", "02:20", 53, "DEPARTED", false, null),
                        new TrainLiveStatusDto.StationStatusDto("HSP", "Hasanparti Road", 3, "01:34", "01:34", null, null, 53, "UPCOMING", false, null, "02:27", "02:27", true)
                )
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("22075", "OPL", 5, null, LocalDate.of(2026, 12, 26), LocalTime.of(2, 30));

        // 1) Dual-side hubs selected: KZJ behind + PDPL ahead
        assertEquals("KZJ", dto.focalHubCode());
        assertEquals("Kazipet Jn + Peddapalli", dto.focalHubName());
        verify(stationService, times(1)).getStationLiveBoard(eq("KZJ"), eq(4), eq("ALL"));
        verify(stationService, times(1)).getStationLiveBoard(eq("PDPL"), eq(4), eq("ALL"));

        // 2) Live probe cap strictly enforced (<= 18 calls; <= 2 boards + <= 18 probes = <= 20 max cold)
        verify(trainService, atMost(18)).getTrainLiveStatus(anyString());

        // 3) 12721 placed cleanly between KZJ(0) and HSP(1) via KMPT — NOT dumped at KZJ or PINDLAI!
        CorridorTrainDto dakshin = dto.trains().stream().filter(t -> t.trainNumber().equals("12721")).findFirst().orElseThrow();
        assertEquals("LIVE_CACHE", dakshin.dataSource());
        assertEquals(0.5, dakshin.corridorPos(), 0.01);
        assertEquals("KOMATI PALLI (KAZIPET JN – HASANPARTI ROAD)", dakshin.locationLabel());
        assertEquals("BEHIND", dakshin.relation());

        // 4) Ahead train 12720 from PDPL board appears ahead!
        CorridorTrainDto raipur = dto.trains().stream().filter(t -> t.trainNumber().equals("12720")).findFirst().orElseThrow();
        assertEquals("AHEAD", raipur.relation());
        assertEquals("HUB_LIVE", raipur.dataSource());

        // 5) Future UPCOMING arrivals on KZJ board (12737, 12763) are DROPPED
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("12737")));
        assertTrue(dto.trains().stream().noneMatch(t -> t.trainNumber().equals("12763")));

        // 6) actualArrival + halt fallback when actualDeparture & expectedDeparture are missing
        cacheManager.getCache("train:live").put("22075_current", new TrainLiveStatusDto(
                "22075", "Charlapalli - Gorakhpur Amrit Bharat Express", "RUNNING", "KZJ", "Kazipet Jn", "HSP", "Hasanparti Road", 132,
                17.98, 79.51, 0.0, 0.0, 119.3, "Departed from Kazipet Jn", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 1, "23:28", "23:30", "01:40", null, 132, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("HSP", "Hasanparti Road", 2, "23:39", "23:39", null, null, 136, "UPCOMING", false, null, "01:55", "01:55", true)
                )
        ));
        TrainCorridorDto dtoDep = svc.getTrainCorridor("22075", "KZJ", 5, null, LocalDate.of(2026, 12, 26), LocalTime.of(1, 48));
        CorridorTrainDto ownDep = dtoDep.trains().stream().filter(t -> t.trainNumber().equals("22075")).findFirst().orElseThrow();
        // Departed derived = 01:40 + 2m halt = 01:42, due HSP 01:55 (span 13m), elapsed 6m => ~0.46 (NOT clamped 0.90!)
        assertEquals(6.0 / 13.0, ownDep.corridorPos(), 0.06);
    }

    @Test
    void usesImmediateAdjacentStationsInOpenSectionReservesCrossingAndCrossedProbesAndReusesLiveStationCache() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live", "live-station");

        // Open section: KZJ(0) and PDPL(8) are both 4 stops away from S3(4) -> MUST pick S2 + S4, NOT KZJ + PDPL!
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("KZJ", "Kazipet Jn", 1, LocalTime.of(1, 15), LocalTime.of(1, 17), 1, 1, 2, "STOPPING", true, 17.98, 79.51, 0.0, 60.0),
                new RouteStationDto("S0", "Station Zero", 2, LocalTime.of(1, 30), LocalTime.of(1, 31), 1, 1, 1, "PASS_THROUGH", false, 18.02, 79.505, 8.0, 60.0),
                new RouteStationDto("S1", "Station One", 3, LocalTime.of(1, 45), LocalTime.of(1, 46), 1, 1, 1, "PASS_THROUGH", false, 18.06, 79.50, 16.0, 60.0),
                new RouteStationDto("S2", "Station Two", 4, LocalTime.of(2, 0), LocalTime.of(2, 1), 1, 1, 1, "PASS_THROUGH", false, 18.14, 79.49, 24.0, 60.0),
                new RouteStationDto("S3", "Station Three", 5, LocalTime.of(2, 15), LocalTime.of(2, 16), 1, 1, 1, "STOPPING", true, 18.22, 79.48, 36.0, 60.0),
                new RouteStationDto("S4", "Station Four", 6, LocalTime.of(2, 30), LocalTime.of(2, 31), 1, 1, 1, "PASS_THROUGH", false, 18.30, 79.47, 48.0, 60.0),
                new RouteStationDto("S5", "Station Five", 7, LocalTime.of(2, 45), LocalTime.of(2, 46), 1, 1, 1, "PASS_THROUGH", false, 18.38, 79.46, 60.0, 60.0),
                new RouteStationDto("S6", "Station Six", 8, LocalTime.of(2, 55), LocalTime.of(2, 56), 1, 1, 1, "PASS_THROUGH", false, 18.48, 79.42, 66.0, 60.0),
                new RouteStationDto("PDPL", "Peddapalli", 9, LocalTime.of(3, 5), LocalTime.of(3, 7), 1, 1, 2, "STOPPING", true, 18.61, 79.38, 72.0, 60.0)
        );
        when(trainService.getTrainRoute("22075")).thenReturn(new TrainRouteDto(
                "22075", "Amrit Bharat Express", "Amrit Bharat", "CHZ", "GKP", 1810, 1900, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("22075_current", new TrainLiveStatusDto(
                "22075", "Amrit Bharat Express", "RUNNING", "S3", "Station Three", "S4", "Station Four", 0,
                18.22, 79.48, 60.0, 0.0, 36.0, "At Station Three", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S3", "Station Three", 4, "02:15", "02:16", "02:15", null, 0, "AT_STATION", true, "1"))
        ));

        Station sKzj = mkStation("KZJ", "Kazipet Jn", "NSG2");
        Station sS2 = mkStation("S2", "Station Two", "NSG6");
        Station sS3 = mkStation("S3", "Station Three", "NSG6");
        Station sS4 = mkStation("S4", "Station Four", "NSG6");
        Station sPdpl = mkStation("PDPL", "Peddapalli", "NSG3");

        List<TrainStation> dbRows = new java.util.ArrayList<>();
        // 3 closer same-direction trains ahead (+2m, +4m, +6m)
        for (int i = 0; i < 3; i++) {
            Train t = mkTrain("1290" + i, "Same Ahead " + i, "Express", "DAILY");
            dbRows.add(mkTs(t, sS4, 1, LocalTime.of(2, 17 + i * 2), LocalTime.of(2, 18 + i * 2)));
            dbRows.add(mkTs(t, sS5Stub(stops.get(6)), 2, LocalTime.of(2, 30 + i * 2), LocalTime.of(2, 31 + i * 2)));
        }
        // 3 closer same-direction trains behind (-2m, -4m, -6m)
        for (int i = 0; i < 3; i++) {
            Train t = mkTrain("1291" + i, "Same Behind " + i, "Express", "DAILY");
            dbRows.add(mkTs(t, sS2, 1, LocalTime.of(2, 9 + i * 2), LocalTime.of(2, 10 + i * 2)));
            dbRows.add(mkTs(t, sS3, 2, LocalTime.of(2, 13 - i, 0), LocalTime.of(2, 14 - i, 0)));
        }
        // Opposite-direction CROSSING train ahead (+30m) — farther than the 3 same-dir trains!
        Train tCrossAhead = mkTrain("12722", "Dakshin Down Crossing", "Superfast", "DAILY");
        dbRows.add(mkTs(tCrossAhead, sS5Stub(stops.get(6)), 1, LocalTime.of(2, 40), LocalTime.of(2, 42)));
        dbRows.add(mkTs(tCrossAhead, sS4, 2, LocalTime.of(2, 45), LocalTime.of(2, 46)));
        // Opposite-direction CROSSED train behind (-75m, inside widened 90m lookback!)
        Train tCrossBehind = mkTrain("12724", "Telangana Down Crossed", "Superfast", "DAILY");
        dbRows.add(mkTs(tCrossBehind, sS2, 1, LocalTime.of(1, 0), LocalTime.of(1, 2)));
        dbRows.add(mkTs(tCrossBehind, sKzj, 2, LocalTime.of(1, 25), LocalTime.of(1, 27)));
        // Keep PDPL & KZJ in category map
        dbRows.add(mkTs(mkTrain("19999", "Far Anchor", "Express", "DAILY"), sPdpl, 1, LocalTime.of(10, 0), LocalTime.of(10, 2)));

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(dbRows);
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        // Put warm enhanced LiveStationBoardResponse inside "live-station" cache for S2:2 (0 extra API calls!)
        // Rescues deeply delayed 17405 Krishna Express standing AT S2 right now!
        cacheManager.getCache("live-station").put("S2:2", new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("S2", "Station Two", "City", 18.14, 79.49),
                new LiveStationBoardResponse.WindowInfo("02:15", "04:15", 2),
                List.of(new LiveStationBoardResponse.LiveStationBoardTrain(
                        "17405", "Krishna Express", "Mail/Express",
                        new LiveStationBoardResponse.StationCodeName("TPTY", "Tirupati"),
                        new LiveStationBoardResponse.StationCodeName("ADB", "Adilabad"),
                        StationPassType.STOPPING, "21:30", "21:32", "02:15", "02:17",
                        285, "1", StationTrainLiveStatus.AT_STATION, "DAILY", "02:15", null, "2026-12-25", "LHB"
                ))
        ));
        when(stationService.getStationLiveBoard(eq("S4"), eq(4), eq("ALL"))).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("22075", "S3", 5, null, LocalDate.of(2026, 12, 26), LocalTime.of(2, 15));

        // 1) Open section picks immediate adjacent S2 + S4 (NOT far-away KZJ + PDPL!)
        assertEquals("S2", dto.focalHubCode());
        assertEquals("Station Two + Station Four", dto.focalHubName());

        // 2) Warm "live-station" cache reused for S2 (0 raw board API call!) and rescued 17405 appears!
        verify(stationService, never()).getStationLiveBoard(eq("S2"), anyInt(), anyString());
        verify(stationService, times(1)).getStationLiveBoard(eq("S4"), eq(4), eq("ALL"));
        assertTrue(dto.trains().stream().anyMatch(t -> t.trainNumber().equals("17405") && "HUB_LIVE".equals(t.dataSource())));

        // 3) Both CROSSING (12722) and CROSSED (12724 at -75m) are GUARANTEED a live-probe slot (cap still <= 8!)
        verify(trainService, atMost(18)).getTrainLiveStatus(anyString());
        verify(trainService, times(1)).getTrainLiveStatus("12722");
        verify(trainService, times(1)).getTrainLiveStatus("12724");
    }

    @Test
    void autoExpandsQuietCorridorByTwoStationsPerSideWithoutExtraBoardCalls() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        // 15-station route (0..14); own train 17008 at index 7 (RVKH).
        // Initial ±5 window covers [2..12]. Train 12968 sits at index 0 (7 stops behind!) -> missed at ±5, caught at ±7!
        List<RouteStationDto> stops = new java.util.ArrayList<>();
        for (int i = 0; i <= 14; i++) {
            stops.add(new RouteStationDto("ST" + i, "Station " + i, i + 1,
                    LocalTime.of(18, 0).plusMinutes(i * 10L), LocalTime.of(18, 1).plusMinutes(i * 10L),
                    1, 1, 1, "STOPPING", true, 18.0 + i * 0.08, 79.4, i * 10.0, 60.0));
        }
        when(trainService.getTrainRoute("17008")).thenReturn(new TrainRouteDto(
                "17008", "Charlapalli Express", "Mail/Express", "DBG", "CHZ", 1500, 1800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17008_current", new TrainLiveStatusDto(
                "17008", "Charlapalli Express", "RUNNING", "ST7", "Station 7", "ST8", "Station 8", 280,
                18.56, 79.4, 55.0, 0.0, 70.0, "Departed from Station 7", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("ST7", "Station 7", 8, "19:10", "19:11", "19:10", "19:11", 280, "DEPARTED", true, "1"))
        ));

        Station st0 = mkStation("ST0", "Station 0", "NSG5");
        Station st1 = mkStation("ST1", "Station 1", "NSG5");
        Train t12968 = mkTrain("12968", "MGR Chennai Central SF", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<String> codes = inv.getArgument(0);
            if (codes.contains("ST0")) {
                return List.of(
                        mkTs(t12968, st0, 1, LocalTime.of(19, 10), LocalTime.of(19, 11)),
                        mkTs(t12968, st1, 2, LocalTime.of(19, 20), LocalTime.of(19, 21))
                );
            }
            return List.of();
        });
        cacheManager.getCache("train:live").put("12968_current", new TrainLiveStatusDto(
                "12968", "MGR Chennai Central SF", "RUNNING", "ST0", "Station 0", "ST1", "Station 1", 25,
                18.0, 79.4, 70.0, 0.0, 0.0, "Departed from Station 0", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("ST0", "Station 0", 1, "19:10", "19:11", "19:10", "19:11", 25, "DEPARTED", true, "2"))
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("17008", "ST7", 5, null, LocalDate.of(2026, 12, 26), LocalTime.of(19, 16));

        // Window auto-expanded from ±5 (11 stations) -> ±7 (15 stations) and picked up 12968!
        assertEquals(15, dto.stations().size());
        assertTrue(dto.trains().stream().anyMatch(t -> t.trainNumber().equals("12968") && "BEHIND".equals(t.relation())));
        // Same 2 boards (ST6 behind + ST8 ahead), cached on the expanded pass -> 1 call each!
        verify(stationService, times(1)).getStationLiveBoard(eq("ST6"), eq(4), eq("ALL"));
        verify(stationService, times(1)).getStationLiveBoard(eq("ST8"), eq(4), eq("ALL"));
    }

    @Test
    void detects25HourRescheduledRakeWithExactOriginDateAndSkipsCancelledProbe() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        TrainDisruptionService disSvc = mock(TrainDisruptionService.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 26);
        LocalDate yesterday = today.minusDays(1);

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("BPA", "Bellampalli", 1, LocalTime.of(18, 50), LocalTime.of(18, 52), 1, 1, 2, "STOPPING", true, 19.07, 79.49, 0.0, 60.0),
                new RouteStationDto("RVKH", "Ravindrakhani", 2, LocalTime.of(19, 8), LocalTime.of(19, 9), 1, 1, 1, "STOPPING", true, 18.92, 79.45, 13.0, 60.0),
                new RouteStationDto("MCI", "Mancheral", 3, LocalTime.of(19, 15), LocalTime.of(19, 16), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 20.0, 60.0)
        );
        when(trainService.getTrainRoute("17008")).thenReturn(new TrainRouteDto(
                "17008", "Charlapalli Express", "Mail/Express", "DBG", "CHZ", 1500, 1800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17008_current", new TrainLiveStatusDto(
                "17008", "Charlapalli Express", "AT_STATION", "RVKH", "Ravindrakhani", "MCI", "Mancheral", 280,
                18.92, 79.45, 0.0, 0.0, 13.0, "At Ravindrakhani", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RVKH", "Ravindrakhani", 2, "14:28", "14:29", "19:08", null, 280, "AT_STATION", true, "1"))
        ));

        Station sBpa = mkStation("BPA", "Bellampalli", "NSG4");
        Station sRvkh = mkStation("RVKH", "Ravindrakhani", "NSG5");
        Station sMci = mkStation("MCI", "Mancheral", "NSG3");

        // 22151 scheduled yesterday at 18:15, rescheduled by 25:00 hrs late -> arrives RIGHT NOW at 19:15 today!
        Train t22151 = mkTrain("22151", "Kazipet Weekly SF", "Superfast", "DAILY");
        // 17035 scheduled today at 19:12, FULL CANCELLED -> MUST NOT waste a live probe!
        Train t17035 = mkTrain("17035", "Balharshah Exp", "Mail/Express", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t22151, sBpa, 1, LocalTime.of(18, 0), LocalTime.of(18, 2)),
                mkTs(t22151, sMci, 2, LocalTime.of(18, 15), LocalTime.of(18, 16)),
                mkTs(t17035, sBpa, 1, LocalTime.of(19, 0), LocalTime.of(19, 2)),
                mkTs(t17035, sMci, 2, LocalTime.of(19, 12), LocalTime.of(19, 13))
        ));
        when(disSvc.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("22151", "Kazipet Weekly SF", "Superfast", yesterday.toString(),
                        "PUNE", "Pune Jn", "KZJ", "Kazipet Jn",
                        "RESCHEDULED", "RESCHEDULED",
                        "Rescheduled by 25:00 hrs. late", List.of(), null),
                new TrainExceptionDTO("17035", "Balharshah Exp", "Mail/Express", today.toString(),
                        "KZJ", "Kazipet Jn", "BPQ", "Balharshah",
                        "CANCELLED", "CANCELLED", "[Train is Cancelled]", List.of(), null)
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        // Probed with YESTERDAY's exact origin date (2026-12-25) -> real 25h-delayed position AT MCI!
        when(trainService.getTrainLiveStatus("22151", yesterday.toString())).thenReturn(new TrainLiveStatusDto(
                "22151", "Kazipet Weekly SF", "RUNNING", "MCI", "Mancheral", "RDM", "Ramgundam", 1500,
                18.87, 79.44, 0.0, 0.0, 900.0, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "18:15", "18:16", "19:15", null, 1500, "AT_STATION", true, "2")),
                false, false, true, "Rescheduled by 25:00 hrs. late", List.of(), yesterday.toString()
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "disruptionLookupHelper", new DisruptionLookupHelper(disSvc));

        TrainCorridorDto dto = svc.getTrainCorridor("17008", "RVKH", 5, null, today, LocalTime.of(19, 15));

        // 1) 25h-late 22151 probed using YESTERDAY's exact origin date and placed LIVE ahead at MCI!
        verify(trainService, times(1)).getTrainLiveStatus("22151", yesterday.toString());
        CorridorTrainDto late = dto.trains().stream().filter(t -> t.trainNumber().equals("22151")).findFirst().orElseThrow();
        assertEquals("LIVE_CACHE", late.dataSource());
        assertEquals(1500, late.delayMinutes());
        assertEquals("AHEAD", late.relation());

        // 2) Full-cancelled 17035 wasted 0 live probe calls!
        verify(trainService, never()).getTrainLiveStatus(eq("17035"));
        verify(trainService, never()).getTrainLiveStatus(eq("17035"), anyString());
    }

    @Test
    void detects15HourRescheduledPlus10HourEnRouteDelayInCorridor() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        TrainDisruptionService disSvc = mock(TrainDisruptionService.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 26);
        LocalDate yesterday = today.minusDays(1);

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("BPA", "Bellampalli", 1, LocalTime.of(18, 50), LocalTime.of(18, 52), 1, 1, 2, "STOPPING", true, 19.07, 79.49, 0.0, 60.0),
                new RouteStationDto("RVKH", "Ravindrakhani", 2, LocalTime.of(19, 0), LocalTime.of(19, 1), 1, 1, 1, "STOPPING", true, 18.92, 79.45, 13.0, 60.0),
                new RouteStationDto("MCI", "Mancheral", 3, LocalTime.of(19, 15), LocalTime.of(19, 16), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 20.0, 60.0)
        );
        when(trainService.getTrainRoute("17008")).thenReturn(new TrainRouteDto(
                "17008", "Charlapalli Express", "Mail/Express", "DBG", "CHZ", 1500, 1800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17008_current", new TrainLiveStatusDto(
                "17008", "Charlapalli Express", "AT_STATION", "RVKH", "Ravindrakhani", "MCI", "Mancheral", 0,
                18.92, 79.45, 0.0, 0.0, 13.0, "At Ravindrakhani", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RVKH", "Ravindrakhani", 2, "19:00", "19:01", "19:00", null, 0, "AT_STATION", true, "1"))
        ));

        Station sBpa = mkStation("BPA", "Bellampalli", "NSG4");
        Station sMci = mkStation("MCI", "Mancheral", "NSG3");
        // Scheduled 18:00 yesterday (25 Dec) + 15h rescheduled (= 09:00 today, -10h ago!) + 10h extra en-route delay = 19:00 today (25h total!)
        Train t22151 = mkTrain("22151", "Kazipet Weekly SF", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t22151, sBpa, 1, LocalTime.of(17, 45), LocalTime.of(17, 47)),
                mkTs(t22151, sMci, 2, LocalTime.of(18, 0), LocalTime.of(18, 1))
        ));
        when(disSvc.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("22151", "Kazipet Weekly SF", "Superfast", yesterday.toString(),
                        "PUNE", "Pune Jn", "KZJ", "Kazipet Jn",
                        "RESCHEDULED", "RESCHEDULED",
                        "Rescheduled by 15:00 hrs. late", List.of(), null)
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());
        when(trainService.getTrainLiveStatus("22151", yesterday.toString())).thenReturn(new TrainLiveStatusDto(
                "22151", "Kazipet Weekly SF", "RUNNING", "MCI", "Mancheral", "RDM", "Ramgundam", 1500,
                18.87, 79.44, 0.0, 0.0, 900.0, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "18:00", "18:01", "19:00", null, 1500, "AT_STATION", true, "2")),
                false, false, true, "Rescheduled by 15:00 hrs. late", List.of(), yesterday.toString()
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "disruptionLookupHelper", new DisruptionLookupHelper(disSvc));

        TrainCorridorDto dto = svc.getTrainCorridor("17008", "RVKH", 5, null, today, LocalTime.of(19, 0));
        verify(trainService, times(1)).getTrainLiveStatus("22151", yesterday.toString());
        CorridorTrainDto hit = dto.trains().stream().filter(t -> t.trainNumber().equals("22151")).findFirst().orElseThrow();
        assertEquals("LIVE_CACHE", hit.dataSource());
        assertEquals(1500, hit.delayMinutes());
        assertEquals("AHEAD", hit.relation());
    }

    @Test
    void usesSpareSlotsForUnrescheduledDelayedTrainAndCachesClearedFinishedProbe() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 26);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("BPA", "Bellampalli", 1, LocalTime.of(18, 50), LocalTime.of(18, 52), 1, 1, 2, "STOPPING", true, 19.07, 79.49, 0.0, 60.0),
                new RouteStationDto("RVKH", "Ravindrakhani", 2, LocalTime.of(19, 0), LocalTime.of(19, 1), 1, 1, 1, "STOPPING", true, 18.92, 79.45, 13.0, 60.0),
                new RouteStationDto("MCI", "Mancheral", 3, LocalTime.of(19, 15), LocalTime.of(19, 16), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 20.0, 60.0)
        );
        when(trainService.getTrainRoute("17008")).thenReturn(new TrainRouteDto(
                "17008", "Charlapalli Express", "Mail/Express", "DBG", "CHZ", 1500, 1800, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17008_current", new TrainLiveStatusDto(
                "17008", "Charlapalli Express", "AT_STATION", "RVKH", "Ravindrakhani", "MCI", "Mancheral", 0,
                18.92, 79.45, 0.0, 0.0, 13.0, "At Ravindrakhani", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RVKH", "Ravindrakhani", 2, "19:00", "19:01", "19:00", null, 0, "AT_STATION", true, "1"))
        ));

        Station sBpa = mkStation("BPA", "Bellampalli", "NSG4");
        Station sMci = mkStation("MCI", "Mancheral", "NSG3");
        // 17405 Krishna Exp: scheduled 4h45m ago (14:15, NO reschedule notice!), missing from both boards
        Train t17405 = mkTrain("17405", "Krishna Express", "Mail/Express", "DAILY");
        // 12799 Finished Exp: scheduled 2h30m ago (16:30), already COMPLETED
        Train t12799 = mkTrain("12799", "Finished Express", "Mail/Express", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t17405, sBpa, 1, LocalTime.of(14, 0), LocalTime.of(14, 2)),
                mkTs(t17405, sMci, 2, LocalTime.of(14, 15), LocalTime.of(14, 16)),
                mkTs(t12799, sBpa, 1, LocalTime.of(16, 15), LocalTime.of(16, 17)),
                mkTs(t12799, sMci, 2, LocalTime.of(16, 30), LocalTime.of(16, 31))
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        when(trainService.getTrainLiveStatus("17405")).thenReturn(new TrainLiveStatusDto(
                "17405", "Krishna Express", "RUNNING", "MCI", "Mancheral", "RDM", "Ramgundam", 285,
                18.87, 79.44, 0.0, 0.0, 600.0, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "14:15", "14:16", "19:00", null, 285, "AT_STATION", true, "2"))
        ));
        when(trainService.getTrainLiveStatus("12799")).thenReturn(new TrainLiveStatusDto(
                "12799", "Finished Express", "COMPLETED", "KZJ", "Kazipet Jn", null, null, 0,
                17.98, 79.51, 0.0, 0.0, 900.0, "Reached Kazipet Jn", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 10, "18:00", null, "18:02", null, 2, "ARRIVED", true, "1"))
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto first = svc.getTrainCorridor("17008", "RVKH", 5, null, today, LocalTime.of(19, 0));

        // 1) Un-rescheduled 4h45m late 17405 caught via spare Pass 2C slot & displayed LIVE ahead at MCI!
        CorridorTrainDto krishna = first.trains().stream().filter(t -> t.trainNumber().equals("17405")).findFirst().orElseThrow();
        assertEquals("LIVE_CACHE", krishna.dataSource());
        assertEquals(285, krishna.delayMinutes());
        assertTrue(first.trains().stream().noneMatch(t -> t.trainNumber().equals("12799")));

        // 2) Second call within 30m must NOT re-probe already-COMPLETED 12799 (clearedCorridorProbeCache)!
        svc.getTrainCorridor("17008", "RVKH", 5, null, today, LocalTime.of(19, 5));
        verify(trainService, times(1)).getTrainLiveStatus("12799");
    }

    @Test
    void expandsIndependentlyBehindAndAheadEvenWhenTwoCrossedTrainsAlreadyPresent() {
        // Reproduce 07732 screenshot: 2 CROSSED opposite trains inside ±5, 0 AHEAD same-dir, 0 BEHIND same-dir.
        // Expansion MUST keep widening behind (past -8!) & ahead independently until >=2 AHEAD, >=2 BEHIND, >=2 OPPOSITE
        // using the SAME <= 2 live boards and <= 8 live probes (0 extra RailRadar quota!).
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 26);
        List<RouteStationDto> stops = new java.util.ArrayList<>();
        // 30-station route (0..29); 07732 is at index 15 (BPA). Initial ±5 is [10..20].
        for (int i = 0; i < 30; i++) {
            stops.add(new RouteStationDto("S" + i, "Station " + i, i + 1,
                    LocalTime.of(20, 0).plusMinutes(i * 10L), LocalTime.of(20, 1).plusMinutes(i * 10L),
                    1, 1, 1, "STOPPING", true, 18.0 + i * 0.08, 79.4, i * 10.0, 60.0));
        }
        when(trainService.getTrainRoute("07732")).thenReturn(new TrainRouteDto(
                "07732", "Ajmer - Kacheguda Special", "Special", "AII", "KCG", 1800, 2000, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("07732_current", new TrainLiveStatusDto(
                "07732", "Ajmer - Kacheguda Special", "RUNNING", "S15", "Station 15", "S16", "Station 16", 0,
                19.2, 79.4, 65.0, 0.0, 150.0, "Departed from Station 15", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S15", "Station 15", 16, "22:30", "22:31", "22:30", "22:31", 0, "DEPARTED", true, "1"))
        ));

        // 2 opposite trains inside ±5 (S12..S14)
        Train t17233 = mkTrain("17233", "Bhagyanagar Express", "Express", "DAILY");
        Train t12656 = mkTrain("12656", "Navjeevan SF Express", "Superfast", "DAILY");
        // 2 same-dir trains 10 & 11 stops BEHIND (S4..S5, past old ±8 cap!)
        Train t16317 = mkTrain("16317", "Himsagar Express", "Express", "DAILY");
        Train t12722 = mkTrain("12722", "Dakshin SF Express", "Superfast", "DAILY");
        // 2 same-dir trains 9 & 10 stops AHEAD (S24..S25, past old ±8 cap!)
        Train t12540 = mkTrain("12540", "Yesvantpur SF Express", "Superfast", "DAILY");
        Train t12641 = mkTrain("12641", "Thirukkural SF Express", "Superfast", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<String> codes = inv.getArgument(0);
            List<TrainStation> out = new java.util.ArrayList<>();
            if (codes.contains("S13") || codes.contains("S14")) {
                out.add(mkTs(t17233, mkStation("S14", "Station 14", "NSG5"), 1, LocalTime.of(22, 40), LocalTime.of(22, 41)));
                out.add(mkTs(t17233, mkStation("S13", "Station 13", "NSG5"), 2, LocalTime.of(22, 50), LocalTime.of(22, 51)));
                out.add(mkTs(t12656, mkStation("S13", "Station 13", "NSG5"), 1, LocalTime.of(22, 42), LocalTime.of(22, 43)));
                out.add(mkTs(t12656, mkStation("S12", "Station 12", "NSG5"), 2, LocalTime.of(22, 52), LocalTime.of(22, 53)));
            }
            if (codes.contains("S4") || codes.contains("S5")) {
                out.add(mkTs(t16317, mkStation("S4", "Station 4", "NSG5"), 1, LocalTime.of(22, 35), LocalTime.of(22, 36)));
                out.add(mkTs(t16317, mkStation("S5", "Station 5", "NSG5"), 2, LocalTime.of(22, 45), LocalTime.of(22, 46)));
            }
            if (codes.contains("S3") || codes.contains("S4")) {
                out.add(mkTs(t12722, mkStation("S3", "Station 3", "NSG5"), 1, LocalTime.of(22, 25), LocalTime.of(22, 26)));
                out.add(mkTs(t12722, mkStation("S4", "Station 4", "NSG5"), 2, LocalTime.of(22, 35), LocalTime.of(22, 36)));
            }
            if (codes.contains("S24") || codes.contains("S25")) {
                out.add(mkTs(t12540, mkStation("S24", "Station 24", "NSG5"), 1, LocalTime.of(22, 30), LocalTime.of(22, 31)));
                out.add(mkTs(t12540, mkStation("S25", "Station 25", "NSG5"), 2, LocalTime.of(22, 40), LocalTime.of(22, 41)));
            }
            if (codes.contains("S25") || codes.contains("S26")) {
                out.add(mkTs(t12641, mkStation("S25", "Station 25", "NSG5"), 1, LocalTime.of(22, 35), LocalTime.of(22, 36)));
                out.add(mkTs(t12641, mkStation("S26", "Station 26", "NSG5"), 2, LocalTime.of(22, 45), LocalTime.of(22, 46)));
            }
            return out;
        });

        // Pre-warm all 6 surrounding trains' positions (0 extra calls)
        cacheManager.getCache("train:live").put("17233_current", new TrainLiveStatusDto(
                "17233", "Bhagyanagar Express", "RUNNING", "S14", "Station 14", "S13", "Station 13", 133,
                19.1, 79.4, 55.0, 0.0, 140.0, "Departed from Station 14", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S14", "Station 14", 1, "20:27", "20:28", "22:40", "22:41", 133, "DEPARTED", true, "1"))));
        cacheManager.getCache("train:live").put("12656_current", new TrainLiveStatusDto(
                "12656", "Navjeevan SF Express", "RUNNING", "S13", "Station 13", "S12", "Station 12", 45,
                19.0, 79.4, 65.0, 0.0, 130.0, "Departed from Station 13", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S13", "Station 13", 1, "21:57", "21:58", "22:42", "22:43", 45, "DEPARTED", true, "1"))));
        cacheManager.getCache("train:live").put("16317_current", new TrainLiveStatusDto(
                "16317", "Himsagar Express", "RUNNING", "S4", "Station 4", "S5", "Station 5", 10,
                18.3, 79.4, 60.0, 0.0, 40.0, "Departed from Station 4", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S4", "Station 4", 1, "22:25", "22:26", "22:35", "22:36", 10, "DEPARTED", true, "1"))));
        cacheManager.getCache("train:live").put("12722_current", new TrainLiveStatusDto(
                "12722", "Dakshin SF Express", "RUNNING", "S3", "Station 3", "S4", "Station 4", 15,
                18.2, 79.4, 60.0, 0.0, 30.0, "Departed from Station 3", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S3", "Station 3", 1, "22:10", "22:11", "22:25", "22:26", 15, "DEPARTED", true, "1"))));
        cacheManager.getCache("train:live").put("12540_current", new TrainLiveStatusDto(
                "12540", "Yesvantpur SF Express", "RUNNING", "S24", "Station 24", "S25", "Station 25", 12,
                19.9, 79.4, 65.0, 0.0, 240.0, "Departed from Station 24", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S24", "Station 24", 1, "22:18", "22:19", "22:30", "22:31", 12, "DEPARTED", true, "1"))));
        cacheManager.getCache("train:live").put("12641_current", new TrainLiveStatusDto(
                "12641", "Thirukkural SF Express", "RUNNING", "S25", "Station 25", "S26", "Station 26", 8,
                20.0, 79.4, 70.0, 0.0, 250.0, "Departed from Station 25", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("S25", "Station 25", 1, "22:27", "22:28", "22:35", "22:36", 8, "DEPARTED", true, "1"))));

        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("07732", "S15", 5, null, today, LocalTime.of(22, 45));

        long ahead = dto.trains().stream().filter(t -> "AHEAD".equals(t.relation())).count();
        long behind = dto.trains().stream().filter(t -> "BEHIND".equals(t.relation())).count();
        long opp = dto.trains().stream().filter(t -> "CROSSING".equals(t.relation()) || "CROSSED".equals(t.relation())).count();
        assertTrue(ahead >= 2, "Must expand forward until >=2 AHEAD same-dir trains found, got " + ahead);
        assertTrue(behind >= 2, "Must expand backward until >=2 BEHIND same-dir trains found, got " + behind);
        assertTrue(opp >= 2, "Must keep >=2 OPPOSITE trains, got " + opp);
        // Strictly <= 2 board calls (S14 + S16 right next to S15, NOT distant S3/S25!)
        verify(stationService, times(1)).getStationLiveBoard(eq("S14"), eq(4), eq("ALL"));
        verify(stationService, times(1)).getStationLiveBoard(eq("S16"), eq(4), eq("ALL"));
    }

    @Test
    void dropsFinishedTerminatingTrainAndIncludesYesterdayLateNightTrainAfterMidnight() {
        // Reproduce 12745 screenshot at 12:30 AM Sun (2026-12-27):
        // 1) 22151 (Pune -> KZJ) already reached its final stop KZJ with RailRadar marking status=DEPARTED
        //    -> MUST be dropped (never projected onto KAZIPET JN – PINDLAI!).
        // 2) 12710 (23:53 Sat -> 00:30 Sun, yesterday = todayIst.minusDays(1)) has NO reschedule notice
        //    -> MUST NOT be skipped by the midnight candDate guard!
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate sunToday = LocalDate.of(2026, 12, 27);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("SC", "Secunderabad Jn", 1, LocalTime.of(23, 45), LocalTime.of(23, 45), 1, 1, 1, "STOPPING", true, 17.43, 78.50, 0.0, 60.0),
                new RouteStationDto("MLY", "Maula Ali", 2, LocalTime.of(23, 54), LocalTime.of(23, 55), 1, 1, 1, "STOPPING", true, 17.46, 78.55, 6.0, 60.0),
                new RouteStationDto("CHZ", "Charlapalli", 3, LocalTime.of(0, 2), LocalTime.of(0, 3), 2, 2, 2, "STOPPING", true, 17.47, 78.60, 12.0, 60.0),
                new RouteStationDto("PQL", "Pindlai", 4, LocalTime.of(1, 20), LocalTime.of(1, 21), 2, 2, 2, "STOPPING", true, 17.95, 79.44, 120.0, 60.0),
                new RouteStationDto("KZJ", "Kazipet Jn", 5, LocalTime.of(1, 39), LocalTime.of(1, 40), 2, 2, 2, "STOPPING", true, 17.98, 79.51, 132.0, 60.0)
        );
        when(trainService.getTrainRoute("12745")).thenReturn(new TrainRouteDto(
                "12745", "Manuguru SF Express", "Superfast", "SC", "MUGR", 300, 320, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12745_current", new TrainLiveStatusDto(
                "12745", "Manuguru SF Express", "RUNNING", "MLY", "Maula Ali", "CHZ", "Charlapalli", 34,
                17.46, 78.55, 0.0, 0.0, 6.0, "At Maula Ali", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MLY", "Maula Ali", 2, "23:54", "23:55", "00:28", null, 34, "AT_STATION", true, "2"))
        ));

        Station sPql = mkStation("PQL", "Pindlai", "NSG6");
        Station sKzj = mkStation("KZJ", "Kazipet Jn", "NSG2");
        Station sChz = mkStation("CHZ", "Charlapalli", "NSG3");
        Train t22151 = mkTrain("22151", "Kazipet Weekly SF Express", "Superfast", "DAILY");
        Train t12710 = mkTrain("12710", "Simhapuri SF Express", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t22151, sPql, 1, LocalTime.of(19, 10), LocalTime.of(19, 10)),
                mkTs(t22151, sKzj, 2, LocalTime.of(19, 20), null),
                mkTs(t12710, sChz, 1, LocalTime.of(23, 53), LocalTime.of(23, 55)),
                mkTs(t12710, sKzj, 2, LocalTime.of(1, 10), LocalTime.of(1, 12))
        ));

        // 22151 already arrived at its FINAL stop KZJ, but RailRadar left runStatus="RUNNING" and marked KZJ DEPARTED
        cacheManager.getCache("train:live").put("22151_current", new TrainLiveStatusDto(
                "22151", "Kazipet Weekly SF Express", "RUNNING", "KZJ", "Kazipet Jn", null, null, 271,
                17.98, 79.51, 0.0, 0.0, 1100.0, "Departed from Kazipet Jn", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("PQL", "Pindlai", 1, "19:10", "19:10", "23:41", "23:41", 271, "DEPARTED", false, null),
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 2, "19:20", null, "23:54", null, 274, "DEPARTED", true, "3")
                )
        ));
        when(trainService.getTrainLiveStatus("12710")).thenReturn(new TrainLiveStatusDto(
                "12710", "Simhapuri SF Express", "RUNNING", "CHZ", "Charlapalli", "KZJ", "Kazipet Jn", 5,
                17.47, 78.60, 60.0, 0.0, 12.0, "Departed from Charlapalli", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("CHZ", "Charlapalli", 1, "23:53", "23:55", "23:58", "00:00", 5, "DEPARTED", true, "2"),
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 2, "01:10", "01:12", null, null, 5, "UPCOMING", true, "1", "01:15", "01:17", true)
                )
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12745", "MLY", 5, null, sunToday, LocalTime.of(0, 30));

        assertTrue(dto.trains().stream().noneMatch(t -> "22151".equals(t.trainNumber())),
                "Finished terminating train 22151 must NOT be placed on KAZIPET JN - PINDLAI!");
        CorridorTrainDto simhapuri = dto.trains().stream().filter(t -> "12710".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("AHEAD", simhapuri.relation());
        assertEquals("LIVE_CACHE", simhapuri.dataSource());
        verify(trainService, times(1)).getTrainLiveStatus("12710");
    }

    @Test
    void attachesOffRouteBranchTrainToJunctionSpurWithGeographicSideAndZeroExtraCalls() {
        // Corridor goes North -> South (PDPL -> KZJ). Branch train 12728 is approaching KZJ from Warangal (WL, east/LEFT of southward vector!).
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("PDPL", "Peddapalli", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 1, "STOPPING", true, 18.61, 79.38, 0.0, 60.0),
                new RouteStationDto("JMKT", "Jammikunta", 2, LocalTime.of(10, 30), LocalTime.of(10, 32), 1, 1, 1, "STOPPING", true, 18.29, 79.47, 40.0, 60.0),
                new RouteStationDto("KZJ", "Kazipet Jn", 3, LocalTime.of(11, 0), LocalTime.of(11, 5), 1, 1, 1, "STOPPING", true, 17.98, 79.51, 80.0, 60.0)
        );
        when(trainService.getTrainRoute("12722")).thenReturn(new TrainRouteDto(
                "12722", "Dakshin SF Express", "Superfast", "NZM", "HYB", 1000, 1100, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12722_current", new TrainLiveStatusDto(
                "12722", "Dakshin SF Express", "RUNNING", "JMKT", "Jammikunta", "KZJ", "Kazipet Jn", 0,
                18.29, 79.47, 65.0, 0.0, 40.0, "Departed from Jammikunta", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("JMKT", "Jammikunta", 2, "10:30", "10:32", "10:30", "10:32", 0, "DEPARTED", true, "1"))
        ));

        Station sKzj = mkStation("KZJ", "Kazipet Jn", "NSG2");
        Station sWl = new Station();
        sWl.setStationCode("WL");
        sWl.setStationName("Warangal");
        sWl.setLatitude(17.97);
        sWl.setLongitude(79.60); // East of KZJ (17.98, 79.51) -> LEFT side when facing South!
        Station sBza = new Station();
        sBza.setStationCode("DKJ");
        sBza.setStationName("Dornakal");
        sBza.setLatitude(17.45);
        sBza.setLongitude(80.15); // Also East (LEFT side) of KZJ -> MUST get its own separate spur!
        Train t12728 = mkTrain("12728", "Godavari SF Express", "Superfast", "DAILY");
        Train t17010 = mkTrain("17010", "Dornakal Link Exp", "Express", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12728, sKzj, 2, LocalTime.of(10, 50), LocalTime.of(10, 55)),
                mkTs(t17010, sKzj, 1, LocalTime.of(10, 35), LocalTime.of(10, 40))
        ));
        cacheManager.getCache("train:live").put("12728_current", new TrainLiveStatusDto(
                "12728", "Godavari SF Express", "RUNNING", "WL", "Warangal", "KZJ", "Kazipet Jn", 15,
                17.97, 79.60, 55.0, 0.0, 500.0, "At Warangal", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("WL", "Warangal", 1, "10:25", "10:27", "10:40", null, 15, "AT_STATION", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 2, "10:50", "10:55", null, null, 15, "UPCOMING", true, "2", "11:05", "11:10", true)
                )
        ));
        cacheManager.getCache("train:live").put("17010_current", new TrainLiveStatusDto(
                "17010", "Dornakal Link Exp", "RUNNING", "DKJ", "Dornakal", null, null, 10,
                17.45, 80.15, 50.0, 0.0, 120.0, "At Dornakal", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 1, "10:15", "10:20", "10:25", "10:30", 10, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("DKJ", "Dornakal", 2, "10:55", "10:57", "11:05", null, 10, "AT_STATION", true, "2")
                )
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of(sWl, sBza));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12722", "JMKT", 5, null, today, LocalTime.of(10, 42));

        // Two distinct branch lines on the same LEFT side -> 2 separate spurs (never merged!)
        assertEquals(2, dto.branches().size());
        TrainCorridorDto.CorridorBranchDto br = dto.branches().stream()
                .filter(b -> "WL".equals(b.towardStationCode())).findFirst().orElseThrow();
        assertEquals("KZJ", br.junctionCode());
        assertEquals("Warangal side", br.branchLabel());
        assertEquals("LEFT", br.side());
        assertEquals(1, br.trains().size());
        assertEquals("12728", br.trains().get(0).trainNumber());
        assertEquals("INBOUND", br.trains().get(0).branchDirection());
        assertEquals("WL", br.trains().get(0).stationCode());
        // Text-only merge ETA hint at KZJ (12728 exp 11:05 vs 12722 sch 11:00 => 5m after you)
        assertEquals("Arr KZJ 5m after you", br.trains().get(0).mergeEtaNote());

        TrainCorridorDto.CorridorBranchDto br2 = dto.branches().stream()
                .filter(b -> "DKJ".equals(b.towardStationCode())).findFirst().orElseThrow();
        assertEquals("Dornakal side", br2.branchLabel());
        assertEquals("LEFT", br2.side());
        assertEquals("OUTBOUND", br2.trains().get(0).branchDirection());
        assertNull(br2.trains().get(0).mergeEtaNote());
    }

    @Test
    void mergesBypassRouteAtCabinLikeKzjtInsteadOfRequiringNsgJunction() {
        // Your train goes WL -> KZJT -> HSP -> MCI (bypasses KZJ completely!).
        // Another train is at KZJ heading KZJ -> KZJT -> HSP -> MCI.
        // Common merge point MUST be KZJT (Kazipet Town, NSG5/6 interior stop), NOT KZJ!
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("WL", "Warangal", 1, LocalTime.of(9, 45), LocalTime.of(9, 47), 1, 1, 1, "STOPPING", true, 17.97, 79.60, 0.0, 60.0),
                new RouteStationDto("KZJT", "Kazipet Town", 2, LocalTime.of(10, 5), LocalTime.of(10, 5), 1, 1, 1, "PASS_THROUGH", false, 17.99, 79.52, 12.0, 60.0),
                new RouteStationDto("HSP", "Hasanparti Road", 3, LocalTime.of(10, 20), LocalTime.of(10, 20), 1, 1, 1, "PASS_THROUGH", false, 18.06, 79.50, 24.0, 60.0),
                new RouteStationDto("MCI", "Mancheral", 4, LocalTime.of(11, 30), LocalTime.of(11, 32), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 110.0, 60.0)
        );
        when(trainService.getTrainRoute("12615")).thenReturn(new TrainRouteDto(
                "12615", "Grand Trunk Express", "Superfast", "MAS", "NDLS", 1200, 1300, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12615_current", new TrainLiveStatusDto(
                "12615", "Grand Trunk Express", "RUNNING", "WL", "Warangal", "KZJT", "Kazipet Town", 0,
                17.97, 79.60, 60.0, 0.0, 0.0, "Departed from Warangal", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("WL", "Warangal", 1, "09:45", "09:47", "09:45", "09:47", 0, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("KZJT", "Kazipet Town", 2, "10:05", "10:05", null, null, 0, "UPCOMING", false, null, "10:05", "10:05", true)
                )
        ));

        Station sKzjt = mkStation("KZJT", "Kazipet Town", "NSG6");
        Station sKzj = new Station();
        sKzj.setStationCode("KZJ");
        sKzj.setStationName("Kazipet Jn");
        sKzj.setLatitude(17.98);
        sKzj.setLongitude(79.50);
        Train t12723 = mkTrain("12723", "Telangana Express", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12723, sKzjt, 2, LocalTime.of(10, 12), LocalTime.of(10, 12))
        ));
        cacheManager.getCache("train:live").put("12723_current", new TrainLiveStatusDto(
                "12723", "Telangana Express", "RUNNING", "KZJ", "Kazipet Jn", "KZJT", "Kazipet Town", 0,
                17.98, 79.50, 0.0, 0.0, 150.0, "At Kazipet Jn", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("KZJ", "Kazipet Jn", 1, "09:58", "10:00", "09:58", null, 0, "AT_STATION", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("KZJT", "Kazipet Town", 2, "10:12", "10:12", null, null, 0, "UPCOMING", false, null, "10:12", "10:12", true)
                )
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of(sKzj));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12615", "WL", 5, null, today, LocalTime.of(9, 55));

        assertEquals(1, dto.branches().size());
        TrainCorridorDto.CorridorBranchDto br = dto.branches().get(0);
        assertEquals("KZJT", br.junctionCode());
        assertEquals("Kazipet side", br.branchLabel());
        assertEquals("12723", br.trains().get(0).trainNumber());
        assertEquals("INBOUND", br.trains().get(0).branchDirection());
        assertEquals("Arr KZJT 7m after you", br.trains().get(0).mergeEtaNote());
    }

    @Test
    void doesNotDrawFakeBranchForMainlineTrainBeyondWindowEdgeAndAnchorsAtCurrentJunctionRu() {
        // 1) Reproduce 12656 bug: train at MJRI (past window top edge BUX -> TAE -> CD) MUST NOT appear as a fake
        //    "Bhandak side" branch at interior station TAE!
        // 2) Reproduce 17249 at Renigunta Jn (RU): parked at RU (NSG3), with TPTY (NSG1) 2 stops behind!
        //    chooseDualHubs MUST anchor directly on RU (NOT skip it for TPTY!), bonus-peek warm RU Live Board
        //    cache (17622 & 12163), AND render real structural junction tracks for RU (e.g. Koduru + Arakkonam sides)!
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live", "live-station");

        LocalDate today = LocalDate.of(2026, 12, 27);
        List<RouteStationDto> ruStops = List.of(
                new RouteStationDto("TPTY", "Tirupati", 1, LocalTime.of(23, 47), LocalTime.of(23, 50), 1, 1, 1, "STOPPING", true, 13.63, 79.42, 0.0, 60.0),
                new RouteStationDto("TCNR", "Tiruchanur", 2, LocalTime.of(23, 55), LocalTime.of(23, 56), 1, 1, 1, "PASS_THROUGH", false, 13.61, 79.45, 6.9, 60.0),
                new RouteStationDto("RU", "Renigunta Jn", 3, LocalTime.of(0, 5), LocalTime.of(0, 10), 2, 2, 2, "STOPPING", true, 13.65, 79.51, 9.8, 60.0),
                new RouteStationDto("YPD", "Yerpedu", 4, LocalTime.of(0, 20), LocalTime.of(0, 21), 2, 2, 2, "PASS_THROUGH", false, 13.69, 79.59, 19.6, 60.0),
                new RouteStationDto("KHT", "Sri Kalahasti", 5, LocalTime.of(0, 35), LocalTime.of(0, 37), 2, 2, 2, "STOPPING", true, 13.75, 79.70, 33.0, 60.0)
        );
        when(trainService.getTrainRoute("17249")).thenReturn(new TrainRouteDto(
                "17249", "Kakinada Town Express", "Mail/Express", "TPTY", "CCT", 600, 650, "DAILY", null, ruStops
        ));
        cacheManager.getCache("train:live").put("17249_current", new TrainLiveStatusDto(
                "17249", "Kakinada Town Express", "RUNNING", "RU", "Renigunta Jn", "YPD", "Yerpedu", 153,
                13.65, 79.51, 0.0, 0.0, 9.8, "At Renigunta Jn", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RU", "Renigunta Jn", 3, "23:03", "23:05", "01:38", null, 153, "AT_STATION", true, "2"))
        ));

        Station sTpty = mkStation("TPTY", "Tirupati", "NSG1");
        Station sRu = mkStation("RU", "Renigunta Jn", "NSG3");
        Station sYpd = mkStation("YPD", "Yerpedu", "NSG6");
        Station sKht = mkStation("KHT", "Sri Kalahasti", "NSG4");
        Train t12656 = mkTrain("12656", "Navjeevan SF Express", "Superfast", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12656, sTpty, 1, LocalTime.of(1, 0), LocalTime.of(1, 5)),
                mkTs(t12656, sRu, 2, LocalTime.of(1, 20), LocalTime.of(1, 25)),
                mkTs(t12656, sYpd, 3, LocalTime.of(1, 35), LocalTime.of(1, 35)),
                mkTs(t12656, sKht, 4, LocalTime.of(1, 50), LocalTime.of(1, 52))
        ));
        // 12656 is 1 stop past KHT (top edge!), NOT a side branch at YPD!
        cacheManager.getCache("train:live").put("12656_current", new TrainLiveStatusDto(
                "12656", "Navjeevan SF Express", "RUNNING", "GDR", "Gudur Jn", null, null, 20,
                14.15, 79.85, 70.0, 0.0, 90.0, "At Gudur Jn", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("YPD", "Yerpedu", 3, "01:35", "01:35", null, null, 20, "UPCOMING", false, null),
                        new TrainLiveStatusDto.StationStatusDto("KHT", "Sri Kalahasti", 4, "01:50", "01:52", null, null, 20, "UPCOMING", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("GDR", "Gudur Jn", 5, "02:30", "02:35", "02:50", null, 20, "AT_STATION", true, "2")
                )
        ));
        // Warm RU live-station cache has 17622 & 12163 AT_STATION right next to 17249
        cacheManager.getCache("live-station").put("RU:4", new com.example.railtracker.dto.LiveStationBoardResponse(
                new com.example.railtracker.dto.LiveStationBoardResponse.StationInfo("RU", "Renigunta Jn", "Renigunta", 13.65, 79.51),
                new com.example.railtracker.dto.LiveStationBoardResponse.WindowInfo("01:00", "05:00", 4),
                List.of(
                        new com.example.railtracker.dto.LiveStationBoardResponse.LiveStationBoardTrain(
                                "17622", "Chhatrapati Sambhajanagar Weekly", "Mail/Express",
                                new com.example.railtracker.dto.LiveStationBoardResponse.StationCodeName("TPTY", "Tirupati"),
                                new com.example.railtracker.dto.LiveStationBoardResponse.StationCodeName("CPSN", "CPSN"),
                                com.example.railtracker.dto.StationPassType.STOPPING, "23:16", "23:18",
                                "2026-12-27T01:41:00+05:30", "2026-12-27T01:43:00+05:30", 145, "1",
                                com.example.railtracker.dto.StationTrainLiveStatus.AT_STATION, "Daily",
                                "2026-12-27T01:41:00+05:30", null, "2026-12-26", "ICF"),
                        new com.example.railtracker.dto.LiveStationBoardResponse.LiveStationBoardTrain(
                                "12163", "MGR Chennai Central SF Express", "Superfast",
                                new com.example.railtracker.dto.LiveStationBoardResponse.StationCodeName("LTT", "Mumbai LTT"),
                                new com.example.railtracker.dto.LiveStationBoardResponse.StationCodeName("MAS", "Chennai"),
                                com.example.railtracker.dto.StationPassType.STOPPING, "12:55", "13:00",
                                "2026-12-27T01:39:00+05:30", "2026-12-27T01:44:00+05:30", 764, "5",
                                com.example.railtracker.dto.StationTrainLiveStatus.AT_STATION, "Daily",
                                "2026-12-27T01:39:00+05:30", null, "2026-12-25", "ICF")
                )
        ));
        // Real DB structural adjacency for RU: Koduru (KOU, NW) + Arakkonam (AJJ, SE)
        when(tsRepo.findJunctionAdjacentStations(anyCollection())).thenReturn(List.of(
                new Object[]{"RU", "KOU", "Koduru", 13.95, 79.35, 18L},
                new Object[]{"RU", "AJJ", "Arakkonam Jn", 13.08, 79.67, 25L}
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("17249", "RU", 5, null, today, LocalTime.of(1, 41));

        // 1) Anchored DIRECTLY on RU (NOT skipped for TPTY!)
        assertEquals("RU", dto.focalHubCode());
        // 2) Both warm RU AT_STATION trains (17622, 12163) included with 0 extra board calls!
        assertTrue(dto.trains().stream().anyMatch(t -> "17622".equals(t.trainNumber())));
        assertTrue(dto.trains().stream().anyMatch(t -> "12163".equals(t.trainNumber())));
        verify(stationService, never()).getStationLiveBoard(eq("RU"), eq(4), eq("ALL"));
        // 3) NO fake branch named "Sri Kalahasti side" for mainline 12656!
        assertTrue(dto.branches().stream().noneMatch(b -> "KHT".equals(b.towardStationCode())),
                "Must NEVER turn mainline train 12656 past top edge KHT into a fake branch at YPD!");
        // 4) Real structural junction branches rendered for RU even with 0 live branch trains!
        assertTrue(dto.branches().stream().anyMatch(b -> "RU".equals(b.junctionCode()) && "KOU".equals(b.towardStationCode())));
        assertTrue(dto.branches().stream().anyMatch(b -> "RU".equals(b.junctionCode()) && "AJJ".equals(b.towardStationCode())));
    }

    @Test
    void remembersObservedDelayFor6HoursAndReservesDedicatedSlotForOverdueTrainOnBusyCorridor() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("BPA", "Belampalli", 1, LocalTime.of(18, 0), LocalTime.of(18, 2), 1, 1, 1, "STOPPING", true, 19.07, 79.49, 0.0, 60.0),
                new RouteStationDto("MCI", "Mancheral", 2, LocalTime.of(18, 20), LocalTime.of(18, 22), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 19.7, 60.0),
                new RouteStationDto("RDM", "Ramgundam", 3, LocalTime.of(18, 40), LocalTime.of(18, 42), 1, 1, 1, "STOPPING", true, 18.75, 79.49, 33.5, 60.0)
        );
        when(trainService.getTrainRoute("12722")).thenReturn(new TrainRouteDto(
                "12722", "Dakshin SF Express", "Superfast", "NZM", "HYB", 1000, 1100, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12722_current", new TrainLiveStatusDto(
                "12722", "Dakshin SF Express", "RUNNING", "MCI", "Mancheral", "RDM", "Ramgundam", 0,
                18.87, 79.44, 65.0, 0.0, 19.7, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "18:20", "18:22", "18:20", null, 0, "AT_STATION", true, "2"))
        ));

        Station sBpa = mkStation("BPA", "Belampalli", "NSG5");
        Station sMci = mkStation("MCI", "Mancheral", "NSG4");
        Station sRdm = mkStation("RDM", "Ramgundam", "NSG4");

        List<TrainStation> rows = new java.util.ArrayList<>();
        // 8 competing on-time trains (filling all normal slots!)
        for (int i = 0; i < 8; i++) {
            Train ot = mkTrain(String.valueOf(12900 + i), "OnTime Exp " + i, "Express", "DAILY");
            rows.add(mkTs(ot, sBpa, 1, LocalTime.of(18, 10 + i), LocalTime.of(18, 11 + i)));
            rows.add(mkTs(ot, sMci, 2, LocalTime.of(18, 30 + i), LocalTime.of(18, 31 + i)));
        }
        // 1) Un-rescheduled 10h late train (12163, sch 08:20 today -> 18:20 now) known from 6h delay memory!
        Train t12163 = mkTrain("12163", "MGR Chennai Central SF", "Superfast", "DAILY");
        rows.add(mkTs(t12163, sBpa, 1, LocalTime.of(8, 5), LocalTime.of(8, 7)));
        rows.add(mkTs(t12163, sMci, 2, LocalTime.of(8, 20), LocalTime.of(8, 22)));
        // 2) Brand-new un-rescheduled 3h overdue stopping train (17405, sch 15:20 today -> 3h overdue!)
        Train t17405 = mkTrain("17405", "Krishna Express", "Express", "DAILY");
        rows.add(mkTs(t17405, sMci, 1, LocalTime.of(15, 20), LocalTime.of(15, 22)));
        rows.add(mkTs(t17405, sRdm, 2, LocalTime.of(15, 40), LocalTime.of(15, 42)));

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(rows);
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        when(trainService.getTrainLiveStatus("12163")).thenReturn(new TrainLiveStatusDto(
                "12163", "MGR Chennai Central SF", "RUNNING", "MCI", "Mancheral", "RDM", "Ramgundam", 600,
                18.87, 79.44, 0.0, 0.0, 900.0, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "08:20", "08:22", "18:20", null, 600, "AT_STATION", true, "3"))
        ));
        when(trainService.getTrainLiveStatus("17405")).thenReturn(new TrainLiveStatusDto(
                "17405", "Krishna Express", "RUNNING", "RDM", "Ramgundam", null, null, 180,
                18.75, 79.49, 0.0, 0.0, 600.0, "At Ramgundam", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RDM", "Ramgundam", 2, "15:40", "15:42", "18:40", null, 180, "AT_STATION", true, "1"))
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        // Simulate 12163 delay (600m) observed hours earlier (2-min train:live cache already expired!)
        svc.recordObservedDelay("12163", today.toString(), 600);

        TrainCorridorDto dto = svc.getTrainCorridor("12722", "MCI", 5, null, today, LocalTime.of(18, 22));

        // Both caught with <= 18 total probes & 0 extra API calls!
        verify(trainService, atMost(18)).getTrainLiveStatus(anyString());
        assertTrue(dto.trains().stream().anyMatch(t -> "12163".equals(t.trainNumber()) && "LIVE_CACHE".equals(t.dataSource())),
                "6h delay memory must promote 10h-late un-rescheduled 12163 into active live probes!");
        assertTrue(dto.trains().stream().anyMatch(t -> "17405".equals(t.trainNumber()) && "LIVE_CACHE".equals(t.dataSource())),
                "Pass 1B dedicated slot must probe closest >90m overdue stopping train 17405 even on busy corridor!");
    }

    @Test
    void breaksHubBoardTiesByTimestampAdvancesStaleDepartedAheadPreservesBehindAndOppositeAndDrawsExpandedJunction() {
        // Reproduces 17033 at RGPM (10 km to RDM) at 11:46 AM IST with dual boards [PDPL (behind), RDM (ahead)].
        // Verifies:
        //  1) Same-dir 12213 DEPARTED on BOTH PDPL (-22m) and RDM (-8m) -> RDM (-8m) wins -> HUB_LIVE AHEAD!
        //  2) Opposite 12724 DEPARTED on BOTH RDM (-26m) and PDPL (-10m) -> PDPL (-10m) wins -> HUB_LIVE CROSSED!
        //  3) Same-dir 22691 delayed +30m, stale DEPARTED at PDPL (-81m), unprobed -> advances along sharedStops
        //     to SKZR (AHEAD) and falls through to SCHEDULE_EST shifted by +30m instead of vanishing!
        //  4) Same-dir 12649 behind at PDPL -> stays BEHIND!
        //  5) Terminating 17999 with stale DEPARTED at PDPL -> still dropped (never resurrected as EST)!
        //  6) Expanded major hub BPQ (outside initWindowCodes ±5) -> still renders real structural DB junction spurs!
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(11, 46);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("KOLR", "Kolnur", 1, LocalTime.of(10, 39), LocalTime.of(10, 40), 1, 1, 1, "STOPPING", true, 18.50, 79.40, 209.2, 60.0),
                new RouteStationDto("PDPL", "Peddapalli", 2, LocalTime.of(10, 49), LocalTime.of(10, 50), 1, 1, 1, "STOPPING", true, 18.61, 79.38, 222.9, 60.0),
                new RouteStationDto("RGPM", "Raghavapuram", 3, LocalTime.of(10, 56), LocalTime.of(10, 56), 1, 1, 0, "PASS_THROUGH", false, 18.68, 79.42, 230.7, 60.0),
                new RouteStationDto("RDM", "Ramgundam", 4, LocalTime.of(11, 4), LocalTime.of(11, 5), 1, 1, 1, "STOPPING", true, 18.75, 79.49, 240.5, 60.0),
                new RouteStationDto("MCI", "Mancheral", 5, LocalTime.of(11, 24), LocalTime.of(11, 25), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 254.3, 60.0),
                new RouteStationDto("BPA", "Belampalli", 6, LocalTime.of(12, 29), LocalTime.of(12, 30), 1, 1, 1, "STOPPING", true, 19.07, 79.49, 274.0, 60.0),
                new RouteStationDto("SKZR", "Sirpur Kaghaznagar", 7, LocalTime.of(13, 29), LocalTime.of(13, 30), 1, 1, 1, "STOPPING", true, 19.34, 79.48, 312.7, 60.0),
                new RouteStationDto("MAGH", "Manikgarh", 8, LocalTime.of(14, 49), LocalTime.of(14, 50), 1, 1, 1, "STOPPING", true, 19.77, 79.33, 372.9, 60.0),
                new RouteStationDto("BPQ", "Balharshah", 9, LocalTime.of(15, 45), null, 1, 1, 0, "STOPPING", true, 19.84, 79.35, 382.6, 60.0)
        );
        when(trainService.getTrainRoute("17033")).thenReturn(new TrainRouteDto(
                "17033", "Singareni MEMU Express", "MEMU", "BDCR", "BPQ", 382, 420, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17033_current", new TrainLiveStatusDto(
                "17033", "Singareni MEMU Express", "RUNNING", "RGPM", "Raghavapuram", "RDM", "Ramgundam", 39,
                18.68, 79.42, 0.0, 0.0, 230.7, "At Raghavapuram", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RGPM", "Raghavapuram", 3, "10:56", "10:56", "11:35", null, 39, "AT_STATION", true, null))
        ));

        Station sKolr = mkStation("KOLR", "Kolnur", "NSG5");
        Station sPdpl = mkStation("PDPL", "Peddapalli", "NSG3");
        Station sRdm = mkStation("RDM", "Ramgundam", "NSG3");
        Station sMci = mkStation("MCI", "Mancheral", "NSG4");
        Station sSkzr = mkStation("SKZR", "Sirpur Kaghaznagar", "NSG4");
        Station sBpq = mkStation("BPQ", "Balharshah", "NSG2");

        Train t12213 = mkTrain("12213", "AC Duronto", "Duronto", "DAILY");
        Train t12724 = mkTrain("12724", "Telangana Down", "Superfast", "DAILY");
        Train t22691 = mkTrain("22691", "Rajdhani", "Rajdhani", "DAILY");
        Train t12649 = mkTrain("12649", "Karnataka SK", "Superfast", "DAILY");
        Train t17999 = mkTrain("17999", "Terminating Local", "Passenger", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12213, sPdpl, 1, LocalTime.of(11, 24), LocalTime.of(11, 24)),
                mkTs(t12213, sRdm, 2, LocalTime.of(11, 38), LocalTime.of(11, 38)),
                mkTs(t12213, sMci, 3, LocalTime.of(11, 49), LocalTime.of(11, 49)),
                mkTs(t12724, sRdm, 1, LocalTime.of(11, 20), LocalTime.of(11, 20)),
                mkTs(t12724, sPdpl, 2, LocalTime.of(11, 36), LocalTime.of(11, 36)),
                mkTs(t22691, sPdpl, 1, LocalTime.of(9, 55), LocalTime.of(9, 55)),
                mkTs(t22691, sSkzr, 2, LocalTime.of(11, 15), LocalTime.of(11, 15)),
                mkTs(t22691, sBpq, 3, LocalTime.of(12, 10), LocalTime.of(12, 15)),
                mkTs(t12649, sKolr, 1, LocalTime.of(11, 20), LocalTime.of(11, 21)),
                mkTs(t12649, sPdpl, 2, LocalTime.of(11, 36), LocalTime.of(11, 36)),
                mkTs(t17999, sKolr, 1, LocalTime.of(10, 50), LocalTime.of(10, 51)),
                mkTs(t17999, sPdpl, 2, LocalTime.of(11, 10), null)
        ));

        when(stationService.getStationLiveBoard(eq("PDPL"), eq(4), eq("ALL"))).thenReturn(List.of(
                // 12213 departed PDPL 22m ago (older!)
                new StationBoardTrainDto("12213", "AC Duronto", "Duronto", "DAILY", "YPR", "DEE",
                        LocalTime.of(11, 24), LocalTime.of(11, 24), LocalTime.of(11, 24), LocalTime.of(11, 24), 0, "PASS_THROUGH", false, "DEPARTED", 1, 1, "1", "LHB"),
                // 12724 opposite departed PDPL 10m ago (newer than RDM -26m!)
                new StationBoardTrainDto("12724", "Telangana Down", "Superfast", "DAILY", "NDLS", "HYB",
                        LocalTime.of(11, 36), LocalTime.of(11, 36), LocalTime.of(11, 36), LocalTime.of(11, 36), 0, "PASS_THROUGH", false, "DEPARTED", 1, 1, "2", "LHB"),
                // 22691 delayed +30m, stale departed PDPL 81m ago (10:25 AM)
                new StationBoardTrainDto("22691", "Rajdhani", "Rajdhani", "DAILY", "SBC", "NZM",
                        LocalTime.of(9, 55), LocalTime.of(9, 55), LocalTime.of(10, 25), LocalTime.of(10, 25), 30, "PASS_THROUGH", false, "DEPARTED", 1, 1, "1", "LHB"),
                // 17999 terminates at PDPL, departed 36m ago -> MUST stay dropped!
                new StationBoardTrainDto("17999", "Terminating Local", "Passenger", "DAILY", "KZJ", "PDPL",
                        LocalTime.of(11, 10), null, LocalTime.of(11, 10), null, 0, "STOPPING", true, "DEPARTED", 1, 1, "3", "ICF")
        ));
        when(stationService.getStationLiveBoard(eq("RDM"), eq(4), eq("ALL"))).thenReturn(List.of(
                // 12213 departed RDM 8m ago (NEWER than PDPL -22m!) -> MUST win tie-breaker!
                new StationBoardTrainDto("12213", "AC Duronto", "Duronto", "DAILY", "YPR", "DEE",
                        LocalTime.of(11, 38), LocalTime.of(11, 38), LocalTime.of(11, 38), LocalTime.of(11, 38), 0, "PASS_THROUGH", false, "DEPARTED", 1, 1, "1", "LHB"),
                // 12724 opposite departed RDM 26m ago (OLDER than PDPL -10m!) -> PDPL MUST win!
                new StationBoardTrainDto("12724", "Telangana Down", "Superfast", "DAILY", "NDLS", "HYB",
                        LocalTime.of(11, 20), LocalTime.of(11, 20), LocalTime.of(11, 20), LocalTime.of(11, 20), 0, "PASS_THROUGH", false, "DEPARTED", 1, 1, "2", "LHB")
        ));
        // Live probes unavailable (simulates timeout/quota) so tie-breaker + EST fallback are exercised directly
        when(trainService.getTrainLiveStatus(anyString())).thenReturn(null);
        // Simulate BPQ (expanded hub!) structural DB adjacency: Wardha (WR) + Majri (MJRI)
        when(tsRepo.findJunctionAdjacentStations(anyCollection())).thenReturn(List.<Object[]>of(
                new Object[]{"BPQ", "WR", "Wardha Jn", 20.74, 78.60, 22L}
        ));
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        // Use small radius=2 so initWindowStops = [KOLR, PDPL, RGPM, RDM, MCI] and BPQ is STRICTLY outside initWindowCodes!
        TrainCorridorDto dto = svc.getTrainCorridor("17033", "RGPM", 2, null, today, now);

        CorridorTrainDto duronto = dto.trains().stream().filter(t -> "12213".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("AHEAD", duronto.relation());
        assertEquals("HUB_LIVE", duronto.dataSource());
        assertEquals("RDM", duronto.trackStationCode(), "RDM (-8m) must beat older PDPL (-22m) for northbound 12213!");

        CorridorTrainDto telanganaDown = dto.trains().stream().filter(t -> "12724".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals(-1, telanganaDown.directionSign());
        assertEquals("CROSSED", telanganaDown.relation());
        assertEquals("HUB_LIVE", telanganaDown.dataSource());
        assertEquals("PDPL", telanganaDown.trackStationCode(), "PDPL (-10m) must beat older RDM (-26m) for southbound 12724!");

        CorridorTrainDto rajdhani = dto.trains().stream().filter(t -> "22691".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("AHEAD", rajdhani.relation());
        assertEquals("SCHEDULE_EST", rajdhani.dataSource());
        assertEquals("SKZR", rajdhani.trackStationCode(), "Delayed +30m 22691 must advance to SKZR (11:45 AM), not vanish!");

        CorridorTrainDto karnataka = dto.trains().stream().filter(t -> "12649".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("BEHIND", karnataka.relation());

        assertTrue(dto.trains().stream().noneMatch(t -> "17999".equals(t.trainNumber())),
                "Terminating train with stale DEPARTED at PDPL must stay dropped!");

        // Expanded major junction BPQ (outside initWindowCodes ±2) still gets its real structural DB spur!
        assertTrue(dto.branches().stream().anyMatch(b -> "BPQ".equals(b.junctionCode()) && "WR".equals(b.towardStationCode())),
                "Expanded major junction BPQ must render structural junction branch lines!");
    }

    @Test
    void probesStaleDepartedAheadTrainBeforeExcessBehindTrains() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(11, 46);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("KOLR", "Kolnur", 1, LocalTime.of(10, 39), LocalTime.of(10, 40), 1, 1, 1, "STOPPING", true, 18.50, 79.40, 209.2, 60.0),
                new RouteStationDto("PDPL", "Peddapalli", 2, LocalTime.of(10, 49), LocalTime.of(10, 50), 1, 1, 1, "STOPPING", true, 18.61, 79.38, 222.9, 60.0),
                new RouteStationDto("RGPM", "Raghavapuram", 3, LocalTime.of(10, 56), LocalTime.of(10, 56), 1, 1, 0, "PASS_THROUGH", false, 18.68, 79.42, 230.7, 60.0),
                new RouteStationDto("RDM", "Ramgundam", 4, LocalTime.of(11, 4), LocalTime.of(11, 5), 1, 1, 1, "STOPPING", true, 18.75, 79.49, 240.5, 60.0),
                new RouteStationDto("SKZR", "Sirpur Kaghaznagar", 5, LocalTime.of(13, 29), LocalTime.of(13, 30), 1, 1, 1, "STOPPING", true, 19.34, 79.48, 312.7, 60.0)
        );
        when(trainService.getTrainRoute("17033")).thenReturn(new TrainRouteDto(
                "17033", "Singareni MEMU Express", "MEMU", "BDCR", "BPQ", 382, 420, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17033_current", new TrainLiveStatusDto(
                "17033", "Singareni MEMU Express", "RUNNING", "RGPM", "Raghavapuram", "RDM", "Ramgundam", 39,
                18.68, 79.42, 0.0, 0.0, 230.7, "At Raghavapuram", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RGPM", "Raghavapuram", 3, "10:56", "10:56", "11:35", null, 39, "AT_STATION", true, null))
        ));

        Station sKolr = mkStation("KOLR", "Kolnur", "NSG5");
        Station sPdpl = mkStation("PDPL", "Peddapalli", "NSG3");
        Station sRdm = mkStation("RDM", "Ramgundam", "NSG3");
        Station sSkzr = mkStation("SKZR", "Sirpur Kaghaznagar", "NSG4");

        List<TrainStation> rows = new java.util.ArrayList<>();
        // 10 competing behind trains right at KOLR->PDPL (would starve an un-fixed stale PDPL row!)
        for (int i = 0; i < 10; i++) {
            Train bh = mkTrain(String.valueOf(12800 + i), "Behind Exp " + i, "Express", "DAILY");
            rows.add(mkTs(bh, sKolr, 1, LocalTime.of(11, 30 + (i % 5)), LocalTime.of(11, 31 + (i % 5))));
            rows.add(mkTs(bh, sPdpl, 2, LocalTime.of(11, 40 + (i % 5)), LocalTime.of(11, 41 + (i % 5))));
        }
        // Stale DEPARTED PDPL (-81m, +30m late) train 22691 whose real schedule puts it at SKZR right now (11:45 AM)!
        Train t22691 = mkTrain("22691", "Rajdhani", "Rajdhani", "DAILY");
        rows.add(mkTs(t22691, sPdpl, 1, LocalTime.of(9, 55), LocalTime.of(9, 55)));
        rows.add(mkTs(t22691, sSkzr, 2, LocalTime.of(11, 15), LocalTime.of(11, 15)));

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(rows);
        when(stationService.getStationLiveBoard(eq("PDPL"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("22691", "Rajdhani", "Rajdhani", "DAILY", "SBC", "NZM",
                        LocalTime.of(9, 55), LocalTime.of(9, 55), LocalTime.of(10, 25), LocalTime.of(10, 25), 30, "PASS_THROUGH", false, "DEPARTED", 1, 1, "1", "LHB")
        ));
        when(stationService.getStationLiveBoard(eq("RDM"), eq(4), eq("ALL"))).thenReturn(List.of());
        when(trainService.getTrainLiveStatus("22691")).thenReturn(new TrainLiveStatusDto(
                "22691", "Rajdhani", "RUNNING", "SKZR", "Sirpur Kaghaznagar", null, null, 30,
                19.34, 79.48, 0.0, 0.0, 312.7, "At Sirpur Kaghaznagar", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("SKZR", "Sirpur Kaghaznagar", 2, "11:15", "11:15", "11:45", null, 30, "AT_STATION", true, "1"))
        ));
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("17033", "RGPM", 4, null, today, now);

        verify(trainService, times(1)).getTrainLiveStatus("22691");
        verify(trainService, atMost(18)).getTrainLiveStatus(anyString());
        CorridorTrainDto raj = dto.trains().stream().filter(t -> "22691".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("AHEAD", raj.relation());
        assertEquals("LIVE_CACHE", raj.dataSource());
        assertEquals("SKZR", raj.trackStationCode());
    }

    @Test
    void observedDelaySentinelOverridesWildcardAndEstHandlesMidnightWeeklyRollover() {
        // 1) A hub board writes wildcard 12951@* = 480m; live probe later confirms 12951 on 2026-12-27 is on time (0m).
        //    The 0 sentinel on 12951@2026-12-27 must override @* so today's run is NOT falsely shifted +480m!
        // 2) Weekly Saturday train 12194 scheduled at RDM 23:40 Sat + 30m delayed (00:10 Sun) viewed at 00:05 Sun
        //    must check SAT (origin/scheduled day), NOT SUN, and appear as SCHEDULE_EST instead of disappearing!
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate sun = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(0, 5);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("PDPL", "Peddapalli", 1, LocalTime.of(23, 25), LocalTime.of(23, 26), 1, 1, 1, "STOPPING", true, 18.61, 79.38, 222.9, 60.0),
                new RouteStationDto("RDM", "Ramgundam", 2, LocalTime.of(23, 45), LocalTime.of(23, 46), 1, 1, 1, "STOPPING", true, 18.75, 79.49, 240.5, 60.0),
                new RouteStationDto("MCI", "Mancheral", 3, LocalTime.of(0, 5), LocalTime.of(0, 6), 2, 2, 1, "STOPPING", true, 18.87, 79.44, 254.3, 60.0)
        );
        when(trainService.getTrainRoute("17033")).thenReturn(new TrainRouteDto(
                "17033", "Test Exp", "Express", "PDPL", "MCI", 31, 40, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("17033_current", new TrainLiveStatusDto(
                "17033", "Test Exp", "AT_STATION", "RDM", "Ramgundam", "MCI", "Mancheral", 0,
                18.75, 79.49, 0.0, 0.0, 240.5, "At Ramgundam", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("RDM", "Ramgundam", 2, "23:45", "23:46", "23:45", null, 0, "AT_STATION", true, "1"))
        ));

        Station sPdpl = mkStation("PDPL", "Peddapalli", "NSG3");
        Station sRdm = mkStation("RDM", "Ramgundam", "NSG3");
        Station sMci = mkStation("MCI", "Mancheral", "NSG4");
        Train t12951 = mkTrain("12951", "Rajdhani", "Rajdhani", "DAILY");
        Train t12194 = mkTrain("12194", "Sat Weekly SF", "Superfast", "SAT");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12951, sPdpl, 1, LocalTime.of(23, 50), LocalTime.of(23, 51)),
                mkTs(t12951, sRdm, 2, LocalTime.of(0, 8), LocalTime.of(0, 9)),
                mkTs(t12194, sPdpl, 1, LocalTime.of(23, 20), LocalTime.of(23, 21)),
                mkTs(t12194, sRdm, 2, LocalTime.of(23, 40), LocalTime.of(23, 41))
        ));
        when(stationService.getStationLiveBoard(eq("RDM"), eq(4), eq("ALL"))).thenReturn(List.of(
                new StationBoardTrainDto("12194", "Sat Weekly SF", "Superfast", "SAT", "YPR", "JBP",
                        LocalTime.of(23, 40), LocalTime.of(23, 41), null, null, 30, "STOPPING", true, "UPCOMING", 1, 1, "1", "LHB")
        ));
        when(stationService.getStationLiveBoard(eq("MCI"), eq(4), eq("ALL"))).thenReturn(List.of());
        when(trainService.getTrainLiveStatus(anyString())).thenReturn(null);
        when(trainService.getTrainLiveStatus(anyString(), anyString())).thenReturn(null);
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        // Stale wildcard @* = 480m from an older rake, overridden for 2026-12-27 by an explicit 0m live reading!
        svc.recordObservedDelay("12951", null, 480);
        svc.recordObservedDelay("12951", sun.toString(), 0);
        // Also ensure 12951 at 2026-12-26 (yesterday) is not masked by today's sentinel — check today's 12951 runs unshifted
        TrainCorridorDto dto = svc.getTrainCorridor("17033", "RDM", 4, null, sun, now);

        CorridorTrainDto satWeekly = dto.trains().stream().filter(t -> "12194".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("SCHEDULE_EST", satWeekly.dataSource());
        assertEquals("RDM", satWeekly.trackStationCode(), "SAT 23:40 + 30m (= 00:10 Sun) must check SAT and stay visible!");
        // 12951 was probed with unshifted schedule (no @* 480m shift pulling in yesterday's 16:08 run)
        verify(trainService, times(1)).getTrainLiveStatus("12951");
        verify(trainService, never()).getTrainLiveStatus(eq("12951"), anyString());
    }

    @Test
    void computesRealElapsedFractionForNearbyDepartedTrainsPersistsDelayInCacheAndProbesMultipleOverdueTrains() {
        // 1) 67771 (MEMU, RECH 12:30 -> BPA 12:47, ~0.71 at 12:42) vs 12724 (SF, RECH 12:26 -> BPA 12:33, ~0.90 at 12:42):
        //    12724 must stay AHEAD of 67771 (NOT frozen at 0.45 BEHIND!), and opposite 17033 (BPA 12:37 -> RECH 12:53)
        //    must move to ~0.31 along BPA -> RECH.
        // 2) corridor:delay survives a brand-new TrainCorridorService instance (simulating Render restart!).
        // 3) 3 simultaneously overdue (>90m) un-rescheduled stopping trains are ALL probed under MAX_DEDICATED_DELAYED_PROBES=5.
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live", "corridor:delay", "corridor:cleared");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(12, 42);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("RECH", "Rechni Road", 1, LocalTime.of(11, 29), LocalTime.of(11, 30), 1, 1, 1, "STOPPING", true, 19.16, 79.48, 46.0, 60.0),
                new RouteStationDto("BPA", "Belampalli", 2, LocalTime.of(11, 39), LocalTime.of(11, 40), 1, 1, 1, "STOPPING", true, 19.07, 79.49, 56.5, 60.0),
                new RouteStationDto("MCI", "Mancheral", 3, LocalTime.of(12, 4), LocalTime.of(12, 5), 1, 1, 1, "STOPPING", true, 18.87, 79.44, 76.2, 60.0)
        );
        when(trainService.getTrainRoute("67771")).thenReturn(new TrainRouteDto(
                "67771", "Sirpur Town - Karimnagar MEMU", "MEMU", "SRUR", "KRMR", 120, 180, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("67771_current", new TrainLiveStatusDto(
                "67771", "Sirpur Town - Karimnagar MEMU", "RUNNING", "RECH", "Rechni Road", "BPA", "Belampalli", 60,
                19.16, 79.48, 0.0, 0.0, 46.0, "Departed Rechni Road", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("RECH", "Rechni Road", 1, "11:29", "11:30", "12:29", "12:30", 60, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("BPA", "Belampalli", 2, "11:39", "11:40", null, null, 67, "UPCOMING", true, "1", "12:47", "12:48", true)
                )
        ));
        cacheManager.getCache("train:live").put("12724_current", new TrainLiveStatusDto(
                "12724", "Telangana Express", "RUNNING", "RECH", "Rechni Road", "BPA", "Belampalli", 29,
                19.16, 79.48, 95.0, 0.0, 900.0, "Passed Rechni Road", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("RECH", "Rechni Road", 1, "11:57", "11:57", "12:26", "12:26", 29, "DEPARTED", false, null),
                        new TrainLiveStatusDto.StationStatusDto("BPA", "Belampalli", 2, "12:04", "12:05", null, null, 29, "UPCOMING", true, "2", "12:33", "12:34", true)
                )
        ));
        cacheManager.getCache("train:live").put("17033_current", new TrainLiveStatusDto(
                "17033", "Singareni MEMU", "RUNNING", "BPA", "Belampalli", "RECH", "Rechni Road", 7,
                19.07, 79.49, 55.0, 0.0, 274.0, "Departed Belampalli", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("BPA", "Belampalli", 1, "12:29", "12:30", "12:36", "12:37", 7, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("RECH", "Rechni Road", 2, "12:46", "12:46", null, null, 7, "UPCOMING", false, null, "12:53", "12:53", true)
                )
        ));

        Station sRech = mkStation("RECH", "Rechni Road", "NSG6");
        Station sBpa = mkStation("BPA", "Belampalli", "NSG5");
        Station sMci = mkStation("MCI", "Mancheral", "NSG4");
        Train t12724 = mkTrain("12724", "Telangana Express", "Superfast", "DAILY");
        Train t17033 = mkTrain("17033", "Singareni MEMU", "MEMU", "DAILY");
        Train t22647 = mkTrain("22647", "TVCN North SF", "Superfast", "DAILY");
        Train tLate1 = mkTrain("17401", "Late Exp 1", "Express", "DAILY");
        Train tLate2 = mkTrain("17402", "Late Exp 2", "Express", "DAILY");

        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t12724, sRech, 1, LocalTime.of(11, 57), LocalTime.of(11, 57)),
                mkTs(t12724, sBpa, 2, LocalTime.of(12, 4), LocalTime.of(12, 5)),
                mkTs(t17033, sBpa, 1, LocalTime.of(12, 29), LocalTime.of(12, 30)),
                mkTs(t17033, sRech, 2, LocalTime.of(12, 46), LocalTime.of(12, 46)),
                // 3 overdue un-rescheduled stopping trains (>90m late)
                mkTs(t22647, sBpa, 1, LocalTime.of(10, 4), LocalTime.of(10, 5)),
                mkTs(t22647, sMci, 2, LocalTime.of(10, 19), LocalTime.of(10, 20)),
                mkTs(tLate1, sBpa, 1, LocalTime.of(9, 45), LocalTime.of(9, 46)),
                mkTs(tLate1, sMci, 2, LocalTime.of(10, 0), LocalTime.of(10, 1)),
                mkTs(tLate2, sBpa, 1, LocalTime.of(9, 30), LocalTime.of(9, 31)),
                mkTs(tLate2, sMci, 2, LocalTime.of(9, 45), LocalTime.of(9, 46))
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());

        when(trainService.getTrainLiveStatus("22647")).thenReturn(new TrainLiveStatusDto(
                "22647", "TVCN North SF", "RUNNING", "MCI", "Mancheral", null, null, 140,
                18.87, 79.44, 0.0, 0.0, 900.0, "At Mancheral", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("MCI", "Mancheral", 2, "10:19", "10:20", "12:39", null, 140, "AT_STATION", true, "2"))
        ));
        when(trainService.getTrainLiveStatus("17401")).thenReturn(null);
        when(trainService.getTrainLiveStatus("17402")).thenReturn(null);

        // Simulate Render restart: record 22647 delay in svc1, then create a brand-new svc2 sharing cacheManager (Redis)!
        TrainCorridorService svc1 = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        svc1.recordObservedDelay("22647", today.toString(), 140);

        TrainCorridorService svc2 = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc2.getTrainCorridor("67771", "RECH", 4, null, today, now);

        CorridorTrainDto own = dto.trains().stream().filter(t -> "67771".equals(t.trainNumber())).findFirst().orElseThrow();
        CorridorTrainDto tel = dto.trains().stream().filter(t -> "12724".equals(t.trainNumber())).findFirst().orElseThrow();
        CorridorTrainDto memuOpp = dto.trains().stream().filter(t -> "17033".equals(t.trainNumber())).findFirst().orElseThrow();
        CorridorTrainDto tvcn = dto.trains().stream().filter(t -> "22647".equals(t.trainNumber())).findFirst().orElseThrow();

        // 12724 (elapsed > own) must be AHEAD, NOT flipped to BEHIND at 0.45!
        assertEquals("AHEAD", tel.relation(), "Fast 12724 must stay AHEAD of slower 67771 using real elapsed progress!");
        assertTrue(tel.corridorPos() > own.corridorPos(), "12724 pos=" + tel.corridorPos() + " must exceed 67771 pos=" + own.corridorPos());
        // 17033 opposite departed BPA 5m of 16m ago -> ~0.69 (1.0 - 0.31), NOT frozen at 0.55!
        assertEquals(1.0 - (5.0 / 16.0), memuOpp.corridorPos(), 0.05);
        // 22647 persisted via corridor:delay survives restart & all 3 overdue trains are probed!
        assertEquals("LIVE_CACHE", tvcn.dataSource());
        verify(trainService, times(1)).getTrainLiveStatus("22647");
        verify(trainService, times(1)).getTrainLiveStatus("17401");
        verify(trainService, times(1)).getTrainLiveStatus("17402");
        assertEquals(Integer.valueOf(140), cacheManager.getCache("corridor:delay").get("22647@" + today, Integer.class));
    }

    @Test
    void honorsConfigurableMaxProbesBetween8And18AndClampsOutOfRange() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(12, 0);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("A", "Alpha", 1, LocalTime.of(11, 45), LocalTime.of(11, 46), 1, 1, 1, "STOPPING", true, 18.0, 79.0, 0.0, 60.0),
                new RouteStationDto("B", "Beta", 2, LocalTime.of(12, 0), LocalTime.of(12, 1), 1, 1, 1, "STOPPING", true, 18.1, 79.1, 15.0, 60.0),
                new RouteStationDto("C", "Gamma", 3, LocalTime.of(12, 15), LocalTime.of(12, 16), 1, 1, 1, "STOPPING", true, 18.2, 79.2, 30.0, 60.0)
        );
        when(trainService.getTrainRoute("12000")).thenReturn(new TrainRouteDto(
                "12000", "Own Exp", "Express", "A", "C", 30, 31, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12000_current", new TrainLiveStatusDto(
                "12000", "Own Exp", "AT_STATION", "B", "Beta", "C", "Gamma", 0,
                18.1, 79.1, 0.0, 0.0, 15.0, "At Beta", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("B", "Beta", 2, "12:00", "12:01", "12:00", null, 0, "AT_STATION", true, "1"))
        ));
        Station sA = mkStation("A", "Alpha", "NSG5");
        Station sB = mkStation("B", "Beta", "NSG5");
        List<TrainStation> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Train t = mkTrain(String.valueOf(13000 + i), "Cand " + i, "Express", "DAILY");
            rows.add(mkTs(t, sA, 1, LocalTime.of(11, 50 + (i % 8)), LocalTime.of(11, 51 + (i % 8))));
            rows.add(mkTs(t, sB, 2, LocalTime.of(12, 5 + (i % 8)), LocalTime.of(12, 6 + (i % 8))));
        }
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(rows);
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());
        when(trainService.getTrainLiveStatus(anyString())).thenReturn(null);

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        assertEquals(18, svc.resolveMaxLiveTrainProbes());
        svc.setMaxLiveTrainProbes(3);
        assertEquals(8, svc.resolveMaxLiveTrainProbes());
        svc.setMaxLiveTrainProbes(50);
        assertEquals(18, svc.resolveMaxLiveTrainProbes());
        svc.setMaxLiveTrainProbes(10);
        assertEquals(10, svc.resolveMaxLiveTrainProbes());

        svc.getTrainCorridor("12000", "B", 4, null, today, now);
        verify(trainService, times(10)).getTrainLiveStatus(anyString());
    }

    @Test
    void handlesReversalLoopsMissingEdgeCoordsAndMissingCategoryMetadataSafely() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(12, 0);

        // Window has missing (null) and placeholder (0.0, 0.0) endpoint coords while interior stops B/C have real coords.
        // Station B also has null newCategory + no "JN" suffix, and observes PF 5 live -> promoted to hub (tier 4)!
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("A", "Alpha", 1, LocalTime.of(11, 30), LocalTime.of(11, 31), 1, 1, 1, "STOPPING", true, null, null, 0.0, 60.0),
                new RouteStationDto("B", "Beta", 2, LocalTime.of(11, 50), LocalTime.of(11, 52), 1, 1, 1, "STOPPING", true, 18.0, 79.0, 15.0, 60.0),
                new RouteStationDto("C", "Gamma", 3, LocalTime.of(12, 10), LocalTime.of(12, 12), 1, 1, 1, "STOPPING", true, 18.5, 79.0, 30.0, 60.0),
                new RouteStationDto("D", "Delta", 4, LocalTime.of(12, 30), LocalTime.of(12, 31), 1, 1, 1, "STOPPING", true, 0.0, 0.0, 45.0, 60.0)
        );
        when(trainService.getTrainRoute("12100")).thenReturn(new TrainRouteDto(
                "12100", "Own Exp", "Express", "A", "D", 60, 61, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("12100_current", new TrainLiveStatusDto(
                "12100", "Own Exp", "AT_STATION", "B", "Beta", "C", "Gamma", 0,
                18.0, 79.0, 0.0, 0.0, 15.0, "At Beta", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("B", "Beta", 2, "11:50", "11:52", "11:50", null, 0, "AT_STATION", true, "5"))
        ));

        Station sB = mkStation("B", "Beta", "-"); // placeholder newCategory from stations_data.json (e.g. BRY/MYGL/EKNR)
        Station sC = mkStation("C", "Gamma", "NSG6"); // explicit minor category stays non-hub
        Station sBr = mkStation("BR1", "West Branch", null);
        sBr.setLatitude(18.0);
        sBr.setLongitude(78.6); // west of north-bound B->C vector => LEFT

        // Looping train 14001 visits B(seq 1) -> C(seq 2) -> B(seq 3), currently returning C -> B => must infer OPPOSITE (-1)!
        Train loopTrain = mkTrain("14001", "Loop Local", "MEMU", "DAILY");
        // Branch train 14002 coming from BR1 -> B with PF 5 observed at B (no newCategory, no "JN" name)
        Train brTrain = mkTrain("14002", "Branch Exp", "Express", "DAILY");
        // Structural neighbor on missing-coord branch checks balanced fallback cleanly
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(loopTrain, sB, 1, LocalTime.of(11, 20), LocalTime.of(11, 22)),
                mkTs(loopTrain, sC, 2, LocalTime.of(11, 45), LocalTime.of(11, 47)),
                mkTs(loopTrain, sB, 3, LocalTime.of(12, 10), LocalTime.of(12, 12)),
                mkTs(brTrain, sB, 2, LocalTime.of(12, 20), LocalTime.of(12, 25))
        ));
        cacheManager.getCache("train:live").put("14001_current", new TrainLiveStatusDto(
                "14001", "Loop Local", "DEPARTED", "C", "Gamma", "B", "Beta", 0,
                18.3, 79.0, 40.0, 0.0, 20.0, "Departed Gamma", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("B", "Beta", 1, "11:20", "11:22", "11:20", "11:22", 0, "DEPARTED", true, "2"),
                        new TrainLiveStatusDto.StationStatusDto("C", "Gamma", 2, "11:45", "11:47", "11:45", "11:47", 0, "DEPARTED", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("B", "Beta", 3, "12:10", "12:12", null, null, 0, "UPCOMING", true, "2")
                )
        ));
        cacheManager.getCache("train:live").put("14002_current", new TrainLiveStatusDto(
                "14002", "Branch Exp", "AT_STATION", "BR1", "West Branch", "B", "Beta", 0,
                18.0, 78.6, 0.0, 0.0, 10.0, "At West Branch", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("BR1", "West Branch", 1, "11:55", "11:57", "11:55", null, 0, "AT_STATION", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("B", "Beta", 2, "12:20", "12:25", null, null, 0, "UPCOMING", true, "5")
                )
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenAnswer(inv -> {
            if ("B".equals(inv.getArgument(0))) {
                return List.of(new StationBoardTrainDto("14002", "Branch Exp", "Express", "DAILY", "BR1", "B",
                        LocalTime.of(12, 20), LocalTime.of(12, 25), LocalTime.of(12, 20), LocalTime.of(12, 25),
                        0, "STOPPING", true, "UPCOMING", 1, 1, "5", "ICF"));
            }
            return List.of();
        });
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of(sBr));
        when(tsRepo.findJunctionAdjacentStations(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<String> hubs = inv.getArgument(0);
            // B MUST be promoted into structuralJunctions due to live observed PF 5; C (explicit NSG6) must NOT!
            assertTrue(hubs.contains("B"), "Missing-category hub with live PF 5 should be promoted");
            assertFalse(hubs.contains("C"), "Explicit NSG6 stop must NOT be promoted");
            return List.<Object[]>of(new Object[]{"B", "XNO", "No Coord Side", 0.0, 0.0, 5L});
        });

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("12100", "B", 4, null, today, now);

        // 1) Reversing loop train 14001 on return leg C -> B is classified OPPOSITE (-1), not +1!
        CorridorTrainDto loopDto = dto.trains().stream().filter(t -> t.trainNumber().equals("14001")).findFirst().orElseThrow();
        assertEquals(-1, loopDto.directionSign());

        // 2) Interior winVec (B->C) ignores null/0.0 edge stops A/D, placing BR1 (west) on LEFT!
        TrainCorridorDto.CorridorBranchDto br1 = dto.branches().stream()
                .filter(b -> "BR1".equals(b.towardStationCode())).findFirst().orElseThrow();
        assertEquals("LEFT", br1.side());

        // 3) Zero-coord structural neighbor XNO ignores (0.0, 0.0) and balances onto RIGHT (opposite LEFT BR1)!
        TrainCorridorDto.CorridorBranchDto xno = dto.branches().stream()
                .filter(b -> "XNO".equals(b.towardStationCode())).findFirst().orElseThrow();
        assertEquals("RIGHT", xno.side());
    }

    @Test
    void replacesTechnicalCabinBranchNamesWithReadablePassengerStationAndSkipsEmptyBulbStubs() {
        TrainService trainService = mock(TrainService.class);
        StationService stationService = mock(StationService.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        com.example.railtracker.repository.StationRepository stRepo = mock(com.example.railtracker.repository.StationRepository.class);
        ConcurrentMapCacheManager cacheManager = new ConcurrentMapCacheManager("train:live");

        LocalDate today = LocalDate.of(2026, 12, 27);
        LocalTime now = LocalTime.of(15, 20);
        List<RouteStationDto> stops = List.of(
                new RouteStationDto("HWH", "Howrah Jn", 1, LocalTime.of(14, 35), LocalTime.of(14, 35), 1, 1, 1, "STOPPING", true, 22.5839, 88.3426, 0.0, 60.0),
                new RouteStationDto("TPKR", "Tikiapara", 2, LocalTime.of(14, 42), LocalTime.of(14, 43), 1, 1, 1, "STOPPING", true, 22.5920, 88.3320, 2.3, 60.0),
                new RouteStationDto("SRC", "Santragachi Jn", 3, LocalTime.of(14, 52), LocalTime.of(14, 54), 1, 1, 1, "STOPPING", true, 22.5820, 88.2840, 8.0, 60.0)
        );
        when(trainService.getTrainRoute("20897")).thenReturn(new TrainRouteDto(
                "20897", "Howrah - Ranchi Vande Bharat", "Vande Bharat", "HWH", "SRC", 19, 20, "DAILY", null, stops
        ));
        cacheManager.getCache("train:live").put("20897_current", new TrainLiveStatusDto(
                "20897", "Howrah - Ranchi Vande Bharat", "AT_STATION", "HWH", "Howrah Jn", "TPKR", "Tikiapara", 42,
                22.5839, 88.3426, 0.0, 0.0, 0.0, "Yet to start", LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto("HWH", "Howrah Jn", 1, "14:35", "14:35", "15:17", null, 42, "AT_STATION", true, "23"))
        ));

        Station sHwh = mkStation("HWH", "Howrah Jn", "NSG1");
        Train t37252 = mkTrain("37252", "Bandel - Howrah Local", "Suburban", "DAILY");
        Train t37255 = mkTrain("37255", "Howrah - Bandel Local", "Suburban", "DAILY");
        when(tsRepo.findByStationCodesWithDetails(anyCollection())).thenReturn(List.of(
                mkTs(t37252, sHwh, 5, LocalTime.of(15, 25), LocalTime.of(15, 25)),
                mkTs(t37255, sHwh, 1, LocalTime.of(15, 10), LocalTime.of(15, 10))
        ));
        cacheManager.getCache("train:live").put("37252_current", new TrainLiveStatusDto(
                "37252", "Bandel - Howrah Local", "AT_STATION", "LLH", "LILUAH", "HWHC", "Howrah Cabin", 11,
                22.62, 88.34, 0.0, 0.0, 10.0, "At Liluah", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("LLH", "LILUAH", 1, "15:05", "15:06", "15:16", null, 11, "AT_STATION", true, "1"),
                        new TrainLiveStatusDto.StationStatusDto("HWHC", "Howrah Cabin", 2, "15:12", "15:12", null, null, 11, "UPCOMING", true, null),
                        new TrainLiveStatusDto.StationStatusDto("HWH", "Howrah Jn", 3, "15:25", null, null, null, 11, "UPCOMING", true, "1")
                )
        ));
        cacheManager.getCache("train:live").put("37255_current", new TrainLiveStatusDto(
                "37255", "Howrah - Bandel Local", "AT_STATION", "LLH", "LILUAH", "BDC", "Bandel Jn", 9,
                22.62, 88.34, 0.0, 0.0, 5.0, "At Liluah", LocalDateTime.now(),
                List.of(
                        new TrainLiveStatusDto.StationStatusDto("HWH", "Howrah Jn", 1, "15:10", "15:10", "15:19", "15:19", 9, "DEPARTED", true, "8"),
                        new TrainLiveStatusDto.StationStatusDto("HWHC", "Howrah Cabin", 2, "15:14", "15:14", null, null, 9, "DEPARTED", true, null),
                        new TrainLiveStatusDto.StationStatusDto("LLH", "LILUAH", 3, "15:18", "15:19", "15:27", null, 9, "AT_STATION", true, "2")
                )
        ));
        when(stationService.getStationLiveBoard(anyString(), eq(4), eq("ALL"))).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of());
        when(tsRepo.findJunctionAdjacentStations(anyCollection())).thenReturn(List.<Object[]>of(
                new Object[]{"HWH", "BZAB", "Vijayawada Bulb", 22.59, 88.36, 10L},
                new Object[]{"HWH", "LLH", "Liluah", 22.62, 88.34, 25L}
        ));

        TrainCorridorService svc = new TrainCorridorService(trainService, stationService, tsRepo, cacheManager, null, stRepo);
        TrainCorridorDto dto = svc.getTrainCorridor("20897", "HWH", 4, null, today, now);

        // 1) Both trains via Howrah Cabin stay grouped on the HWHC spur, renamed to passenger-friendly "Liluah side"!
        TrainCorridorDto.CorridorBranchDto hwhc = dto.branches().stream()
                .filter(b -> "HWHC".equals(b.towardStationCode())).findFirst().orElseThrow();
        assertEquals("Liluah side", hwhc.branchLabel());
        assertEquals(2, hwhc.trains().size());

        // 2) Empty technical structural stub "Vijayawada Bulb" is suppressed completely!
        assertTrue(dto.branches().stream().noneMatch(b -> "BZAB".equals(b.towardStationCode())));
    }

    private static Station sS5Stub(RouteStationDto s) {
        return mkStation(s.stationCode(), s.stationName(), "NSG6");
    }
}
