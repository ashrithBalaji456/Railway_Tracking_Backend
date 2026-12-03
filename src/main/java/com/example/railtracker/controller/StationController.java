package com.example.railtracker.controller;

import com.example.railtracker.dto.ApiResponse;
import com.example.railtracker.dto.RadarResponseDto;
import com.example.railtracker.dto.StationBoardTrainDto;
import com.example.railtracker.dto.StationDto;
import com.example.railtracker.service.RadarService;
import com.example.railtracker.service.StationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/v1/stations")
public class StationController {

    private final StationService stationService;
    private final RadarService radarService;

    public StationController(StationService stationService) {
        this(stationService, null);
    }

    @Autowired
    public StationController(StationService stationService, @Autowired(required = false) RadarService radarService) {
        this.stationService = stationService;
        this.radarService = radarService;
    }

    @GetMapping("/radar")
    public ResponseEntity<ApiResponse<RadarResponseDto>> getViewportRadar(
            @RequestParam(value = "minLat", defaultValue = "6.0") double minLat,
            @RequestParam(value = "maxLat", defaultValue = "37.5") double maxLat,
            @RequestParam(value = "minLng", defaultValue = "68.0") double minLng,
            @RequestParam(value = "maxLng", defaultValue = "97.5") double maxLng,
            @RequestParam(value = "hub", required = false) String hub) {
        RadarResponseDto radar = radarService != null
                ? radarService.getViewportRadar(minLat, maxLat, minLng, maxLng, hub)
                : new RadarResponseDto(null, null, null, null, true, System.currentTimeMillis(), List.of(), List.of());
        return ResponseEntity.ok(ApiResponse.success("Regional live radar retrieved successfully", radar));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<StationDto>>> searchStations(@RequestParam("query") String query) {
        List<StationDto> stations = stationService.searchStations(query);
        return ResponseEntity.ok(ApiResponse.success("Stations retrieved successfully", stations));
    }

    @GetMapping("/{stationCode}")
    public ResponseEntity<ApiResponse<StationDto>> getStationDetails(@PathVariable("stationCode") String stationCode) {
        StationDto station = stationService.getStationDetails(stationCode);
        return ResponseEntity.ok(ApiResponse.success("Station details retrieved successfully", station));
    }

    @GetMapping("/{stationCode}/trains")
    public ResponseEntity<ApiResponse<List<StationBoardTrainDto>>> getStationTrains(
            @PathVariable("stationCode") String stationCode,
            @RequestParam(value = "type", defaultValue = "ALL") String type,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        List<StationBoardTrainDto> trains = stationService.getStationTrains(stationCode, type, refresh);
        return ResponseEntity.ok(ApiResponse.success("Station board trains retrieved successfully", trains));
    }

    @GetMapping("/{stationCode}/live")
    public ResponseEntity<ApiResponse<List<StationBoardTrainDto>>> getStationLiveBoard(
            @PathVariable("stationCode") String stationCode,
            @RequestParam(value = "hoursAhead", defaultValue = "2") int hoursAhead,
            @RequestParam(value = "type", defaultValue = "ALL") String type) {
        List<StationBoardTrainDto> trains = stationService.getStationLiveBoard(stationCode, hoursAhead, type);
        return ResponseEntity.ok(ApiResponse.success("Live station board retrieved successfully", trains));
    }
}
