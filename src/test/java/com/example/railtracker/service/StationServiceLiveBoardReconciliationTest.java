package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.LiveStationBoardResponse;
import com.example.railtracker.dto.LiveStationBoardResponse.LiveStationBoardTrain;
import com.example.railtracker.dto.LiveStationBoardResponse.StationCodeName;
import com.example.railtracker.dto.LiveStationBoardResponse.StationInfo;
import com.example.railtracker.dto.LiveStationBoardResponse.WindowInfo;
import com.example.railtracker.dto.StationPassType;
import com.example.railtracker.dto.StationTrainLiveStatus;
import com.example.railtracker.dto.TrainLiveStatusDto;
import com.example.railtracker.dto.TrainLiveStatusDto.StationStatusDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.impl.StationServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import java.time.LocalDate;
import java.time.Duration;
import com.example.railtracker.dto.StationBoardTrainDto;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import static org.mockito.Mockito.*;

class StationServiceLiveBoardReconciliationTest {

        private StationRepository stationRepository;
        private RailwayDataProvider railwayDataProvider;
        private TrainStationRepository trainStationRepository;
        private TrainRepository trainRepository;
        private TrainService trainService;
        private CacheManager cacheManager;
        private Cache trainLiveCache;
        private StationServiceImpl stationServiceImpl;

        @BeforeEach
        void setUp() {
                stationRepository = mock(StationRepository.class);
                railwayDataProvider = mock(RailwayDataProvider.class);
                trainStationRepository = mock(TrainStationRepository.class);
                trainRepository = mock(TrainRepository.class);
                trainService = mock(TrainService.class);

                cacheManager = mock(CacheManager.class);
                trainLiveCache = mock(Cache.class);
                when(cacheManager.getCache("train:live")).thenReturn(trainLiveCache);

                stationServiceImpl = new StationServiceImpl(
                                stationRepository,
                                railwayDataProvider,
                                trainStationRepository,
                                trainRepository,
                                trainService);
                stationServiceImpl.setCacheManager(cacheManager);

                Station mci = new Station();
                mci.setStationCode("MCI");
                mci.setStationName("Mancherial");
                mci.setLatitude(18.86);
                mci.setLongitude(79.46);
                when(stationRepository.findByStationCode("MCI")).thenReturn(Optional.of(mci));
                when(stationRepository.findByStationCodeIn(anySet())).thenReturn(List.of(mci));
        }

        private LiveStationBoardTrain createTestTrain(String trainNumber, String scheduledArr, String scheduledDep,
                        String expectedArr, String expectedDep,
                        StationTrainLiveStatus status, String actArr, String actDep) {
                return new LiveStationBoardTrain(
                                trainNumber,
                                "Singareni MEMU Express",
                                "MEMU",
                                new StationCodeName("SRUR", "Sirpur Town"),
                                new StationCodeName("BDCR", "Bhadrachalam Road"),
                                StationPassType.STOPPING,
                                scheduledArr,
                                scheduledDep,
                                expectedArr,
                                expectedDep,
                                10,
                                "3",
                                status,
                                "DAILY",
                                actArr,
                                actDep,
                                "2026-11-01");
        }

        @Test
        void testConfirmedArrivalWithoutDeparture_ResolvesToAtStation() {
                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                String actArr = now.minusMinutes(5).format(DateTimeFormatter.ofPattern("HH:mm"));
                String expDep = now.plusMinutes(10).format(DateTimeFormatter.ofPattern("HH:mm"));

                LiveStationBoardTrain train = createTestTrain("17034", "13:30", "13:45", actArr, expDep,
                                StationTrainLiveStatus.UPCOMING, actArr, null);

                LiveStationBoardResponse rawResponse = new LiveStationBoardResponse(
                                new StationInfo("MCI", "Mancherial", "Mancherial", 18.86, 79.46),
                                new WindowInfo("13:00", "17:00", 4),
                                List.of(train));
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4)).thenReturn(rawResponse);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, false);

                assertNotNull(result);
                assertEquals(1, result.trains().size());
                assertEquals(StationTrainLiveStatus.AT_STATION, result.trains().get(0).liveStatus());
                assertNull(result.trains().get(0).actualDeparture());
        }

        @Test
        void testConfirmedDeparture_ResolvesToDeparted() {
                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                String actDep = now.minusMinutes(3).format(DateTimeFormatter.ofPattern("HH:mm"));

                LiveStationBoardTrain train = createTestTrain("17034", "13:30", "13:45", "13:38", "13:48",
                                StationTrainLiveStatus.UPCOMING, "13:38", actDep);

                LiveStationBoardResponse rawResponse = new LiveStationBoardResponse(
                                new StationInfo("MCI", "Mancherial", "Mancherial", 18.86, 79.46),
                                new WindowInfo("13:00", "17:00", 4),
                                List.of(train));
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4)).thenReturn(rawResponse);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, false);

                assertNotNull(result);
                assertEquals(1, result.trains().size());
                assertEquals(StationTrainLiveStatus.DEPARTED, result.trains().get(0).liveStatus());
        }

        @Test
        void testElapsedPredictedArrival_WithoutReliableEvidence_RemainsUpcoming() {
                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                // Expected arrival passed 3 minutes ago, but no actual arrival telemetry and
                // trainService has no at-station telemetry
                String pastArr = now.minusMinutes(3).format(DateTimeFormatter.ofPattern("HH:mm"));
                String futureDep = now.plusMinutes(5).format(DateTimeFormatter.ofPattern("HH:mm"));

                LiveStationBoardTrain train = createTestTrain("17034", "13:30", "13:45", pastArr, futureDep,
                                StationTrainLiveStatus.UPCOMING, null, null);

                LiveStationBoardResponse rawResponse = new LiveStationBoardResponse(
                                new StationInfo("MCI", "Mancherial", "Mancherial", 18.86, 79.46),
                                new WindowInfo("13:00", "17:00", 4),
                                List.of(train));
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4)).thenReturn(rawResponse);
                // trainService has no live record or train is running between stations
                when(trainService.getTrainLiveStatus(eq("17034"), anyString())).thenReturn(null);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, false);

                assertNotNull(result);
                assertEquals(1, result.trains().size());
                // Must NOT be falsely confirmed as AT_STATION without reliable evidence
                assertEquals(StationTrainLiveStatus.UPCOMING, result.trains().get(0).liveStatus());
        }

        @Test
        void testReliableTrainTrackingTelemetry_PromotesUpcomingToAtStation() {
                LocalTime now = LocalTime.now(ZoneId.of("Asia/Kolkata"));
                String pastArr = now.minusMinutes(3).format(DateTimeFormatter.ofPattern("HH:mm"));
                String futureDep = now.plusMinutes(5).format(DateTimeFormatter.ofPattern("HH:mm"));

                LiveStationBoardTrain train = createTestTrain("17034", "13:30", "13:45", pastArr, futureDep,
                                StationTrainLiveStatus.UPCOMING, null, null);

                LiveStationBoardResponse rawResponse = new LiveStationBoardResponse(
                                new StationInfo("MCI", "Mancherial", "Mancherial", 18.86, 79.46),
                                new WindowInfo("13:00", "17:00", 4),
                                List.of(train));
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4)).thenReturn(rawResponse);

                // trainService GPS telemetry confirms train is AT_STATION at MCI
                StationStatusDto mciStop = new StationStatusDto(
                                "MCI", "Mancherial", 10, pastArr, futureDep, pastArr, futureDep, 10, "AT_STATION",
                                true, "3", pastArr, null, false);
                TrainLiveStatusDto liveStatus = new TrainLiveStatusDto(
                                "17034", "Singareni MEMU Express", "AT_STATION",
                                "MCI", "Mancherial", "RDM", "Ramagundam",
                                10, 18.86, 79.46, 0.0, 110.0, 0.5,
                                "at-station at Mancherial", LocalDateTime.now(), List.of(mciStop),
                                false, false, false, null, List.of(), "2026-11-01");
                when(trainService.getTrainLiveStatus(eq("17034"), anyString())).thenReturn(liveStatus);
                when(trainLiveCache.get(startsWith("17034"))).thenReturn(() -> liveStatus);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, false);

                assertNotNull(result);
                assertEquals(1, result.trains().size());
                assertEquals(StationTrainLiveStatus.AT_STATION, result.trains().get(0).liveStatus());
        }

        @Test
        void testPlatformDwell_NotRestrictedBy7MinuteDepartureGracePeriod() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                // Train arrived 12 minutes ago (beyond 7 mins), scheduled departure is in 3
                // minutes
                String actArr = nowIst.minusMinutes(12).format(DateTimeFormatter.ofPattern("HH:mm"));
                String expDep = nowIst.plusMinutes(3).format(DateTimeFormatter.ofPattern("HH:mm"));

                LiveStationBoardTrain train = createTestTrain("17034", "13:30", "13:45", actArr, expDep,
                                StationTrainLiveStatus.AT_STATION, actArr, null);

                // Verify shouldIncludeInLiveBoard retains the train during its 15-minute dwell
                boolean included = stationServiceImpl.shouldIncludeInLiveBoard(train, nowIst, nowIst.plusHours(4));
                assertTrue(included, "Train must remain included on the board throughout its platform dwell");
        }

        @Test
        void testRecentlyDepartedTrain_RetainedWithin20Minutes_AndDroppedAfter() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));

                // Train departed 15 minutes ago (within 20m grace period)
                String recentDep = nowIst.minusMinutes(15).format(DateTimeFormatter.ofPattern("HH:mm"));
                LiveStationBoardTrain trainRecent = createTestTrain("17034", "13:30", "13:45", "13:38", recentDep,
                                StationTrainLiveStatus.DEPARTED, "13:38", recentDep);
                assertTrue(stationServiceImpl.shouldIncludeInLiveBoard(trainRecent, nowIst, nowIst.plusHours(4)),
                                "Recently departed train (15m ago) must be retained on the board within 20m window");

                // Train departed 25 minutes ago (exceeded 20m grace period)
                String oldDep = nowIst.minusMinutes(25).format(DateTimeFormatter.ofPattern("HH:mm"));
                LiveStationBoardTrain trainOld = createTestTrain("17034", "13:30", "13:45", "13:38", oldDep,
                                StationTrainLiveStatus.DEPARTED, "13:38", oldDep);
                assertFalse(stationServiceImpl.shouldIncludeInLiveBoard(trainOld, nowIst, nowIst.plusHours(4)),
                                "Departed train older than 20 minutes must be dropped from the board");
        }

        @Test
        void testContinuingPlatformDwell_RetainedUpTo2Hours_AndDroppedAfter() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));

                // Continuing stopping train holding for 35m past expected departure (within 2h limit)
                String arr35 = nowIst.minusMinutes(50).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                String dep35 = nowIst.minusMinutes(35).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                LiveStationBoardTrain holdingTrain = createTestTrain("17034", "13:00", "13:15", arr35, dep35,
                                StationTrainLiveStatus.AT_STATION, arr35, null);

                assertTrue(stationServiceImpl.shouldIncludeInLiveBoard(holdingTrain, nowIst, nowIst.plusHours(4)),
                                "Continuing train arrived and holding at platform without departure must stay visible up to 2 hours");

                // Stale dwell beyond 2 hours (125m past expected departure)
                String staleArr = nowIst.minusMinutes(140).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                String staleDep = nowIst.minusMinutes(125).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                LiveStationBoardTrain staleTrain = createTestTrain("17034", "11:00", "11:15", staleArr, staleDep,
                                StationTrainLiveStatus.AT_STATION, staleArr, null);

                assertFalse(stationServiceImpl.shouldIncludeInLiveBoard(staleTrain, nowIst, nowIst.plusHours(4)),
                                "Train dwelling older than 2 hours past expected departure without departure must be dropped");
        }

        @Test
        void testDelayedIntoWindow_TrainScheduled7HoursAgo_IsIncludedWhenDelayBringsItIntoWindow() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                // Train scheduled 7 hours 20 minutes ago (440 mins ago)
                LocalTime schTime = nowIst.minusMinutes(440).toLocalTime();
                int delayMinutes = 470; // Expected passage in 30 mins (inside the 4-hour window)

                com.example.railtracker.dto.StationBoardTrainDto keralaExp = new com.example.railtracker.dto.StationBoardTrainDto(
                                "12626", "Kerala Express", "SUPERFAST", "DAILY", "NDLS", "TVC",
                                schTime, schTime.plusMinutes(5), null, null, null,
                                "STOPPING", true, "SCHEDULED", 1, 1, "1");

                when(railwayDataProvider.getLiveStationBoardDetails(eq("MCI"), anyInt())).thenReturn(null);
                when(railwayDataProvider.getStationBoard(eq("MCI"), anyBoolean()))
                                .thenReturn(List.of(keralaExp));

                // Cache live telemetry showing 470 minutes delay
                StationStatusDto stop = new StationStatusDto(
                                "MCI", "Mancherial", 10, null, null, null, null, delayMinutes, "UPCOMING",
                                true, "1", null, null, false);
                TrainLiveStatusDto liveStatus = new TrainLiveStatusDto(
                                "12626", "Kerala Express", "RUNNING",
                                "SKZR", "Sirpur Kaghaznagar", "MCI", "Mancherial",
                                delayMinutes, 19.35, 79.48, 85.0, 160.0, 35.0,
                                "Departed SKZR, approaching MCI", LocalDateTime.now(), List.of(stop),
                                false, false, false, null, List.of(), nowIst.minusMinutes(440).toLocalDate().toString());

                when(trainLiveCache.get(startsWith("12626"))).thenReturn(() -> liveStatus);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, true);

                assertNotNull(result);
                assertEquals(1, result.trains().size(), "Train delayed by 7+ hours whose expected passage is in 30 mins must be included");
                LiveStationBoardTrain t = result.trains().get(0);
                assertEquals("12626", t.trainNumber());
                assertEquals(470, t.delayMinutes());
                assertEquals(StationTrainLiveStatus.UPCOMING, t.liveStatus());
        }

        @Test
        void testDelayedOutOfWindow_TrainScheduledInWindow_IsExcludedWhenDelayPushesPastWindowEnd() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                // Train scheduled in 30 mins (inside 2h window)
                LocalTime schTime = nowIst.plusMinutes(30).toLocalTime();
                int delayMinutes = 180; // 3 hours delay pushes expected arrival to 3h 30m (outside 2h window)

                com.example.railtracker.dto.StationBoardTrainDto delayedOutTrain = new com.example.railtracker.dto.StationBoardTrainDto(
                                "12722", "Dakshin Express", "SUPERFAST", "DAILY", "NZM", "HYB",
                                schTime, schTime.plusMinutes(5), null, null, null,
                                "STOPPING", true, "SCHEDULED", 1, 1, "1");

                when(railwayDataProvider.getLiveStationBoardDetails(eq("MCI"), anyInt())).thenReturn(null);
                when(railwayDataProvider.getStationBoard(eq("MCI"), anyBoolean()))
                                .thenReturn(List.of(delayedOutTrain));

                // Cache live telemetry showing 180 minutes delay
                StationStatusDto stop = new StationStatusDto(
                                "MCI", "Mancherial", 10, null, null, null, null, delayMinutes, "UPCOMING",
                                true, "1", null, null, false);
                TrainLiveStatusDto liveStatus = new TrainLiveStatusDto(
                                "12722", "Dakshin Express", "RUNNING",
                                "BPQ", "Balharshah", "MCI", "Mancherial",
                                delayMinutes, 19.8, 79.3, 70.0, 150.0, 90.0,
                                "Delayed by 3 hours", LocalDateTime.now(), List.of(stop),
                                false, false, false, null, List.of(), nowIst.toLocalDate().toString());

                when(trainLiveCache.get(startsWith("12722"))).thenReturn(() -> liveStatus);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 2, true);

                assertNotNull(result);
                assertEquals(0, result.trains().size(), "Train delayed 3h past 2h window must be excluded");
        }
        @Test
        @DisplayName("Multi-day train with timetable default arrivalDay=1 delayed 7+ hours into current window must be discovered and included")
        void testMultiDayTrainDelayedIntoWindow_DiscoveredAndIncluded() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                ZonedDateTime scheduledYesterday = nowIst.minusHours(7);
                LocalDate yesterday = scheduledYesterday.toLocalDate();
                LocalTime schTime = scheduledYesterday.toLocalTime();

                StationBoardTrainDto keralaExpress = new StationBoardTrainDto(
                                "12626", "Kerala Express", "SUPERFAST", "DAILY", "NDLS", "TVC",
                                schTime, schTime.plusMinutes(2), null, null, null,
                                "STOPPING", true, "SCHEDULED", 1, 1, "1");

                when(railwayDataProvider.getLiveStationBoardDetails(eq("WL"), anyInt())).thenReturn(null);
                when(railwayDataProvider.getStationBoard(eq("WL"), anyBoolean()))
                                .thenReturn(List.of(keralaExpress));

                LocalDate originStartDate = yesterday.minusDays(1);
                // Calculate delay so that (scheduledYesterday + delay) falls inside [nowIst, nowIst + 4 hours]
                ZonedDateTime targetExpected = nowIst.plusHours(1);
                long delayMinutes = Duration.between(scheduledYesterday, targetExpected).toMinutes();
                String scheduledArrIso = scheduledYesterday.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

                StationStatusDto stop = new StationStatusDto(
                                "WL", "Warangal", 206, scheduledArrIso, scheduledArrIso, null, null, (int) delayMinutes, "UPCOMING",
                                true, "1", null, null, true);

                TrainLiveStatusDto liveStatus = new TrainLiveStatusDto(
                                "12626", "Kerala Express", "RUNNING",
                                "HSP", "Hasanparti Road", "WL", "Warangal",
                                (int) delayMinutes, 17.9, 79.5, 69.0, 180.0, 45.0,
                                "Departed at Hasanparti Road", LocalDateTime.now(), List.of(stop),
                                false, false, false, null, List.of(), originStartDate.toString());

                Station wlStation = new Station("WL", "Warangal", "Warangal", "Telangana", 17.969, 79.598);
                when(stationRepository.findByStationCode("WL")).thenReturn(Optional.of(wlStation));
                when(stationRepository.findByStationCodeIn(anySet())).thenReturn(List.of(wlStation));

                when(trainLiveCache.get("12626_current")).thenReturn(() -> liveStatus);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("WL", 4, true);

                assertNotNull(result);
                assertEquals(1, result.trains().size(), "Multi-day delayed train must be included in the live station board");
                LiveStationBoardResponse.LiveStationBoardTrain train = result.trains().get(0);
                assertEquals("12626", train.trainNumber());
                assertEquals(Integer.valueOf((int) delayMinutes), train.delayMinutes());
                assertEquals("1", train.platform());
                assertEquals(originStartDate.toString(), train.journeyDate().substring(0, 10));
        }

        @Test
        @DisplayName("23-hour delayed train from yesterday recovered via 36h cache lookback")
        void test23HourDelayedTrain_RecoveredFrom36HourCacheLookback() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                ZonedDateTime scheduledYesterday = nowIst.minusHours(23);
                LocalTime schTime = scheduledYesterday.toLocalTime();
                String runDayYesterday = scheduledYesterday.getDayOfWeek().name().substring(0, 3);
                int delayMinutes = 23 * 60 + 30; // Arrives 30 mins from now

                StationBoardTrainDto delayedTrain = new StationBoardTrainDto(
                                "12724", "Telangana Express", "SUPERFAST", runDayYesterday, "NDLS", "HYB",
                                schTime, schTime.plusMinutes(5), null, null, null,
                                "STOPPING", true, "SCHEDULED", 1, 1, "1");

                when(railwayDataProvider.getLiveStationBoardDetails(eq("MCI"), anyInt())).thenReturn(null);
                when(railwayDataProvider.getStationBoard(eq("MCI"), anyBoolean())).thenReturn(List.of(delayedTrain));

                String schArrIso = scheduledYesterday.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                StationStatusDto stop = new StationStatusDto(
                                "MCI", "Mancherial", 10, schArrIso, schArrIso, null, null, delayMinutes, "UPCOMING",
                                true, "1", null, null, false);
                LocalDate journeyStart = scheduledYesterday.toLocalDate();
                TrainLiveStatusDto liveStatus = new TrainLiveStatusDto(
                                "12724", "Telangana Express", "RUNNING",
                                "BPQ", "Balharshah", "MCI", "Mancherial",
                                delayMinutes, 19.35, 79.48, 80.0, 200.0, 40.0,
                                "Running 23h 30m late", LocalDateTime.now(), List.of(stop),
                                false, false, false, null, List.of(), journeyStart.toString());

                when(trainLiveCache.get(eq("12724_" + journeyStart))).thenReturn(() -> liveStatus);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, true);

                assertNotNull(result);
                assertEquals(1, result.trains().size(), "23-hour delayed train must be recovered via 36h lookback");
                assertEquals("12724", result.trains().get(0).trainNumber());
                assertEquals(delayMinutes, result.trains().get(0).delayMinutes());
                assertEquals(StationTrainLiveStatus.UPCOMING, result.trains().get(0).liveStatus());
        }

        @Test
        @DisplayName("Snapshot ledger reconciles train RailRadar dropped after departure and retains it for 20m")
        void testSnapshotLedger_RecoversDisappearedTrainUponDeparture() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                String jDate = nowIst.toLocalDate().toString();
                String expArrIso = nowIst.plusMinutes(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

                LiveStationBoardTrain initialTrain = new LiveStationBoardTrain(
                                "17034", "Singareni MEMU Express", "MEMU",
                                new StationCodeName("SRUR", "Sirpur Town"),
                                new StationCodeName("BDCR", "Bhadrachalam Road"),
                                StationPassType.STOPPING,
                                "13:39", "13:40", expArrIso, expArrIso,
                                20, "2", StationTrainLiveStatus.UPCOMING,
                                "DAILY", null, null, jDate);

                StationInfo stInfo = new StationInfo("MCI", "MANCHIRYAL", "Mancherial", 18.86, 79.46);
                WindowInfo winInfo = new WindowInfo("13:30", "17:30", 4);

                // First refresh: RailRadar shows 17034 as UPCOMING
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4))
                                .thenReturn(new LiveStationBoardResponse(stInfo, winInfo, List.of(initialTrain)))
                                .thenReturn(new LiveStationBoardResponse(stInfo, winInfo, List.of()));
                when(railwayDataProvider.getStationBoard(eq("MCI"), anyBoolean())).thenReturn(List.of());

                LiveStationBoardResponse first = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, true);
                assertEquals(1, first.trains().size());

                // Second refresh: RailRadar drops 17034 after it departed 8 minutes ago
                String actArrIso = nowIst.minusMinutes(10).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                String actDepIso = nowIst.minusMinutes(8).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                StationStatusDto depStop = new StationStatusDto(
                                "MCI", "Mancherial", 5, "13:39", "13:40", actArrIso, actDepIso, 20, "departed",
                                true, "2", null, null, false);
                TrainLiveStatusDto departedLive = new TrainLiveStatusDto(
                                "17034", "Singareni MEMU Express", "RUNNING",
                                "RDM", "Ramagundam", "RDM", "Ramagundam",
                                20, 18.76, 79.43, 60.0, 80.0, 15.0,
                                "Departed MCI", LocalDateTime.now(), List.of(depStop),
                                false, false, false, null, List.of(), jDate);
                when(trainService.getTrainLiveStatus("17034", jDate)).thenReturn(departedLive);

                LiveStationBoardResponse second = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, true);
                assertEquals(1, second.trains().size(), "Dropped train reconciled via snapshot ledger must stay visible as DEPARTED within 20m");
                assertEquals("17034", second.trains().get(0).trainNumber());
                assertEquals(StationTrainLiveStatus.DEPARTED, second.trains().get(0).liveStatus());
        }

        @Test
        @DisplayName("Downstream station arrival clears stuck AT_STATION ghost train to DEPARTED")
        void testDownstreamProgression_ClearsStuckAtStationToDeparted() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                String jDate = nowIst.toLocalDate().toString();
                String actArrMci = nowIst.minusMinutes(12).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                String expDepMci = nowIst.plusMinutes(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

                LiveStationBoardTrain stuckTrain = new LiveStationBoardTrain(
                                "12722", "Dakshin Express", "SUPERFAST",
                                new StationCodeName("NZM", "Hazrat Nizamuddin"),
                                new StationCodeName("HYB", "Hyderabad"),
                                StationPassType.STOPPING,
                                "14:00", "14:02", actArrMci, expDepMci,
                                0, "1", StationTrainLiveStatus.AT_STATION, "DAILY", actArrMci, null, jDate);

                StationInfo stInfo = new StationInfo("MCI", "MANCHIRYAL", "Mancherial", 18.86, 79.46);
                WindowInfo winInfo = new WindowInfo("14:00", "18:00", 4);
                when(railwayDataProvider.getLiveStationBoardDetails("MCI", 4))
                                .thenReturn(new LiveStationBoardResponse(stInfo, winInfo, List.of(stuckTrain)));
                when(railwayDataProvider.getStationBoard(eq("MCI"), anyBoolean())).thenReturn(List.of());

                // Downstream stop BPA already shows actualArrival even though MCI had no actualDeparture
                String downArr = nowIst.minusMinutes(2).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                StationStatusDto mciStop = new StationStatusDto(
                                "MCI", "Mancherial", 10, "14:00", "14:02", actArrMci, null, 0, "at_station",
                                true, "1", null, null, false);
                StationStatusDto bpaStop = new StationStatusDto(
                                "BPA", "Bellampalli", 11, "14:15", "14:16", downArr, null, 0, "arrived",
                                true, "1", null, null, false);
                TrainLiveStatusDto downstreamLive = new TrainLiveStatusDto(
                                "12722", "Dakshin Express", "RUNNING",
                                "BPA", "Bellampalli", "BPA", "Bellampalli",
                                0, 19.05, 79.48, 70.0, 120.0, 5.0,
                                "At BPA", LocalDateTime.now(), List.of(mciStop, bpaStop),
                                false, false, false, null, List.of(), jDate);
                when(trainLiveCache.get(startsWith("12722"))).thenReturn(() -> downstreamLive);

                LiveStationBoardResponse result = stationServiceImpl.getLiveStationBoardDetails("MCI", 4, true);
                assertEquals(0, result.trains().size(), "Ghost AT_STATION train whose downstream station is already reached without dep time must be cleared");
        }

        @Test
        @DisplayName("PASS_THROUGH train halted unexpectedly is bounded to 20m and cleared when stale")
        void testPassThroughUnscheduledHalt_BoundedTo20Min() {
                ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
                String arr5m = nowIst.minusMinutes(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                String arr25m = nowIst.minusMinutes(25).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

                LiveStationBoardTrain freshHalt = new LiveStationBoardTrain(
                                "12295", "Sanghamitra Express", "SUPERFAST",
                                new StationCodeName("SMVB", "Bengaluru"),
                                new StationCodeName("DNR", "Danapur"),
                                StationPassType.PASS_THROUGH,
                                "14:00", "14:00", arr5m, arr5m,
                                5, "1", StationTrainLiveStatus.AT_STATION, "DAILY", arr5m, null, nowIst.toLocalDate().toString());
                assertTrue(stationServiceImpl.shouldIncludeInLiveBoard(freshHalt, nowIst, nowIst.plusHours(4)),
                                "Non-stopping train halted within 20m must be visible");

                LiveStationBoardTrain staleHalt = new LiveStationBoardTrain(
                                "12295", "Sanghamitra Express", "SUPERFAST",
                                new StationCodeName("SMVB", "Bengaluru"),
                                new StationCodeName("DNR", "Danapur"),
                                StationPassType.PASS_THROUGH,
                                "13:35", "13:35", arr25m, arr25m,
                                25, "1", StationTrainLiveStatus.AT_STATION, "DAILY", arr25m, null, nowIst.toLocalDate().toString());
                assertFalse(stationServiceImpl.shouldIncludeInLiveBoard(staleHalt, nowIst, nowIst.plusHours(4)),
                                "Non-stopping train halted > 20m must be expired so RailRadar freeze ghosts disappear");
        }
}
