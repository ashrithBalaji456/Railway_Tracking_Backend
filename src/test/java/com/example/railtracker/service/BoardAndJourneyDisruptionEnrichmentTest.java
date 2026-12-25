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
        // Active running/upcoming train (17034) ranks ahead of fully cancelled train (12724)
        var t12724 = res.trains().stream().filter(t -> "12724".equals(t.trainNumber())).findFirst().orElseThrow();
        var t17034 = res.trains().stream().filter(t -> "17034".equals(t.trainNumber())).findFirst().orElseThrow();
        assertEquals("17034", res.trains().get(0).trainNumber());
        assertEquals("CANCELLED", t12724.disruptionStatus());
        assertEquals(StationTrainLiveStatus.STATUS_UNAVAILABLE, t12724.liveStatus());
        assertTrue(t12724.disruptionMessage().contains("track maintenance"));
        assertEquals("PARTIALLY_CANCELLED", t17034.disruptionStatus());
        assertTrue(t17034.disruptionMessage().contains("Short terminated at MCI"));

        // Single batch lookup for all trains on the board
        verify(disruptionService, times(1)).getExceptions("ALL", null, false);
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
}
