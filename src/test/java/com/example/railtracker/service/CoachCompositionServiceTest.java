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
    void getTrainCoachesAtStationPreservesReversalAndFallsBackCleanly() {
        TrainRepository trainRepo = mock(TrainRepository.class);
        StationRepository stationRepo = mock(StationRepository.class);
        TrainStationRepository tsRepo = mock(TrainStationRepository.class);
        RailwayDataProvider provider = mock(RailwayDataProvider.class);

        TrainServiceImpl service = new TrainServiceImpl(trainRepo, stationRepo, tsRepo, provider);
        Train train = new Train("12721", "Dakshin SF Express", "Superfast", "SF", "HYB", "NZM", 1670, 1740, "Daily");
        when(trainRepo.findByTrainNumber("12721")).thenReturn(Optional.of(train));
        when(trainRepo.save(any(Train.class))).thenAnswer(inv -> inv.getArgument(0));

        CoachCompositionDto atKzj = new CoachCompositionDto(
                "12721", "Dakshin SF Express", "LHB", false, 3, "ENG-EOG-B1",
                Map.of(), List.of(new CoachCompositionDto.CoachItemDto(1, "ENG", "LOCO", "Loco", "loco", null, 0, false, null)),
                "KZJ", "Kazipet Jn", "2", true, Instant.now(), "railradar"
        );
        when(provider.getTrainCoachesAtStation("12721", "KZJ")).thenReturn(atKzj);

        CoachCompositionDto res = service.getTrainCoachesAtStation("12721", "KZJ", false);
        assertNotNull(res);
        assertEquals(Boolean.TRUE, res.reversal());
        assertEquals("2", res.platform());
        assertEquals("LHB", res.rakeType());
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
