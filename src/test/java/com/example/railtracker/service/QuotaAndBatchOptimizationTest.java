package com.example.railtracker.service;

import com.example.railtracker.client.RailRadarClient;
import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.AlertDto;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainLiveStatusDto;
import com.example.railtracker.entity.Alert;
import com.example.railtracker.entity.Station;
import com.example.railtracker.entity.Train;
import com.example.railtracker.entity.TrainStation;
import com.example.railtracker.entity.TravelReminder;
import com.example.railtracker.entity.User;
import com.example.railtracker.repository.AlertRepository;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.repository.TravelReminderRepository;
import com.example.railtracker.repository.UserRepository;
import com.example.railtracker.service.impl.AlertServiceImpl;
import com.example.railtracker.service.impl.TrainDisruptionServiceImpl;
import com.example.railtracker.service.impl.TrainServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QuotaAndBatchOptimizationTest {

    private TrainLiveStatusDto sampleLiveStatus(String trainNumber, int delayMinutes) {
        return new TrainLiveStatusDto(
                trainNumber, "Test Express", "RUNNING",
                "KPD", "Katpadi", "RU", "Renigunta Jn",
                delayMinutes, 12.97, 79.13, 85.0, 45.0, 0.5,
                "Running", LocalDateTime.now(), List.of(),
                false, false, false, null, List.of()
        );
    }

    @Test
    void testTravelReminderSchedulerAvoidsDoubleAndPerRowDuplicateLiveFetches() {
        TravelReminderRepository reminderRepo = mock(TravelReminderRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);
        BrevoEmailService brevo = mock(BrevoEmailService.class);
        TrainService trainService = mock(TrainService.class);

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Kolkata"));
        LocalDateTime scheduledDep = now.plusMinutes(60);
        if (!scheduledDep.toLocalDate().equals(today)) {
            scheduledDep = LocalDateTime.of(today, LocalTime.of(23, 55));
        }
        String depStr = scheduledDep.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH));

        TravelReminder r1 = new TravelReminder("1111111111", "16094", "LJN MAS Exp", today, "u1@test.com", "u1");
        r1.setBoardingStation("Katpadi (KPD)");
        r1.setDepartureTime(depStr);
        r1.setAdvanceMinutes(120);

        TravelReminder r2 = new TravelReminder("2222222222", "16094", "LJN MAS Exp", today, "u2@test.com", "u2");
        r2.setBoardingStation("Katpadi (KPD)");
        r2.setDepartureTime(depStr);
        r2.setAdvanceMinutes(120);

        when(reminderRepo.findByTravelDateAndReminderSentFalse(today)).thenReturn(List.of(r1, r2));
        when(trainService.getTrainLiveStatus("16094", today.toString())).thenReturn(sampleLiveStatus("16094", 10));
        when(brevo.sendDepartureWakeUpEmail(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(true);

        TravelReminderScheduler scheduler = new TravelReminderScheduler(reminderRepo, provider, brevo, trainService);
        scheduler.dispatchDynamicDepartureAlarms();

        // Two matching reminders triggered emails, yet trainService was queried only ONCE (with journeyDate) and direct provider ZERO times
        verify(trainService, times(1)).getTrainLiveStatus("16094", today.toString());
        verifyNoInteractions(provider);
    }

    @Test
    void testDelayAlertSchedulerDeduplicatesSameTrainAcrossUsersInSingleSweep() {
        AlertRepository alertRepo = mock(AlertRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);
        BrevoEmailService brevo = mock(BrevoEmailService.class);
        TrainService trainService = mock(TrainService.class);

        User u1 = new User("alice", "pw", "alice@test.com");
        User u2 = new User("bob", "pw", "bob@test.com");
        Alert a1 = new Alert(u1, "16094", "LJN MAS Exp", 15);
        Alert a2 = new Alert(u2, "16094", "LJN MAS Exp", 20);

        when(alertRepo.findAllActiveWithUser()).thenReturn(List.of(a1, a2));
        when(trainService.getTrainLiveStatus("16094")).thenReturn(sampleLiveStatus("16094", 35));
        when(brevo.sendTrainDelayAlertEmail(any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any(), any()))
                .thenReturn(true);

        TrainDelayAlertScheduler scheduler = new TrainDelayAlertScheduler(alertRepo, provider, brevo, trainService);
        scheduler.checkAndDispatchDelayAlerts();

        verify(trainService, times(1)).getTrainLiveStatus("16094");
        verify(brevo, times(2)).sendTrainDelayAlertEmail(any(), any(), eq("16094"), any(), eq(35), anyInt(), any(), any(), any(), any());
        verifyNoInteractions(provider);
    }

    @Test
    void testAlertServiceGetActiveAlertsRoutesThroughCachedTrainServiceAndDeduplicates() {
        AlertRepository alertRepo = mock(AlertRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);
        BrevoEmailService brevo = mock(BrevoEmailService.class);
        TrainService trainService = mock(TrainService.class);

        User u = new User("alice", "pw", "alice@test.com");
        Alert a1 = new Alert(u, "16094", "LJN MAS Exp", 15);
        Alert a2 = new Alert(u, "16094", "LJN MAS Exp", 30);

        when(alertRepo.findByUserUsername("alice")).thenReturn(List.of(a1, a2));
        when(trainService.getTrainLiveStatus("16094")).thenReturn(sampleLiveStatus("16094", 25));

        AlertServiceImpl service = new AlertServiceImpl(alertRepo, userRepo, provider, brevo, trainService);
        List<AlertDto> dtos = service.getActiveAlerts("alice");

        assertEquals(2, dtos.size());
        assertTrue(dtos.get(0).triggered());
        assertFalse(dtos.get(1).triggered());
        verify(trainService, times(1)).getTrainLiveStatus("16094");
        verifyNoInteractions(provider);
    }

    @Test
    void testDisruptionServiceBatchesTrainStationLookupsForMultipleDivertedTrains() {
        RailRadarClient client = mock(RailRadarClient.class);
        TrainRepository trainRepo = mock(TrainRepository.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);

        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();

        Train t1 = new Train("13240", "Kota Patna", "Express", "EXP", "KOTA", "PNBE", 1000, 1200, "Daily");
        Train t2 = new Train("13242", "Kota Patna 2", "Express", "EXP", "KOTA", "PNBE", 1000, 1200, "Daily");

        Station lko = new Station(); lko.setStationCode("LKO"); lko.setStationName("Lucknow");
        Station sln = new Station(); sln.setStationCode("SLN"); sln.setStationName("Sultanpur");
        Station bsb = new Station(); bsb.setStationCode("BSB"); bsb.setStationName("Varanasi");

        List<TrainStation> batchStops = List.of(
                new TrainStation(t1, lko, 1, LocalTime.of(10, 0), LocalTime.of(10, 5), 1, 1, 5, "STOPPING", true, 100.0),
                new TrainStation(t1, sln, 2, LocalTime.of(12, 0), LocalTime.of(12, 2), 1, 1, 2, "STOPPING", true, 240.0),
                new TrainStation(t1, bsb, 3, LocalTime.of(14, 0), LocalTime.of(14, 5), 1, 1, 5, "STOPPING", true, 400.0),
                new TrainStation(t2, lko, 1, LocalTime.of(11, 0), LocalTime.of(11, 5), 1, 1, 5, "STOPPING", true, 100.0),
                new TrainStation(t2, sln, 2, LocalTime.of(13, 0), LocalTime.of(13, 2), 1, 1, 2, "STOPPING", true, 240.0),
                new TrainStation(t2, bsb, 3, LocalTime.of(15, 0), LocalTime.of(15, 5), 1, 1, 5, "STOPPING", true, 400.0)
        );

        when(trainRepo.findByTrainNumberIn(anyCollection())).thenReturn(List.of(t1, t2));
        when(tsRepo.findByTrainNumberInWithStationsOrderBySequenceNumberAsc(anyCollection())).thenReturn(batchStops);

        TrainExceptionDTO ex1 = new TrainExceptionDTO(
                "13240", "Kota Patna", "Express", today, "KOTA", "Kota", "PNBE", "Patna",
                "DIVERTED", "DIVERTED", "Between Lucknow (LKO) and Varanasi (BSB)", List.of(), today + "T05:00:00Z"
        );
        TrainExceptionDTO ex2 = new TrainExceptionDTO(
                "13242", "Kota Patna 2", "Express", today, "KOTA", "Kota", "PNBE", "Patna",
                "DIVERTED", "DIVERTED", "Between Lucknow (LKO) and Varanasi (BSB)", List.of(), today + "T05:00:00Z"
        );
        when(client.getTrainExceptions(null)).thenReturn(List.of(ex1, ex2));

        TrainDisruptionServiceImpl svc = new TrainDisruptionServiceImpl(client, trainRepo, null, tsRepo, null);
        List<TrainExceptionDTO> result = svc.getExceptions("DIVERTED", today, true);

        assertEquals(2, result.size());
        assertEquals(List.of("Sultanpur (SLN)"), result.get(0).skippedStations());
        assertEquals(List.of("Sultanpur (SLN)"), result.get(1).skippedStations());
        verify(tsRepo, times(1)).findByTrainNumberInWithStationsOrderBySequenceNumberAsc(anyCollection());
        verify(tsRepo, never()).findByTrainNumberWithStationsOrderBySequenceNumberAsc(anyString());
    }

    @Test
    void testTrainServiceCrossWarmsCurrentAndTodayRakeSafelyWithoutPollutingOldRakes() {
        TrainRepository trainRepo = mock(TrainRepository.class);
        StationRepository stationRepo = mock(StationRepository.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);
        CacheManager cacheManager = mock(CacheManager.class);
        Cache liveCache = new ConcurrentMapCache("train:live");
        when(cacheManager.getCache("train:live")).thenReturn(liveCache);

        TrainServiceImpl service = new TrainServiceImpl(trainRepo, stationRepo, tsRepo, provider, cacheManager);

        String today = LocalDate.now(ZoneId.of("Asia/Kolkata")).toString();
        String yesterday = LocalDate.now(ZoneId.of("Asia/Kolkata")).minusDays(1).toString();

        TrainLiveStatusDto todayStatus = new TrainLiveStatusDto(
                "16094", "LJN MAS Exp", "RUNNING",
                "KPD", "Katpadi", "RU", "Renigunta Jn",
                10, 12.97, 79.13, 85.0, 45.0, 0.5,
                "Running", LocalDateTime.now(), List.of(),
                false, false, false, null, List.of(), today
        );
        when(provider.getTrainLiveStatus("16094")).thenReturn(todayStatus);

        // 1. Default (_current) call cross-warms <train>_<startDate>
        service.getTrainLiveStatus("16094");
        assertNotNull(liveCache.get("16094_" + today));

        // 2. Calling with old rake startDate must NEVER overwrite or pollute _current
        liveCache.clear();
        TrainLiveStatusDto yesterdayStatus = new TrainLiveStatusDto(
                "16094", "LJN MAS Exp", "RUNNING",
                "BZA", "Vijayawada", "GDR", "Gudur",
                20, 16.5, 80.6, 80.0, 180.0, 0.7,
                "Running", LocalDateTime.now(), List.of(),
                false, false, false, null, List.of(), yesterday
        );
        when(provider.getTrainLiveStatus("16094", yesterday)).thenReturn(yesterdayStatus);
        service.getTrainLiveStatus("16094", yesterday);
        assertNull(liveCache.get("16094_current"));

        // 3. Calling with today's journeyDate safely cross-warms 16094_current
        when(provider.getTrainLiveStatus("16094", today)).thenReturn(todayStatus);
        service.getTrainLiveStatus("16094", today);
        assertNotNull(liveCache.get("16094_current"));
    }
}
