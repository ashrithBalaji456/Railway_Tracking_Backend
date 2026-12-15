package com.example.railtracker.service;

import com.example.railtracker.client.RailRadarClient;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainExceptionSummaryDTO;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.exception.ApiException;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainDisruptionRecordRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.impl.TrainDisruptionServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "app.cache.in-memory-fallback=true")
class TrainDisruptionServiceDbPersistenceTest {

    @MockBean
    private RailRadarClient railRadarClient;

    @Autowired
    private TrainRepository trainRepository;

    @Autowired
    private TrainDisruptionRecordRepository recordRepository;

    @Autowired
    private TrainDisruptionService cachedDisruptionService;

    @Autowired(required = false)
    private CacheManager cacheManager;

    private TrainDisruptionServiceImpl service;

    @BeforeEach
    void setUp() {
        recordRepository.deleteAll();
        service = new TrainDisruptionServiceImpl(railRadarClient, trainRepository, recordRepository);
    }

    @Test
    void testPersistsByDateAndServesFromPostgresDuringRateLimitAndPastDateLookup() {
        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
        String yesterday = LocalDate.now(ZoneId.of("Asia/Kolkata")).minusDays(1).toString();

        TrainExceptionDTO todayEx = new TrainExceptionDTO(
                "12511", "Rapti Sagar SF Express", "Superfast", today,
                "GKP", "Gorakhpur Jn", "TVCN", "Thiruvananthapuram North",
                "RESCHEDULED", "RESCHEDULED", "Rescheduled by 30 mins",
                List.of(), today + "T05:00:00Z", "Sun,Thu,Fri", 3242, 3427
        );
        TrainExceptionDTO pastEx = new TrainExceptionDTO(
                "12721", "Dakshin SF Express", "Superfast", yesterday,
                "HYB", "Hyderabad", "NZM", "Nizamuddin",
                "DIVERTED", "DIVERTED", "Diverted via Kazipet bypass",
                List.of(), yesterday + "T08:00:00Z", "Daily", 1670, 1800
        );

        when(railRadarClient.getTrainExceptions(null)).thenReturn(List.of(todayEx, pastEx));

        // 1st force sync populates Postgres partitioned by effectiveDate
        List<TrainExceptionDTO> first = service.getExceptions("ALL", today, true);
        assertEquals(2, first.size());
        verify(railRadarClient, times(1)).getTrainExceptions(null);

        // Simulated RailRadar 429 rate-limit on manual refresh -> must fall back to Postgres without crashing
        when(railRadarClient.getTrainExceptions(null))
                .thenThrow(new ApiException("Live railway data is temporarily rate-limited."));
        List<TrainExceptionDTO> resilientFallback = service.getExceptions("ALL", today, true);
        assertFalse(resilientFallback.isEmpty());
        assertEquals("12511", resilientFallback.get(0).trainNumber());

        // Past-date query reads purely from Postgres (0 RailRadar calls)
        List<TrainExceptionDTO> pastList = service.getExceptions("ALL", yesterday, false);
        assertEquals(1, pastList.size());
        assertEquals("12721", pastList.get(0).trainNumber());

        // Train lookup on running past date returns its diverted record
        Optional<TrainExceptionDTO> lookupPast = service.findDisruptionForTrainOnDate("12721", yesterday);
        assertTrue(lookupPast.isPresent());
        assertEquals("DIVERTED", lookupPast.get().primaryType());
        assertTrue(lookupPast.get().message().contains("Diverted via Kazipet"));

        verify(railRadarClient, times(2)).getTrainExceptions(null);
    }

    @Test
    void testSeparatesPartiallyCancelledFromFullCancelledInFilterAndSummary() {
        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

        TrainExceptionDTO fullCancel = new TrainExceptionDTO(
                "17001", "Full Cancel Express", "Express", today,
                "HYB", "Hyderabad", "SC", "Secunderabad",
                "CANCELLED", "CANCELLED", "Train is Cancelled",
                List.of(), today + "T05:00:00Z", "Daily", 200, 240
        );
        TrainExceptionDTO partialCancel = new TrainExceptionDTO(
                "17002", "Short Terminated Express", "Express", today,
                "BZA", "Vijayawada", "KZJ", "Kazipet Jn",
                "PARTIALLY_CANCELLED", "PARTIALLY_CANCELLED", "Short Terminated at Warangal (WL)",
                List.of(), today + "T06:00:00Z", "Daily", 300, 320
        );

        when(railRadarClient.getTrainExceptions(null)).thenReturn(List.of(fullCancel, partialCancel));
        when(railRadarClient.getTrainExceptionsSummary()).thenReturn(null);

        service.getExceptions("ALL", today, true);

        List<TrainExceptionDTO> partials = service.getExceptions("PARTIALLY_CANCELLED", today, false);
        assertEquals(1, partials.size());
        assertEquals("17002", partials.get(0).trainNumber());

        List<TrainExceptionDTO> fulls = service.getExceptions("CANCELLED", today, false);
        assertEquals(1, fulls.size());
        assertEquals("17001", fulls.get(0).trainNumber());

        var summary = service.getExceptionsSummary();
        assertEquals(2, summary.total());
        assertEquals(1, summary.cancelled());
        assertEquals(1, summary.partiallyCancelled());
    }

    @Test
    void testTodayModeReturnsMultiDayActiveBatchWhileExplicitDateFiltersByStartDate() {
        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
        String yesterday = LocalDate.now(ZoneId.of("Asia/Kolkata")).minusDays(1).toString();
        String twoDaysAgo = LocalDate.now(ZoneId.of("Asia/Kolkata")).minusDays(2).toString();

        TrainExceptionDTO todayEx = new TrainExceptionDTO(
                "12724", "Telangana Express", "Superfast", today,
                "HYB", "Hyderabad", "NDLS", "New Delhi",
                "CANCELLED", "CANCELLED", "Cancelled",
                List.of(), today + "T05:00:00Z", "Daily", 1670, 1800
        );
        TrainExceptionDTO yesterdayEx = new TrainExceptionDTO(
                "12626", "Kerala Express", "Superfast", yesterday,
                "TVCN", "Thiruvananthapuram", "NDLS", "New Delhi",
                "DIVERTED", "DIVERTED", "Diverted via Nagda",
                List.of(), today + "T05:00:00Z", "Daily", 3032, 3000
        );
        TrainExceptionDTO twoDaysAgoEx = new TrainExceptionDTO(
                "12511", "Rapti Sagar Express", "Superfast", twoDaysAgo,
                "GKP", "Gorakhpur", "TVCN", "Thiruvananthapuram",
                "RESCHEDULED", "RESCHEDULED", "Rescheduled",
                List.of(), today + "T05:00:00Z", "Daily", 3242, 3427
        );

        when(railRadarClient.getTrainExceptions(null)).thenReturn(List.of(todayEx, yesterdayEx, twoDaysAgoEx));

        // Initial sync stores all three under their respective startDates with today's fetchedAt
        service.getExceptions("ALL", today, true);

        // Today (date == null) returns all 3 currently active multi-day trains from Postgres (0 extra API calls)
        List<TrainExceptionDTO> allActiveToday = service.getExceptions("ALL", null, false);
        assertEquals(3, allActiveToday.size());

        // Specific date returns only trains whose rake started on that date
        List<TrainExceptionDTO> startedTodayOnly = service.getExceptions("ALL", today, false);
        assertEquals(1, startedTodayOnly.size());
        assertEquals("12724", startedTodayOnly.get(0).trainNumber());

        List<TrainExceptionDTO> startedYesterdayOnly = service.getExceptions("ALL", yesterday, false);
        assertEquals(1, startedYesterdayOnly.size());
        assertEquals("12626", startedYesterdayOnly.get(0).trainNumber());

        verify(railRadarClient, times(1)).getTrainExceptions(null);
    }

    @Test
    void testConcurrentExceptionsSummaryCallsAreDeduplicatedToSingleUpstreamCall() throws Exception {
        if (cacheManager != null) {
            Cache summaryCache = cacheManager.getCache("train:exceptions:summary");
            if (summaryCache != null) {
                summaryCache.clear();
            }
        }

        TrainExceptionSummaryDTO expected = new TrainExceptionSummaryDTO(120, 45, 25, 10, 15, 30, 20, "2026-12-15T16:35:00Z");
        when(railRadarClient.getTrainExceptionsSummary()).thenAnswer(inv -> {
            Thread.sleep(100);
            return expected;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);
        Callable<TrainExceptionSummaryDTO> call = () -> {
            startGate.await();
            return cachedDisruptionService.getExceptionsSummary();
        };

        Future<TrainExceptionSummaryDTO> f1 = pool.submit(call);
        Future<TrainExceptionSummaryDTO> f2 = pool.submit(call);
        startGate.countDown();

        assertEquals(expected, f1.get());
        assertEquals(expected, f2.get());
        pool.shutdownNow();

        verify(railRadarClient, times(1)).getTrainExceptionsSummary();
    }

    @Test
    void testResolvesSkippedHaltsForDivertedSpanUsingLocalTrainStationsZeroApiCalls() {
        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

        Train train = new Train("13240", "Kota - Patna Express", "Express", "EXPRESS", "KOTA", "PNBE", 1100, 1200, "Daily");
        Station lko = new Station(); lko.setStationCode("LKO"); lko.setStationName("Lucknow Charbagh");
        Station passStop = new Station(); passStop.setStationCode("PASS1"); passStop.setStationName("Intermediate Cabin");
        Station sln = new Station(); sln.setStationCode("SLN"); sln.setStationName("Sultanpur");
        Station jop = new Station(); jop.setStationCode("JOP"); jop.setStationName("Jaunpur City");
        Station bsb = new Station(); bsb.setStationCode("BSB"); bsb.setStationName("Varanasi");

        List<TrainStation> stops = List.of(
                new TrainStation(train, lko, 1, LocalTime.of(10, 0), LocalTime.of(10, 10), 1, 1, 10, "STOPPING", true, 100.0),
                new TrainStation(train, passStop, 2, LocalTime.of(10, 40), LocalTime.of(10, 40), 1, 1, 0, "PASS_THROUGH", false, 140.0),
                new TrainStation(train, sln, 3, LocalTime.of(12, 0), LocalTime.of(12, 2), 1, 1, 2, "STOPPING", true, 240.0),
                new TrainStation(train, jop, 4, LocalTime.of(13, 15), LocalTime.of(13, 17), 1, 1, 2, "STOPPING", true, 320.0),
                new TrainStation(train, bsb, 5, LocalTime.of(14, 30), LocalTime.of(14, 40), 1, 1, 10, "STOPPING", true, 400.0)
        );

        TrainStationRepository tsRepoMock = mock(TrainStationRepository.class);
        when(tsRepoMock.findByTrainNumberWithStationsOrderBySequenceNumberAsc("13240")).thenReturn(stops);

        TrainDisruptionServiceImpl svcWithRouteRepo = new TrainDisruptionServiceImpl(
                railRadarClient, trainRepository, recordRepository, tsRepoMock
        );

        TrainExceptionDTO divertedEx = new TrainExceptionDTO(
                "13240", "Kota - Patna Express", "Express", today,
                "KOTA", "Kota Jn", "PNBE", "Patna Jn",
                "DIVERTED", "DIVERTED", "Between Lucknow Charbagh (LKO) and Varanasi (BSB) via alternate route",
                List.of(), today + "T05:00:00Z"
        );
        when(railRadarClient.getTrainExceptions(null)).thenReturn(List.of(divertedEx));

        List<TrainExceptionDTO> result = svcWithRouteRepo.getExceptions("DIVERTED", today, true);
        assertEquals(1, result.size());
        assertEquals(List.of("Sultanpur (SLN)", "Jaunpur City (JOP)"), result.get(0).skippedStations());

        // Also verify DB persisted skipped_stations_json restores cleanly without calling RailRadar
        List<TrainExceptionDTO> fromDb = service.getExceptions("DIVERTED", today, false);
        assertEquals(1, fromDb.size());
        assertEquals(List.of("Sultanpur (SLN)", "Jaunpur City (JOP)"), fromDb.get(0).skippedStations());
    }

    @Test
    void testResolvesSkippedHaltsForOffRouteCabinUsingCoordinateJunctionSnap() {
        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

        Train train = new Train("22503", "Dibrugarh Vivek SF Express", "Superfast", "SF", "CAPE", "DBRG", 4189, 4500, "Daily");
        Station kpd = new Station(); kpd.setStationCode("KPD"); kpd.setStationName("Katpadi"); kpd.setLatitude(12.9727); kpd.setLongitude(79.1353);
        Station pak = new Station(); pak.setStationCode("PAK"); pak.setStationName("Pakala Jn"); pak.setLatitude(13.4530); pak.setLongitude(79.1150);
        Station tpty = new Station(); tpty.setStationCode("TPTY"); tpty.setStationName("Tirupati"); tpty.setLatitude(13.6276); tpty.setLongitude(79.4190);
        Station ru = new Station(); ru.setStationCode("RU"); ru.setStationName("Renigunta Jn"); ru.setLatitude(13.6363); ru.setLongitude(79.5063);
        Station gdr = new Station(); gdr.setStationCode("GDR"); gdr.setStationName("Gudur Jn"); gdr.setLatitude(14.1482); gdr.setLongitude(79.8451);

        Station mlpmCabin = new Station();
        mlpmCabin.setStationCode("MLPM");
        mlpmCabin.setStationName("Melpakkam Cabin");
        mlpmCabin.setLatitude(13.0810);
        mlpmCabin.setLongitude(79.6400);

        List<TrainStation> stops = List.of(
                new TrainStation(train, kpd, 1, LocalTime.of(9, 55), LocalTime.of(10, 0), 1, 1, 5, "STOPPING", true, 879.0),
                new TrainStation(train, pak, 2, LocalTime.of(11, 10), LocalTime.of(11, 12), 1, 1, 2, "STOPPING", true, 941.0),
                new TrainStation(train, tpty, 3, LocalTime.of(11, 59), LocalTime.of(12, 1), 1, 1, 2, "STOPPING", true, 983.0),
                new TrainStation(train, ru, 4, LocalTime.of(12, 10), LocalTime.of(12, 20), 1, 1, 10, "STOPPING", true, 993.0),
                new TrainStation(train, gdr, 5, LocalTime.of(13, 35), LocalTime.of(13, 37), 1, 1, 2, "STOPPING", true, 1077.0)
        );

        TrainStationRepository tsRepoMock = mock(TrainStationRepository.class);
        when(tsRepoMock.findByTrainNumberWithStationsOrderBySequenceNumberAsc("22503")).thenReturn(stops);
        StationRepository stRepoMock = mock(StationRepository.class);
        when(stRepoMock.findByStationCode("MLPM")).thenReturn(Optional.of(mlpmCabin));

        TrainDisruptionServiceImpl svcWithCabinSnap = new TrainDisruptionServiceImpl(
                railRadarClient, trainRepository, recordRepository, tsRepoMock, stRepoMock
        );

        TrainExceptionDTO divertedEx = new TrainExceptionDTO(
                "22503", "Dibrugarh Vivek SF Express", "Superfast", today,
                "CAPE", "Kanniyakumari", "DBRG", "Dibrugarh",
                "DIVERTED", "DIVERTED", "Train is Diverted between: MELPAKKAM(MLPM) to GUDUR JN(GDR)",
                List.of(), today + "T05:00:00Z"
        );
        when(railRadarClient.getTrainExceptions(null)).thenReturn(List.of(divertedEx));

        List<TrainExceptionDTO> result = svcWithCabinSnap.getExceptions("DIVERTED", today, true);
        assertEquals(1, result.size());
        assertEquals(List.of("Pakala Jn (PAK)", "Tirupati (TPTY)", "Renigunta Jn (RU)"), result.get(0).skippedStations());
    }
}
