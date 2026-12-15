package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.CoachCompositionDto;
import com.example.railtracker.entity.Train;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.example.railtracker.service.impl.TrainServiceImpl;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CoachCompositionServiceTest {

    @Test
    void getTrainCoachesCachesInDbAndDetectsIcfToLhbUpgradeAfterExpiry() {
        TrainRepository trainRepo = mock(TrainRepository.class);
        StationRepository stationRepo = mock(StationRepository.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);

        TrainServiceImpl service = new TrainServiceImpl(trainRepo, stationRepo, tsRepo, provider);

        Train train = new Train("12760", "Charminar SF Express", "Superfast", "SF", "HYB", "MS", 790, 840, "Daily");
        when(trainRepo.findByTrainNumber("12760")).thenReturn(Optional.of(train));
        when(trainRepo.save(any(Train.class))).thenAnswer(inv -> inv.getArgument(0));

        CoachCompositionDto initialIcf = new CoachCompositionDto(
                "12760",
                "Charminar SF Express",
                null,
                false,
                4,
                "ENG-SLR-S1-SLR",
                Map.of("SL", 1),
                List.of(
                        new CoachCompositionDto.CoachItemDto(1, "ENG", "LOCO", "Locomotive", "loco", "LOCO", 0, false, null),
                        new CoachCompositionDto.CoachItemDto(2, "SLR", "SLRD", "Guard Van", "slrd", "SLR", 0, false, null),
                        new CoachCompositionDto.CoachItemDto(3, "S1", "SL", "Sleeper", "sleeper", "ICF", 72, true, "ICF")
                ),
                null, null, null, null, Instant.now(), "railradar"
        );

        when(provider.getTrainCoaches("12760")).thenReturn(initialIcf);

        // 1. First call fetches from RailRadar, resolves ICF, and persists to DB
        CoachCompositionDto first = service.getTrainCoaches("12760", false);
        assertNotNull(first);
        assertEquals("ICF", first.rakeType());
        assertEquals("ICF", train.getRakeType());
        assertNotNull(train.getCoachUpdatedAt());
        verify(provider, times(1)).getTrainCoaches("12760");

        // 2. Second call uses fresh DB snapshot with 0 RailRadar calls
        CoachCompositionDto second = service.getTrainCoaches("12760", false);
        assertEquals("ICF", second.rakeType());
        assertEquals("database", second.source());
        verify(provider, times(1)).getTrainCoaches("12760");

        // 3. Simulate snapshot older than 30 days + train upgraded to LHB
        train.setCoachUpdatedAt(Instant.now().minus(35, ChronoUnit.DAYS));
        CoachCompositionDto upgradedLhb = new CoachCompositionDto(
                "12760",
                "Charminar SF Express",
                "LHB",
                false,
                4,
                "ENG-EOG-S1-EOG",
                Map.of("SL", 1, "EOG", 2),
                List.of(
                        new CoachCompositionDto.CoachItemDto(1, "ENG", "LOCO", "Locomotive", "loco", "LOCO", 0, false, null),
                        new CoachCompositionDto.CoachItemDto(2, "EOG", "EOG", "Power Car", "slrd", "LWLRRM", 0, false, "LHB"),
                        new CoachCompositionDto.CoachItemDto(3, "S1", "SL", "Sleeper", "sleeper", "LWSCN", 80, true, "LHB")
                ),
                null, null, null, null, Instant.now(), "railradar"
        );
        when(provider.getTrainCoaches("12760")).thenReturn(upgradedLhb);

        CoachCompositionDto refreshed = service.getTrainCoaches("12760", false);
        assertEquals("LHB", refreshed.rakeType());
        assertEquals("LHB", train.getRakeType());
        verify(provider, times(2)).getTrainCoaches("12760");
    }

    @Test
    void getTrainCoachesAtStationPreservesReversalAndCachesInDbFor30Days() {
        TrainRepository trainRepo = mock(TrainRepository.class);
        StationRepository stationRepo = mock(StationRepository.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);

        TrainServiceImpl service = new TrainServiceImpl(trainRepo, stationRepo, tsRepo, provider);
        Train train = new Train("12721", "Dakshin SF Express", "Superfast", "SF", "HYB", "NZM", 1670, 1740, "Daily");
        when(trainRepo.findByTrainNumber("12721")).thenReturn(Optional.of(train));
        when(trainRepo.save(any(Train.class))).thenAnswer(inv -> inv.getArgument(0));

        CoachCompositionDto atKzj = new CoachCompositionDto(
                "12721", "Dakshin SF Express", "LHB", false, 3, "B1-EOG-ENG",
                Map.of(), List.of(new CoachCompositionDto.CoachItemDto(1, "B1", "3A", "AC 3 Tier", "ac3", null, 72, true, "LHB")),
                "KZJ", "Kazipet Jn", "2", true, Instant.now(), "railradar"
        );
        when(provider.getTrainCoachesAtStation("12721", "KZJ")).thenReturn(atKzj);

        // 1. First call fetches from RailRadar once and persists station snapshot + reversal to DB
        CoachCompositionDto first = service.getTrainCoachesAtStation("12721", "KZJ", false);
        assertNotNull(first);
        assertEquals(Boolean.TRUE, first.reversal());
        assertEquals("2", first.platform());
        assertEquals("LHB", first.rakeType());
        assertNotNull(train.getStationCoachesJson());
        // Reversed station sequence must NOT overwrite origin coachPosition
        assertNull(train.getCoachPosition());
        verify(provider, times(1)).getTrainCoachesAtStation("12721", "KZJ");

        // 2. Subsequent calls (within 30 days, even without Redis cache) serve from DB with 0 API calls
        CoachCompositionDto second = service.getTrainCoachesAtStation("12721", "kzj", false);
        assertNotNull(second);
        assertEquals("database-station", second.source());
        assertEquals(Boolean.TRUE, second.reversal());
        assertEquals("2", second.platform());
        assertEquals("Kazipet Jn", second.stationName());
        assertEquals("LHB", second.rakeType());
        verify(provider, times(1)).getTrainCoachesAtStation("12721", "KZJ");

        // 3. Different station on same train fetches once and caches separately
        CoachCompositionDto atSc = new CoachCompositionDto(
                "12721", "Dakshin SF Express", "LHB", false, 3, "ENG-EOG-B1",
                Map.of(), List.of(new CoachCompositionDto.CoachItemDto(1, "ENG", "LOCO", "Loco", "loco", null, 0, false, null)),
                "SC", "Secunderabad Jn", "1", false, Instant.now(), "railradar"
        );
        when(provider.getTrainCoachesAtStation("12721", "SC")).thenReturn(atSc);

        CoachCompositionDto scFirst = service.getTrainCoachesAtStation("12721", "SC", false);
        assertEquals(Boolean.FALSE, scFirst.reversal());
        assertEquals("1", scFirst.platform());
        CoachCompositionDto scSecond = service.getTrainCoachesAtStation("12721", "SC", false);
        assertEquals("database-station", scSecond.source());
        verify(provider, times(1)).getTrainCoachesAtStation("12721", "SC");

        // 4. forceRefresh=true bypasses 30-day DB cache
        CoachCompositionDto forced = service.getTrainCoachesAtStation("12721", "KZJ", true);
        assertEquals("railradar", forced.source());
        verify(provider, times(2)).getTrainCoachesAtStation("12721", "KZJ");

        // 5. Stale station snapshot (>30 days old) refreshes automatically
        train.setStationCoachesJson(train.getStationCoachesJson().replaceAll("\"updatedAt\":[^,}]+", "\"updatedAt\":" + (Instant.now().minus(35, ChronoUnit.DAYS).getEpochSecond())));
        CoachCompositionDto expired = service.getTrainCoachesAtStation("12721", "KZJ", false);
        assertEquals("railradar", expired.source());
        verify(provider, times(3)).getTrainCoachesAtStation("12721", "KZJ");
    }

    @Test
    void resolveSavedRakeTypeReturnsOnlyDbConfirmedTypesWithoutGuessing() {
        Train unknown = new Train("12760", "Charminar Express", "Express", "SF", "HYB", "MS", 790, 840, "Daily");
        assertNull(com.example.railtracker.util.TrainCategoryHelper.resolveSavedRakeType(unknown));

        unknown.setCoachPosition("ENG-EOG-B1-S1-EOG");
        assertEquals("LHB", com.example.railtracker.util.TrainCategoryHelper.resolveSavedRakeType(unknown));

        Train explicitIcf = new Train("17001", "Sainagar Shirdi Express", "Express", "EXPRESS", "SC", "SNSI", 600, 720, "Daily");
        explicitIcf.setRakeType("ICF");
        assertEquals("ICF", com.example.railtracker.util.TrainCategoryHelper.resolveSavedRakeType(explicitIcf));
    }
}
