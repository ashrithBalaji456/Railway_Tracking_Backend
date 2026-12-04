package com.example.railtracker.service;

import com.example.railtracker.dto.RadarResponseDto;
import com.example.railtracker.dto.StationBoardTrainDto;
import com.example.railtracker.entity.Station;
import com.example.railtracker.repository.StationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RadarServiceQuotaTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StationRepository stationRepository;

    @Autowired
    private RadarService radarService;

    @MockBean
    private StationService stationService;

    @BeforeEach
    void setUp() {
        stationRepository.deleteAll();
    }

    @Test
    void testViewportRadarMakesSingleApiCallAndCachesSubtlePans() throws Exception {
        Station sc = new Station(1, "SC", "Secunderabad Jn", "A1", "NSG1", "SC", "SCR", "Hyderabad", "Hyderabad", "Telangana", 17.439, 78.502);
        Station bza = new Station(2, "BZA", "Vijayawada Jn", "A1", "NSG1", "BZA", "SCR", "Krishna", "Vijayawada", "Andhra Pradesh", 16.506, 80.648);
        Station minor = new Station(3, "HNK", "Kazipet Town", "E", "NSG6", "SC", "SCR", "Warangal", "Warangal", "Telangana", 17.97, 79.51);
        stationRepository.saveAll(List.of(sc, bza, minor));

        StationBoardTrainDto train = new StationBoardTrainDto(
                "12760", "Charminar Express", "Superfast", "Daily", "SC", "BZA",
                LocalTime.of(18, 0), LocalTime.of(18, 5), null, null, 0,
                "STOPPING", true, "UPCOMING", 1, 1, "1"
        );
        when(stationService.getStationLiveBoard("SC", 2, "ALL")).thenReturn(List.of(train));

        // 1st scan over Telangana bounding box (contains SC & minor HNK)
        RadarResponseDto first = radarService.getViewportRadar(16.8, 18.2, 78.0, 80.0, null);
        assertEquals("SC", first.hubCode());
        assertFalse(first.cacheHit());
        assertEquals(1, first.trains().size());
        assertEquals("12760", first.trains().get(0).trainNumber());
        assertNotNull(first.trains().get(0).bearingDegrees());

        // 2nd pan inside same region -> must reuse cache with ZERO extra upstream calls
        RadarResponseDto second = radarService.getViewportRadar(16.9, 18.1, 78.1, 79.9, null);
        assertTrue(second.cacheHit());
        assertEquals(1, second.trains().size());
        verify(stationService, times(1)).getStationLiveBoard("SC", 2, "ALL");

        // Endpoint test
        mockMvc.perform(get("/api/v1/stations/radar")
                        .param("minLat", "16.8")
                        .param("maxLat", "18.2")
                        .param("minLng", "78.0")
                        .param("maxLng", "80.0")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.hubCode").value("SC"))
                .andExpect(jsonPath("$.data.trains[0].trainNumber").value("12760"));

        verify(stationService, times(1)).getStationLiveBoard("SC", 2, "ALL");
    }

    @Test
    void testZoomedInSectorPrefersLocalMciStationAndFallsBackToScheduledTrainsOnRateLimit() {
        Station kzj = new Station(10, "KZJ", "Kazipet Jn", "A", "NSG2", "SC", "SCR", "Warangal", "Warangal", "Telangana", 17.98, 79.51);
        Station mci = new Station(11, "MCI", "Mancherial", "B", "NSG4", "SC", "SCR", "Mancherial", "Mancherial", "Telangana", 18.879, 79.449);
        stationRepository.saveAll(List.of(kzj, mci));

        StationBoardTrainDto scheduledTrain = new StationBoardTrainDto(
                "12721", "Dakshin SF Express", "Superfast", "Daily", "HYB", "NZM",
                LocalTime.now(java.time.ZoneId.of("Asia/Kolkata")).plusMinutes(20),
                LocalTime.now(java.time.ZoneId.of("Asia/Kolkata")).plusMinutes(22),
                null, null, 0, "STOPPING", true, "UPCOMING", 1, 1, "1"
        );

        when(stationService.getStationLiveBoard("MCI", 2, "ALL"))
                .thenThrow(new RuntimeException("Live railway data is temporarily rate-limited"));
        when(stationService.getStationTrains("MCI", "ALL"))
                .thenReturn(List.of(scheduledTrain));

        // Zoomed-in box centered at Mancherial (18.88, 79.45) where KZJ sits near bottom edge
        RadarResponseDto res = radarService.getViewportRadar(17.95, 19.35, 78.95, 79.95, null);

        assertEquals("MCI", res.hubCode());
        assertFalse(res.trains().isEmpty(), "Expected scheduled fallback pins instead of 0 trains plotted");
        assertEquals("12721", res.trains().get(0).trainNumber());
    }
}
