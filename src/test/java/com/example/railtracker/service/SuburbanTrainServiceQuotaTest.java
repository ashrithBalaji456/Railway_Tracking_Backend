package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.StationBoardTrainDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanCityDto;
import com.example.railtracker.dto.SuburbanDtos.SuburbanTrainsResponseDto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SuburbanTrainServiceQuotaTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SuburbanTrainService suburbanTrainService;

    @MockBean
    private RailwayDataProvider railwayDataProvider;

    @MockBean
    private StationService stationService;

    @Test
    void testSuburbanCitiesAndLocalTrainsCache24hWithSingleApiCall() throws Exception {
        Map<String, Integer> citiesMap = new LinkedHashMap<>();
        citiesMap.put("Mumbai", 1800);
        citiesMap.put("Kolkata", 1400);
        citiesMap.put("Chennai", 650);
        citiesMap.put("Hyderabad", 120);
        when(railwayDataProvider.getSuburbanCities()).thenReturn(citiesMap);

        Map<String, String> mumbaiTrains = new LinkedHashMap<>();
        mumbaiTrains.put("90001", "Bandra - Borivali Local");
        mumbaiTrains.put("90002", "Andheri - Churchgate Local");
        mumbaiTrains.put("97001", "Thane - Kalyan Local");
        when(railwayDataProvider.getLocalTrainsByCity("Mumbai")).thenReturn(mumbaiTrains);

        // 1. Cities called twice -> only 1 upstream call
        List<SuburbanCityDto> cities1 = suburbanTrainService.getSupportedCities();
        List<SuburbanCityDto> cities2 = suburbanTrainService.getSupportedCities();
        assertEquals(4, cities1.size());
        assertEquals(1800, cities2.get(0).activeTrainsCount());
        verify(railwayDataProvider, times(1)).getSuburbanCities();

        // 2. Local trains for Mumbai called first time + filtered second time -> strictly 1 upstream call
        SuburbanTrainsResponseDto first = suburbanTrainService.getLocalTrains("Mumbai", null, 50);
        assertFalse(first.cacheHit());
        assertEquals(3, first.totalCount());

        SuburbanTrainsResponseDto filtered = suburbanTrainService.getLocalTrains("Mumbai", "Borivali", 50);
        assertTrue(filtered.cacheHit());
        assertEquals(1, filtered.returnedCount());
        assertEquals("90001", filtered.trains().get(0).trainNumber());
        verify(railwayDataProvider, times(1)).getLocalTrainsByCity("Mumbai");

        // 3. Controller endpoints return 200 OK cleanly
        mockMvc.perform(get("/api/v1/trains/local/cities").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].city").value("Mumbai"));

        mockMvc.perform(get("/api/v1/trains/local")
                        .param("city", "Mumbai")
                        .param("q", "Churchgate")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.cacheHit").value(true))
                .andExpect(jsonPath("$.data.trains[0].trainNumber").value("90002"));

        verify(railwayDataProvider, times(1)).getLocalTrainsByCity("Mumbai");

        // 4. Pan-India station local/MEMU/Passenger scan for Mancherial (MCI) filters commuter trains with 1 cached call
        StationBoardTrainDto memu = new StationBoardTrainDto(
                "67265", "Kazipet - Balharshah MEMU", "MEMU", "Daily", "KZJ", "BPQ",
                LocalTime.of(8, 15), LocalTime.of(8, 17), null, null, 0,
                "STOPPING", true, "ON_TIME", 1, 1, "1"
        );
        StationBoardTrainDto express = new StationBoardTrainDto(
                "12723", "Telangana Express", "Superfast", "Daily", "HYB", "NDLS",
                LocalTime.of(9, 10), LocalTime.of(9, 12), null, null, 0,
                "STOPPING", true, "ON_TIME", 1, 1, "2"
        );
        when(stationService.getStationTrains("MCI", "ALL", false)).thenReturn(List.of(memu, express));

        mockMvc.perform(get("/api/v1/trains/local/station")
                        .param("stationCode", "MCI")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.totalCount").value(1))
                .andExpect(jsonPath("$.data.trains[0].trainNumber").value("67265"))
                .andExpect(jsonPath("$.data.trains[0].lineTag").value("MEMU"));

        // Second filtered query reuses 24h station cache
        mockMvc.perform(get("/api/v1/trains/local/station")
                        .param("stationCode", "MCI")
                        .param("q", "Balharshah")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cacheHit").value(true))
                .andExpect(jsonPath("$.data.returnedCount").value(1));

        verify(stationService, times(1)).getStationTrains("MCI", "ALL", false);
    }
}
