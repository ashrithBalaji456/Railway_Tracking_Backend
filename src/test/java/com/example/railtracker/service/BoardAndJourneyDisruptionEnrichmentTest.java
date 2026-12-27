package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.*;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainsResponseDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.impl.JourneyServiceImpl;
import com.example.railtracker.service.impl.StationServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BoardAndJourneyDisruptionEnrichmentTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Test
    void liveStationBoardEnrichesCancelledAndDivertedInSingleBatch() {
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST);
        String today = nowIst.toLocalDate().toString();
        String t1Str = nowIst.plusHours(1).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String t2Str = nowIst.plusHours(2).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String t1Iso = nowIst.plusHours(1).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String t2Iso = nowIst.plusHours(2).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("12724", "Telangana Exp", "SF", today, "HYB", "Hyderabad", "NDLS", "New Delhi",
                        "CANCELLED", "CANCELLED", "Cancelled for track maintenance", List.of(), null),
                new TrainExceptionDTO("17034", "Singareni MEMU", "MEMU", today, "BPQ", "Balharshah", "BDCR", "Bhadrachalam",
                        "PARTIALLY_CANCELLED", "PARTIALLY_CANCELLED", "Short terminated at MCI", List.of(), null)
        ));
        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        LiveStationBoardResponse rawBoard = new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("13:00", "21:00", 8),
                List.of(
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "12724", "Telangana Exp", "SF",
                                new LiveStationBoardResponse.StationCodeName("HYB", "HYB"),
                                new LiveStationBoardResponse.StationCodeName("NDLS", "NDLS"),
                                StationPassType.STOPPING, t1Str, t1Str, t1Iso, t1Iso,
                                0, "1", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today),
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "17034", "Singareni MEMU", "MEMU",
                                new LiveStationBoardResponse.StationCodeName("BPQ", "BPQ"),
                                new LiveStationBoardResponse.StationCodeName("BDCR", "BDCR"),
                                StationPassType.STOPPING, t2Str, t2Str, t2Iso, t2Iso,
                                0, "2", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today)
                )
        );
        when(provider.getLiveStationBoardDetails("MCI", 8)).thenReturn(rawBoard);
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of());

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(service, "disruptionLookupHelper", helper);

        LiveStationBoardResponse res = service.getLiveStationBoardDetails("MCI", 8);
        assertEquals(2, res.trains().size());
        // Chronological order: 12724 (now+1h, CANCELLED) stays at its true time slot ahead of 17034 (now+2h, UPCOMING)
        var t12724 = res.trains().stream().filter(t -> "12724".equals(t.trainNumber())).findFirst().orElseThrow();
        var t17034 = res.trains().stream().filter(t -> "17034".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("12724", res.trains().get(0).trainNumber());
        assertEquals("CANCELLED", t12724.disruptionStatus());
        assertEquals(StationTrainLiveStatus.STATUS_UNAVAILABLE, t12724.liveStatus());
        assertNull(t12724.expectedArrival(), "Cancelled train must not keep stale expectedArrival");
        assertNull(t12724.expectedDeparture(), "Cancelled train must not keep stale expectedDeparture");
        assertNull(t12724.delayMinutes(), "Cancelled train must not report a delay");
        assertNull(t12724.platform(), "Cancelled train must not display a platform");
        assertTrue(t12724.disruptionMessage().contains("track maintenance"));
        assertEquals("PARTIALLY_CANCELLED", t17034.disruptionStatus());
        assertTrue(t17034.disruptionMessage().contains("Short terminated at MCI"));

        // Single batch lookup for all trains on the board
        verify(disruptionService, times(1)).getExceptions("ALL", null, false);
    }

    @Test
    void overnightTrainDoesNotInheritTomorrowsCancellationAndDivertedSortsChronologically() {
        // Simulate 17035 Balharshah Exp: Day 1 KZJ 22:50 -> Day 2 MCI 00:39.
        // Running tonight's rake (origin = today) vs tomorrow's cancelled rake (origin = tomorrow).
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST);
        String today = nowIst.toLocalDate().toString();
        String tomorrow = nowIst.toLocalDate().plusDays(1).toString();
        String tCancelSlotStr = nowIst.plusMinutes(45).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String tCancelSlotIso = nowIst.plusMinutes(45).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String tDivertSchStr = nowIst.plusMinutes(70).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String tDivertExpIso = nowIst.plusMinutes(190).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String tUpcStr = nowIst.plusMinutes(210).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String tUpcIso = nowIst.plusMinutes(230).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("17035", "Balharshah Express", "MAIL", tomorrow, "KZJ", "Kazipet Jn", "BPQ", "Balharshah",
                        "CANCELLED", "CANCELLED", "Train is Cancelled", List.of(), null),
                new TrainExceptionDTO("22075", "Amrit Bharat", "SF", today, "CHZ", "Charlapalli", "GKP", "Gorakhpur",
                        "DIVERTED", "DIVERTED", "Diverted via ET-CNB", List.of(), null)
        ));
        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        LiveStationBoardResponse rawBoard = new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("23:45", "03:45", 4),
                List.of(
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "17035", "Balharshah Express", "MAIL",
                                new LiveStationBoardResponse.StationCodeName("KZJ", "Kazipet Jn"),
                                new LiveStationBoardResponse.StationCodeName("BPQ", "Balharshah"),
                                StationPassType.STOPPING, tCancelSlotStr, tCancelSlotStr, tCancelSlotIso, tCancelSlotIso,
                                21, "1", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today),
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "22075", "Amrit Bharat", "SF",
                                new LiveStationBoardResponse.StationCodeName("CHZ", "Charlapalli"),
                                new LiveStationBoardResponse.StationCodeName("GKP", "Gorakhpur"),
                                StationPassType.STOPPING, tDivertSchStr, tDivertSchStr, tDivertExpIso, tDivertExpIso,
                                120, "3", StationTrainLiveStatus.SCHEDULED, "Fri", null, null, today),
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "12792", "Upcoming SF", "SF",
                                new LiveStationBoardResponse.StationCodeName("SC", "Secunderabad"),
                                new LiveStationBoardResponse.StationCodeName("DNR", "Danapur"),
                                StationPassType.STOPPING, tUpcStr, tUpcStr, tUpcIso, tUpcIso,
                                20, "1", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today)
                )
        );
        when(provider.getLiveStationBoardDetails("MCI", 4)).thenReturn(rawBoard);
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of());

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(service, "disruptionLookupHelper", helper);

        LiveStationBoardResponse res = service.getLiveStationBoardDetails("MCI", 4);
        assertEquals(3, res.trains().size());

        // Strict origin-date match: 17035 running today's rake must NOT inherit tomorrow's cancellation
        var t17035 = res.trains().stream().filter(t -> "17035".equals(t.trainNumber())).findFirst().orElseThrow();
        assertNull(t17035.disruptionStatus());
        assertEquals(StationTrainLiveStatus.UPCOMING, t17035.liveStatus());
        assertEquals(21, t17035.delayMinutes());

        // Chronological order: 17035 (+45m) -> 22075 DIVERTED SCHEDULED (+190m) -> 12792 UPCOMING (+230m)
        assertEquals(List.of("17035", "22075", "12792"),
                res.trains().stream().map(LiveStationBoardResponse.LiveStationBoardTrain::trainNumber).toList());
    }

    @Test
    void trainsBetweenStationsAndLocalTrainsEnrichBothLegsInSingleBatch() {
        String today = LocalDate.now(IST).toString();
        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("12760", "Charminar Exp", "SF", today, "HYB", "Hyderabad", "MAS", "Chennai",
                        "DIVERTED", "DIVERTED", "Diverted via GNT", List.of(), null),
                new TrainExceptionDTO("67268", "Kazipet MEMU", "MEMU", today, "BPQ", "Balharshah", "KZJ", "Kazipet",
                        "CANCELLED", "CANCELLED", "Cancelled today", List.of(), null)
        ));
        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        when(provider.planMultiStopJourneys(anyList(), isNull(), eq(1))).thenReturn(List.of(
                new JourneyOptionDto(true, "12760", "Charminar Exp", "MCI", "Mancherial", LocalTime.of(19, 0),
                        "KZJ", "Kazipet", LocalTime.of(21, 0), null, null, null, null, null, null,
                        0, null, 120, "Daily", null, 120.0, null, 120.0),
                new JourneyOptionDto(false, "67268", "Kazipet MEMU", "MCI", "Mancherial", LocalTime.of(14, 0),
                        "SC", "Secunderabad", LocalTime.of(20, 0), "12760", "Charminar Exp", "KZJ", "Kazipet",
                        LocalTime.of(16, 30), LocalTime.of(17, 0), 30, null, 360, "Daily", "Daily", 100.0, 130.0, 230.0)
        ));

        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        StationRepository stRepo = Mockito.mock(StationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(tsRepo.findByStationCodeWithDetails(anyString())).thenReturn(List.of());
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        JourneyServiceImpl journeyService = new JourneyServiceImpl(tsRepo, provider, stRepo, trainRepo);
        ReflectionTestUtils.setField(journeyService, "disruptionLookupHelper", helper);

        List<JourneyOptionDto> options = journeyService.planJourney("MCI", "KZJ", null, false);
        JourneyOptionDto direct = options.stream().filter(o -> o.direct() && "12760".equals(o.firstTrainNumber())).findFirst().orElseThrow();
        JourneyOptionDto connecting = options.stream().filter(o -> !o.direct() && "67268".equals(o.firstTrainNumber())).findFirst().orElseThrow();

        assertEquals("DIVERTED", direct.firstTrainDisruptionStatus());
        assertEquals("CANCELLED", connecting.firstTrainDisruptionStatus());
        assertEquals("DIVERTED", connecting.secondTrainDisruptionStatus());

        // Verify SuburbanTrainService enriches cached local board dynamically without hitting RailRadar again
        when(provider.getLocalTrainsByCity("Hyderabad")).thenReturn(
                java.util.Map.of("67268", "Kazipet MEMU")
        );
        SuburbanTrainService localService = new SuburbanTrainService(provider);
        ReflectionTestUtils.setField(localService, "disruptionLookupHelper", helper);

        SuburbanTrainsResponseDto localRes = localService.getLocalTrains("hyderabad", null, 50);
        assertEquals(1, localRes.trains().size());
        assertEquals("CANCELLED", localRes.trains().get(0).disruptionStatus());
        assertEquals("Cancelled today", localRes.trains().get(0).disruptionMessage());
    }

    @Test
    void rescheduledTrainWithoutLiveDelayShiftsExpectedTimeAndSurvivesWindow() {
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST);
        String today = nowIst.toLocalDate().toString();
        // Train was scheduled 1 hour ago, rescheduled by 2 hrs -> expected 1 hour from now (inside live window!)
        java.time.LocalTime schTime = nowIst.minusHours(1).toLocalTime();
        String schStr = schTime.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        // Keep test deterministic across midnight rollover boundaries by shifting window test only if same day
        if (nowIst.getHour() < 2) return;

        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("12791", "Secunderabad Exp", "SF", today, "DNR", "Danapur", "SC", "Secunderabad",
                        "RESCHEDULED", "RESCHEDULED", "Rescheduled by 2 hrs from origin", List.of(), null)
        ));
        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        LiveStationBoardResponse rawBoard = new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("13:00", "21:00", 8),
                List.of(new LiveStationBoardResponse.LiveStationBoardTrain(
                        "12791", "Secunderabad Exp", "SF",
                        new LiveStationBoardResponse.StationCodeName("DNR", "DNR"),
                        new LiveStationBoardResponse.StationCodeName("SC", "SC"),
                        StationPassType.STOPPING, schStr, schStr, null, null,
                        0, "1", StationTrainLiveStatus.SCHEDULED, "Daily", null, null, today))
        );
        when(provider.getLiveStationBoardDetails("MCI", 8)).thenReturn(rawBoard);
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of());

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(service, "disruptionLookupHelper", helper);

        LiveStationBoardResponse res = service.getLiveStationBoardDetails("MCI", 8);
        assertEquals(1, res.trains().size());
        LiveStationBoardResponse.LiveStationBoardTrain tr = res.trains().get(0);
        assertEquals(120, tr.delayMinutes());
        assertEquals("RESCHEDULED", tr.disruptionStatus());
        assertNotNull(tr.expectedArrival());
    }

    @Test
    void guaranteedRollingStockClassesShowLhbAndTrainsetOnLiveBoardWithoutExtraApis() {
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST);
        String today = nowIst.toLocalDate().toString();
        String t1Str = nowIst.plusHours(1).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String t1Iso = nowIst.plusHours(1).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        LiveStationBoardResponse rawBoard = new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("BZA", "Vijayawada", "Vijayawada", 16.51, 80.62),
                new LiveStationBoardResponse.WindowInfo("13:00", "21:00", 8),
                List.of(
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "20707", "Secunderabad Vande Bharat Exp", "Vande Bharat",
                                new LiveStationBoardResponse.StationCodeName("SC", "SC"),
                                new LiveStationBoardResponse.StationCodeName("VSKP", "VSKP"),
                                StationPassType.STOPPING, t1Str, t1Str, t1Iso, t1Iso,
                                0, "1", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today),
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "12437", "Secunderabad Rajdhani Exp", "Rajdhani",
                                new LiveStationBoardResponse.StationCodeName("SC", "SC"),
                                new LiveStationBoardResponse.StationCodeName("NZM", "NZM"),
                                StationPassType.STOPPING, t1Str, t1Str, t1Iso, t1Iso,
                                0, "2", StationTrainLiveStatus.UPCOMING, "Wed", null, null, today),
                        new LiveStationBoardResponse.LiveStationBoardTrain(
                                "12760", "Charminar SF Express", "Superfast",
                                new LiveStationBoardResponse.StationCodeName("HYB", "HYB"),
                                new LiveStationBoardResponse.StationCodeName("MS", "MS"),
                                StationPassType.STOPPING, t1Str, t1Str, t1Iso, t1Iso,
                                0, "3", StationTrainLiveStatus.UPCOMING, "Daily", null, null, today)
                )
        );
        when(provider.getLiveStationBoardDetails("BZA", 8)).thenReturn(rawBoard);
        when(provider.getStationBoard("BZA", true)).thenReturn(List.of());

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        LiveStationBoardResponse res = service.getLiveStationBoardDetails("BZA", 8);

        assertEquals("TRAINSET", res.trains().get(0).rakeType());
        assertEquals("LHB", res.trains().get(1).rakeType());
        assertNull(res.trains().get(2).rakeType(), "Unverified regular SF train should stay null until coach layout is fetched");
    }

    @Test
    void memuEmuDemuResolveToTrainsetZeroApiCalls() {
        assertEquals("TRAINSET", com.example.railtracker.util.TrainCategoryHelper.inferGuaranteedBoardRakeType("Singareni MEMU Express", "MEMU"));
        assertEquals("TRAINSET", com.example.railtracker.util.TrainCategoryHelper.inferGuaranteedBoardRakeType("MMTS EMU Local", "Suburban"));
        assertEquals("TRAINSET", com.example.railtracker.util.TrainCategoryHelper.inferGuaranteedBoardRakeType("Kacheguda DEMU Passenger", "DEMU"));
    }

    @Test
    void multiDayTrainsStartedYesterdayOrDayBeforeAppearOnTodayBoardingSearchAndCarryExactOriginJourneyDate() {
        // Train 12722 runs only WED from origin, reaches MCI on Day 3 (FRIDAY 2026-12-18)
        Train train = new Train("12722", "Dakshin SF Express", "Superfast", "SUPERFAST", "NZM", "HYB", 1670, 1740, "Wed");
        train.setId(42L);
        Station mci = new Station(); mci.setStationCode("MCI"); mci.setStationName("Manchiryal");
        Station hyb = new Station(); hyb.setStationCode("HYB"); hyb.setStationName("Hyderabad");

        TrainStation sHalt = new TrainStation(train, mci, 20, LocalTime.of(0, 15), LocalTime.of(0, 17), 3, 3, 2, "STOPPING", true, 1400.0);
        TrainStation dHalt = new TrainStation(train, hyb, 25, LocalTime.of(5, 0), null, 3, 3, 0, "STOPPING", true, 1670.0);

        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        StationRepository stRepo = Mockito.mock(StationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);

        when(tsRepo.findByStationCodeWithDetails("MCI")).thenReturn(List.of(sHalt));
        when(tsRepo.findByStationCodeWithDetails("HYB")).thenReturn(List.of(dHalt));
        when(tsRepo.findByTrainNumberWithStationsOrderBySequenceNumberAsc("12722")).thenReturn(List.of(sHalt, dHalt));
        when(stRepo.findAll()).thenReturn(List.of());
        when(stRepo.findByStationCodeIn(anyCollection())).thenReturn(List.of(mci, hyb));
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of(train));
        when(provider.planMultiStopJourneys(anyList(), any(), anyInt())).thenReturn(List.of());
        when(provider.getTrainsBetweenStations(anyString(), anyString(), any())).thenReturn(List.of());

        JourneyServiceImpl service = new JourneyServiceImpl(tsRepo, provider, stRepo, trainRepo);
        // Searching for Friday 2026-12-18: train originated on Wednesday 2026-12-16!
        List<JourneyOptionDto> options = service.planJourney("MCI", "HYB", "2026-12-18", false);

        assertFalse(options.isEmpty(), "Wednesday-originating train passing MCI on Day 3 must appear on Friday search");
        JourneyOptionDto opt = options.get(0);
        assertEquals("12722", opt.firstTrainNumber());
        assertEquals("2026-12-16", opt.firstTrainJourneyDate(),
                "Tracking date must reflect Wednesday 2026-12-16 origin start date, NOT Friday boarding date");
    }

    @Test
    void rescheduledTrainWithPastOriginalTimeIsProbedLiveAndReplacesOriginDelay() {
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST).withSecond(0).withNano(0);
        // Train 22151 started yesterday (Day 2 at MCI): original scheduled passage was 2h15m ago,
        // origin rescheduled by +2h30m (so effectivePassage = now + 15m, STILL inside the 4h window!),
        // while REAL live telemetry shows +6h01m delay (361m)!
        java.time.ZonedDateTime origPassage = nowIst.minusMinutes(135);
        String origTimeStr = origPassage.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        LocalTime origLocal = origPassage.toLocalTime();
        String originDate = origPassage.toLocalDate().minusDays(1).toString();
        // Always Day 2 at MCI relative to originDate (even between 12:00 AM and 2:15 AM IST when origPassage is yesterday)
        int arrivalDay = 2;

        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("22151", "Kazipet Weekly SF Express", "Superfast", originDate,
                        "PUNE", "Pune Jn", "KZJ", "Kazipet Jn",
                        "RESCHEDULED", "RESCHEDULED",
                        "[Train is Rescheduled, Now it will start from Train Source: PUNE JN(PUNE) at 00:30 (02:30 hrs. late)]",
                        List.of(), null)
        ));
        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        when(provider.getLiveStationBoardDetails("MCI", 4)).thenReturn(new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("19:00", "23:00", 4),
                List.of()
        ));
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of(
                new StationBoardTrainDto("22151", "Kazipet Weekly SF Express", "Superfast", "DAILY",
                        "PUNE", "KZJ", origLocal, origLocal.plusMinutes(1), null, null, 0,
                        "STOPPING", true, "SCHEDULED", arrivalDay, arrivalDay, null, "ICF")
        ));

        TrainService trainService = Mockito.mock(TrainService.class);
        String realExpArr = origPassage.plusMinutes(361).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        when(trainService.getTrainLiveStatus("22151", originDate)).thenReturn(new TrainLiveStatusDto(
                "22151", "Kazipet Weekly SF Express", "RUNNING", "CD", "Chandrapur", "BPQ", "Balharshah", 361,
                19.95, 79.30, 60.0, 0.0, 800.0, "7 km to Chandrapur", java.time.LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto(
                        "MCI", "Mancherial", 25, origTimeStr, origTimeStr, null, null, 361,
                        "UPCOMING", true, "2", realExpArr, realExpArr, true
                )),
                false, false, true, "Rescheduled by 02:30 hrs. late", List.of(), originDate
        ));

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(service, "disruptionLookupHelper", helper);
        ReflectionTestUtils.setField(service, "trainService", trainService);

        LiveStationBoardResponse res = service.getLiveStationBoardDetails("MCI", 4);
        assertEquals(1, res.trains().size(), "Must not duplicate 22151 when Pass 2A resolves live status");
        var row = res.trains().get(0);
        assertEquals("22151", row.trainNumber());
        assertEquals(361, row.delayMinutes(), "Real live delay (361m / 6h 1m) must replace origin reschedule (150m / 2h 30m)");
        assertEquals(StationTrainLiveStatus.UPCOMING, row.liveStatus());
        assertEquals("2", row.platform());
        verify(trainService, times(1)).getTrainLiveStatus("22151", originDate);
    }

    @Test
    void recomputesStalePassThroughExpArrWhenLiveDelayUpdatesAndDropsOutOfWindowDeferredFallback() {
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(IST).withSecond(0).withNano(0);
        // Reproduce exact 12626 Kerala Exp bug:
        // - Non-stopping MCI scheduled at now - 3h10m (e.g. 16:50 at 20:00)
        // - Raw board already had stale origin reschedule expArr (now + 1h40m, delay = 290m)
        // - Live cache has REAL delay = 437m (7h17m) with BLANK expectedArrival on non-stopping MCI!
        java.time.ZonedDateTime origPassage = nowIst.minusMinutes(190);
        String origTimeStr = origPassage.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String staleOriginExpIso = origPassage.plusMinutes(290).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String expectedRecomputedHm = origPassage.plusMinutes(437).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String originDate = origPassage.toLocalDate().minusDays(1).toString();

        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        when(provider.getLiveStationBoardDetails("MCI", 6)).thenReturn(new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("20:00", "02:00", 6),
                List.of(new LiveStationBoardResponse.LiveStationBoardTrain(
                        "12626", "Kerala Express", "Superfast",
                        new LiveStationBoardResponse.StationCodeName("NDLS", "New Delhi"),
                        new LiveStationBoardResponse.StationCodeName("TVC", "Thiruvananthapuram"),
                        StationPassType.PASS_THROUGH, origTimeStr, origTimeStr, staleOriginExpIso, staleOriginExpIso,
                        290, null, StationTrainLiveStatus.UPCOMING, "Daily", null, null, originDate, "LHB"
                ))
        ));
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of());

        org.springframework.cache.concurrent.ConcurrentMapCacheManager cm =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager("train:live", "live-station");
        cm.getCache("train:live").put("12626_" + originDate, new TrainLiveStatusDto(
                "12626", "Kerala Express", "RUNNING", "SLOR", "Seloo Road", "SEGM", "Sevagram", 437,
                20.8, 78.6, 0.0, 0.0, 1100.0, "12 km to Sevagram", java.time.LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto(
                        "MCI", "Mancherial", 30, origTimeStr, origTimeStr, null, null, null,
                        "UPCOMING", false, null, null, null, true
                )),
                false, false, true, "Rescheduled by 04:50 hrs. late", List.of(), originDate
        ));

        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of());

        StationServiceImpl service = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(service, "cacheManager", cm);
        LiveStationBoardResponse res = service.getLiveStationBoardDetails("MCI", 6);
        var kerala = res.trains().stream().filter(t -> "12626".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals(437, kerala.delayMinutes());
        assertTrue(kerala.expectedArrival().contains("T" + expectedRecomputedHm),
                "expectedArrival must be recomputed to " + expectedRecomputedHm + " from 437m delay, got: " + kerala.expectedArrival());

        // Also test Pass 2A does NOT re-insert stale 9:40 PM origin fallback when live confirms arrival > windowEnd (4h)
        java.time.ZonedDateTime fourHrPassage = nowIst.minusMinutes(190);
        String fourHrOrigStr = fourHrPassage.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        TrainDisruptionService disSvc = Mockito.mock(TrainDisruptionService.class);
        when(disSvc.getExceptions("ALL", null, false)).thenReturn(List.of(
                new TrainExceptionDTO("12626", "Kerala Express", "Superfast", originDate,
                        "NDLS", "New Delhi", "TVC", "TVC",
                        "RESCHEDULED", "RESCHEDULED", "Rescheduled by 04:50 hrs. late", List.of(), null)
        ));
        TrainService trainService = Mockito.mock(TrainService.class);
        when(trainService.getTrainLiveStatus("12626", originDate)).thenReturn(new TrainLiveStatusDto(
                "12626", "Kerala Express", "RUNNING", "SLOR", "Seloo Road", "SEGM", "Sevagram", 437,
                20.8, 78.6, 0.0, 0.0, 1100.0, "12 km to Sevagram", java.time.LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto(
                        "MCI", "Mancherial", 30, fourHrOrigStr, fourHrOrigStr, null, null, 437,
                        "UPCOMING", false, null, null, null, true
                )),
                false, false, true, "Rescheduled by 04:50 hrs. late", List.of(), originDate
        ));
        when(provider.getLiveStationBoardDetails("MCI", 4)).thenReturn(new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancherial", "Mancherial", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo("20:00", "00:00", 4),
                List.of()
        ));
        when(provider.getStationBoard("MCI", true)).thenReturn(List.of(
                new StationBoardTrainDto("12626", "Kerala Express", "Superfast", "DAILY",
                        "NDLS", "TVC", fourHrPassage.toLocalTime(), fourHrPassage.toLocalTime(), null, null, 0,
                        "PASS_THROUGH", false, "SCHEDULED", 2, 2, null, "LHB")
        ));
        org.springframework.cache.concurrent.ConcurrentMapCacheManager cm2 =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager("train:live", "live-station");
        StationServiceImpl svc2 = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(svc2, "cacheManager", cm2);
        ReflectionTestUtils.setField(svc2, "disruptionLookupHelper", new DisruptionLookupHelper(disSvc));
        ReflectionTestUtils.setField(svc2, "trainService", trainService);
        LiveStationBoardResponse res4h = svc2.getLiveStationBoardDetails("MCI", 4);
        assertTrue(res4h.trains().stream().noneMatch(t -> "12626".equals(t.trainNumber())),
                "Must NOT re-insert stale 9:40 PM origin fallback when live confirmed arrival (+437m) is outside the 4h window!");
    }

    @Test
    void overlaysWarmTrainLiveCacheOntoCachedLiveStationBoardWithZeroExtraCalls() {
        // Reproduce 67771 at MCI: live-station cache has stale 12:21 PM (+17m, PF 3) from last-stop delay,
        // while fresher train:live cache (opened by user on 67771 page) has MCI 12:50 PM (+47m, PF 2).
        StationRepository stationRepo = Mockito.mock(StationRepository.class);
        RailwayDataProvider provider = Mockito.mock(RailwayDataProvider.class);
        TrainStationRepository tsRepo = Mockito.mock(TrainStationRepository.class);
        TrainRepository trainRepo = Mockito.mock(TrainRepository.class);
        TrainService trainService = Mockito.mock(TrainService.class);
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        String today = nowIst.toLocalDate().toString();
        String schArr = nowIst.minusMinutes(20).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String schDep = nowIst.minusMinutes(19).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        String staleExpArr = nowIst.minusMinutes(3).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String staleExpDep = nowIst.minusMinutes(2).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String freshExpArr = nowIst.plusMinutes(26).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String freshExpDep = nowIst.plusMinutes(27).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        LiveStationBoardResponse cachedBoard = new LiveStationBoardResponse(
                new LiveStationBoardResponse.StationInfo("MCI", "Mancheral", "Mancheral", 18.87, 79.44),
                new LiveStationBoardResponse.WindowInfo(
                        nowIst.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")),
                        nowIst.plusHours(4).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")),
                        4,
                        nowIst.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        nowIst.plusHours(4).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                ),
                List.of(new LiveStationBoardResponse.LiveStationBoardTrain(
                        "67771", "Sirpur Town - Karimnagar MEMU", "MEMU",
                        new LiveStationBoardResponse.StationCodeName("SRUR", "Sirpur Town"),
                        new LiveStationBoardResponse.StationCodeName("KRMR", "Karimnagar"),
                        StationPassType.STOPPING, schArr, schDep, staleExpArr, staleExpDep, 17, "3",
                        StationTrainLiveStatus.UPCOMING, "Daily", null, null, today, "TRAINSET"
                ))
        );

        org.springframework.cache.concurrent.ConcurrentMapCacheManager cm =
                new org.springframework.cache.concurrent.ConcurrentMapCacheManager("train:live", "live-station");
        cm.getCache("live-station").put("MCI:4", cachedBoard);
        cm.getCache("train:live").put("67771_" + today, new TrainLiveStatusDto(
                "67771", "Sirpur Town - Karimnagar MEMU", "RUNNING", "RLW", "Repalliwada", "RECH", "Rechni Road", 17,
                19.1, 79.4, 0.0, 6.0, 39.8, "6 km to Rechni Road", java.time.LocalDateTime.now(),
                List.of(new TrainLiveStatusDto.StationStatusDto(
                        "MCI", "Mancheral", 12, schArr, schDep, null, null, 47,
                        "UPCOMING", true, "2", freshExpArr, freshExpDep, true
                )),
                false, false, false, null, List.of(), today
        ));

        StationServiceImpl svc = new StationServiceImpl(stationRepo, provider, tsRepo, trainRepo, null);
        ReflectionTestUtils.setField(svc, "cacheManager", cm);
        ReflectionTestUtils.setField(svc, "trainService", trainService);

        LiveStationBoardResponse out = svc.getLiveStationBoardDetails("MCI", 4, false);
        assertEquals(1, out.trains().size());
        LiveStationBoardResponse.LiveStationBoardTrain row = out.trains().get(0);
        assertEquals(freshExpArr, row.expectedArrival());
        assertEquals(freshExpDep, row.expectedDeparture());
        assertEquals(47, row.delayMinutes());
        assertEquals("2", row.platform());
        // Strictly 0 extra upstream API calls!
        Mockito.verifyNoInteractions(provider, trainService);
    }
}
