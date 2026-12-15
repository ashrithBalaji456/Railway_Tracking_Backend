package com.example.railtracker.service;

import com.example.railtracker.client.RailRadarClient;
import com.example.railtracker.client.RailRadarClient.RailRadarCompressedTrain;
import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.TrainDto;
import com.example.railtracker.entity.AppSyncState;
import com.example.railtracker.entity.Train;
import com.example.railtracker.repository.AppSyncStateRepository;
import com.example.railtracker.repository.TrainRepository;
import com.example.railtracker.repository.TrainStationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TrainCatalogSyncAndSearchTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TrainRepository trainRepository;

    @Autowired
    private TrainStationRepository trainStationRepository;

    @Autowired
    private TrainCatalogSyncService trainCatalogSyncService;

    @Autowired
    private AppSyncStateRepository appSyncStateRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockBean
    private RailwayDataProvider railwayDataProvider;

    @BeforeEach
    void setUp() {
        trainStationRepository.deleteAll();
        trainRepository.deleteAll();
        appSyncStateRepository.deleteAll();
    }

    @Test
    void testParseCompressedTrainsText() {
        RailRadarClient client = new RailRadarClient(WebClient.builder(), "https://api.railradar.in/v1", "test-key");
        String raw = "NUMBER|Name|Source|Dest\n" +
                "07171|Sirpur Kaghaznagar - Kollam Special|SKZR|QLN\n\n" +
                "12760|Charminar SF Express|HYB|MS\n";

        List<RailRadarCompressedTrain> parsed = client.parseCompressedTrainsText(raw);
        assertEquals(2, parsed.size());
        assertEquals("07171", parsed.get(0).trainNumber());
        assertEquals("Sirpur Kaghaznagar - Kollam Special", parsed.get(0).trainName());
        assertEquals("SKZR", parsed.get(0).sourceStation());
        assertEquals("QLN", parsed.get(0).destinationStation());
    }

    @Test
    void testScheduledCatalogSyncAddsNewSpecialAndHealsStaleWhilePreservingDetails() {
        Train existing = new Train("12760", "Old Name", "Express", "EXPRESS", "HYB", "MAS", 790, 840, "Daily", "ENG-SL-B1");
        trainRepository.save(existing);

        List<TrainDto> compressedFeed = List.of(
                new TrainDto("12760", "Charminar SF Express", "Superfast", "SUPERFAST", "HYB", "MS", null, null, "Daily", true, null),
                new TrainDto("07171", "Sirpur Kaghaznagar - Kollam Special", "Special", "SPECIAL", "SKZR", "QLN", null, null, "Daily", true, null)
        );
        when(railwayDataProvider.getCompressedTrainsLookup()).thenReturn(compressedFeed);

        TrainCatalogSyncService.SyncSummary summary = trainCatalogSyncService.syncTrainCatalog();

        assertEquals(1, summary.added());
        assertEquals(1, summary.updated());
        assertEquals(2, summary.feedTotal());

        Train healed = trainRepository.findByTrainNumber("12760").orElseThrow();
        assertEquals("Charminar SF Express", healed.getTrainName());
        assertEquals("MS", healed.getDestinationStation());
        assertEquals(790, healed.getDistance());
        assertEquals(840, healed.getDuration());
        assertEquals("ENG-SL-B1", healed.getCoachPosition());

        Train addedSpecial = trainRepository.findByTrainNumber("07171").orElseThrow();
        assertEquals("Sirpur Kaghaznagar - Kollam Special", addedSpecial.getTrainName());
        assertEquals("SKZR", addedSpecial.getSourceStation());
        assertEquals("QLN", addedSpecial.getDestinationStation());
        assertEquals("SPECIAL", addedSpecial.getCategory());

        String compact = trainCatalogSyncService.getCompactCatalog();
        assertTrue(compact.contains("07171|Sirpur Kaghaznagar - Kollam Special|Special|SKZR|QLN"));
    }

    @Test
    void testSearchMissingFiveDigitSpecialFetchesLiveAndPersists() throws Exception {
        TrainDto liveSpecial = new TrainDto(
                "07171", "Sirpur Kaghaznagar - Kollam Special", "Special", "SPECIAL",
                "SKZR", "QLN", 1833, 2215, "Thu", true, null
        );
        when(railwayDataProvider.getTrainDetails("07171")).thenReturn(liveSpecial);

        mockMvc.perform(get("/api/v1/trains")
                        .param("query", "07171")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].trainNumber").value("07171"))
                .andExpect(jsonPath("$.data[0].trainName").value("Sirpur Kaghaznagar - Kollam Special"));

        assertTrue(trainRepository.existsByTrainNumber("07171"));
    }

    @Test
    void testSearchByNameSupplementsExternalWhenLocalMatchesAreFew() throws Exception {
        Train localOther = new Train("07133", "Nanded - Kollam Special", "Special", "SPECIAL", "NED", "QLN", 1900, 2300, "Wed");
        trainRepository.save(localOther);

        TrainDto extSpecial = new TrainDto(
                "07171", "Sirpur Kaghaznagar - Kollam Special", "Special", "SPECIAL",
                "SKZR", "QLN", 1833, 2215, "Thu", true, null
        );
        when(railwayDataProvider.searchTrains("Kollam")).thenReturn(List.of(extSpecial));

        mockMvc.perform(get("/api/v1/trains")
                        .param("query", "Kollam")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(2));

        assertTrue(trainRepository.existsByTrainNumber("07171"));
    }

    @Test
    void testCatalogAndSyncStatusEndpoints() throws Exception {
        trainRepository.save(new Train("07171", "Sirpur Kaghaznagar - Kollam Special", "Special", "SPECIAL", "SKZR", "QLN", 1833, 2215, "Thu"));

        mockMvc.perform(get("/api/v1/trains/catalog").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        mockMvc.perform(get("/api/v1/trains/sync-status").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalTrainsInDb").value(1));
    }

    @Test
    void testScheduledCatalogSyncSkipsRailRadarOnRestartWhenDbSyncedWithin24Hours() {
        trainRepository.save(new Train("16094", "Lucknow - Chennai Express", "Express", "EXPRESS", "LJN", "MAS", 2100, 2200, "Mon,Thu"));
        AppSyncState freshState = new AppSyncState(TrainCatalogSyncService.SYNC_STATE_KEY);
        freshState.setLastSyncedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        freshState.setLastStatus("SUCCESS");
        freshState.setLastFeedCount(11200);
        appSyncStateRepository.save(freshState);

        TrainCatalogSyncService restartedService = new TrainCatalogSyncService(
                railwayDataProvider, trainRepository, transactionManager, null, appSyncStateRepository
        );
        restartedService.scheduledCatalogSync();

        verify(railwayDataProvider, never()).getCompressedTrainsLookup();
        assertEquals("SKIPPED_FRESH_DB", restartedService.getSyncStatus().get("status"));
        assertNotNull(restartedService.getSyncStatus().get("lastSyncedAt"));
    }

    @Test
    void testScheduledCatalogSyncRunsAfter24HoursAndPersistsNewSyncState() {
        trainRepository.save(new Train("16094", "Lucknow - Chennai Express", "Express", "EXPRESS", "LJN", "MAS", 2100, 2200, "Mon,Thu"));
        AppSyncState staleState = new AppSyncState(TrainCatalogSyncService.SYNC_STATE_KEY);
        staleState.setLastSyncedAt(Instant.now().minus(25, ChronoUnit.HOURS));
        staleState.setLastStatus("SUCCESS");
        appSyncStateRepository.save(staleState);

        when(railwayDataProvider.getCompressedTrainsLookup()).thenReturn(List.of(
                new TrainDto("07171", "Sirpur Kaghaznagar - Kollam Special", "Special", "SPECIAL", "SKZR", "QLN", null, null, "Daily", true, null)
        ));

        TrainCatalogSyncService restartedService = new TrainCatalogSyncService(
                railwayDataProvider, trainRepository, transactionManager, null, appSyncStateRepository
        );
        restartedService.scheduledCatalogSync();

        verify(railwayDataProvider, times(1)).getCompressedTrainsLookup();
        AppSyncState saved = appSyncStateRepository.findById(TrainCatalogSyncService.SYNC_STATE_KEY).orElseThrow();
        assertEquals("SUCCESS", saved.getLastStatus());
        assertEquals(1, saved.getLastFeedCount());
        assertTrue(saved.getLastSyncedAt().isAfter(Instant.now().minus(1, ChronoUnit.MINUTES)));
    }
}
