package com.example.railtracker.controller;

import com.example.railtracker.dto.*;
import com.example.railtracker.service.SuburbanTrainService;
import com.example.railtracker.service.TrainCatalogSyncService;
import com.example.railtracker.service.TrainService;
import com.example.railtracker.config.DataInitializer;
import com.example.railtracker.repository.StationRepository;
import com.example.railtracker.repository.TrainRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/trains")
public class TrainController {

    private final TrainService trainService;
    private final TrainRepository trainRepository;
    private final StationRepository stationRepository;
    private final DataInitializer dataInitializer;
    private final com.example.railtracker.service.BrevoEmailService brevoEmailService;
    private final TrainCatalogSyncService trainCatalogSyncService;
    private final SuburbanTrainService suburbanTrainService;
    private final com.example.railtracker.service.TrainCorridorService trainCorridorService;

    public TrainController(
            TrainService trainService,
            TrainRepository trainRepository,
            StationRepository stationRepository,
            DataInitializer dataInitializer,
            com.example.railtracker.service.BrevoEmailService brevoEmailService,
            TrainCatalogSyncService trainCatalogSyncService) {
        this(trainService, trainRepository, stationRepository, dataInitializer, brevoEmailService, trainCatalogSyncService, null, null);
    }

    public TrainController(
            TrainService trainService,
            TrainRepository trainRepository,
            StationRepository stationRepository,
            DataInitializer dataInitializer,
            com.example.railtracker.service.BrevoEmailService brevoEmailService,
            TrainCatalogSyncService trainCatalogSyncService,
            SuburbanTrainService suburbanTrainService) {
        this(trainService, trainRepository, stationRepository, dataInitializer, brevoEmailService, trainCatalogSyncService, suburbanTrainService, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TrainController(
            TrainService trainService,
            TrainRepository trainRepository,
            StationRepository stationRepository,
            @org.springframework.beans.factory.annotation.Autowired(required = false) DataInitializer dataInitializer,
            com.example.railtracker.service.BrevoEmailService brevoEmailService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) TrainCatalogSyncService trainCatalogSyncService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) SuburbanTrainService suburbanTrainService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) com.example.railtracker.service.TrainCorridorService trainCorridorService) {
        this.trainService = trainService;
        this.trainRepository = trainRepository;
        this.stationRepository = stationRepository;
        this.dataInitializer = dataInitializer;
        this.brevoEmailService = brevoEmailService;
        this.trainCatalogSyncService = trainCatalogSyncService;
        this.suburbanTrainService = suburbanTrainService;
        this.trainCorridorService = trainCorridorService;
    }

    @GetMapping("/count")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getCounts() {
        long trainCount = trainRepository.count();
        long stationCount = stationRepository.count();
        Map<String, Object> data = Map.of(
                "trains", trainCount,
                "stations", stationCount
        );
        return ResponseEntity.ok(ApiResponse.success("Database record counts retrieved successfully", data));
    }

    @GetMapping("/seed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> triggerSeedGet() {
        return triggerSeed();
    }

    @PostMapping("/seed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> triggerSeed() {
        if (dataInitializer != null) {
            dataInitializer.seedStations();
            dataInitializer.seedTrains();
            dataInitializer.seedSampleTrains();
        }
        long trainCount = trainRepository.count();
        long stationCount = stationRepository.count();
        Map<String, Object> data = Map.of(
                "message", "Database seeding completed",
                "trains", trainCount,
                "stations", stationCount
        );
        return ResponseEntity.ok(ApiResponse.success("Database seeding executed successfully", data));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<TrainDto>>> searchTrains(@RequestParam("query") String query) {
        List<TrainDto> trains = trainService.searchTrains(query);
        return ResponseEntity.ok(ApiResponse.success("Trains retrieved successfully", trains));
    }

    @GetMapping("/catalog")
    public ResponseEntity<ApiResponse<String>> getCompactCatalog() {
        String catalog = trainCatalogSyncService != null ? trainCatalogSyncService.getCompactCatalog() : "";
        return ResponseEntity.ok(ApiResponse.success("Compact train catalog retrieved successfully", catalog));
    }

    @GetMapping("/sync-status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getSyncStatus() {
        Map<String, Object> status = trainCatalogSyncService != null
                ? trainCatalogSyncService.getSyncStatus()
                : Map.of("status", "UNAVAILABLE");
        return ResponseEntity.ok(ApiResponse.success("Train catalog sync status retrieved successfully", status));
    }

    @GetMapping("/local/cities")
    public ResponseEntity<ApiResponse<List<SuburbanDtos.SuburbanCityDto>>> getLocalTrainCities() {
        List<SuburbanDtos.SuburbanCityDto> cities = suburbanTrainService != null
                ? suburbanTrainService.getSupportedCities()
                : List.of();
        return ResponseEntity.ok(ApiResponse.success("Suburban rail cities retrieved successfully", cities));
    }

    @GetMapping("/local")
    public ResponseEntity<ApiResponse<SuburbanDtos.SuburbanTrainsResponseDto>> getLocalTrainsByCity(
            @RequestParam(value = "city", defaultValue = "Hyderabad") String city,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "limit", required = false) Integer limit) {
        SuburbanDtos.SuburbanTrainsResponseDto data = suburbanTrainService != null
                ? suburbanTrainService.getLocalTrains(city, query, limit)
                : new SuburbanDtos.SuburbanTrainsResponseDto(city, "Suburban Local Network", 0, 0, true, System.currentTimeMillis(), List.of());
        return ResponseEntity.ok(ApiResponse.success("Local suburban trains retrieved successfully", data));
    }

    @GetMapping("/local/station")
    public ResponseEntity<ApiResponse<SuburbanDtos.SuburbanTrainsResponseDto>> getLocalTrainsByAnyStation(
            @RequestParam("stationCode") String stationCode,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "limit", required = false) Integer limit) {
        SuburbanDtos.SuburbanTrainsResponseDto data = suburbanTrainService != null
                ? suburbanTrainService.getLocalTrainsForAnyStation(stationCode, query, limit)
                : new SuburbanDtos.SuburbanTrainsResponseDto(stationCode, "All India Local Trains", 0, 0, true, System.currentTimeMillis(), List.of());
        return ResponseEntity.ok(ApiResponse.success("Station local & MEMU trains retrieved successfully", data));
    }

    @GetMapping("/local/search")
    public ResponseEntity<ApiResponse<SuburbanDtos.SuburbanTrainsResponseDto>> searchPanIndiaLocalTrains(
            @RequestParam("q") String query,
            @RequestParam(value = "limit", required = false) Integer limit) {
        SuburbanDtos.SuburbanTrainsResponseDto data = suburbanTrainService != null
                ? suburbanTrainService.searchPanIndiaCatalogLocalTrains(query, limit)
                : new SuburbanDtos.SuburbanTrainsResponseDto("India", "All India Local Catalog", 0, 0, true, System.currentTimeMillis(), List.of());
        return ResponseEntity.ok(ApiResponse.success("Pan-India local trains search completed", data));
    }

    @GetMapping("/between")
    public ResponseEntity<ApiResponse<List<TrainBetweenStationsDto>>> getTrainsBetween(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date) {
        List<TrainBetweenStationsDto> trains = trainService.getTrainsBetween(from, to, date);
        return ResponseEntity.ok(ApiResponse.success("Trains between stations retrieved successfully", trains));
    }

    @GetMapping("/{trainNumber}")
    public ResponseEntity<ApiResponse<TrainDto>> getTrainDetails(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam(value = "journeyDate", required = false) String journeyDate) {
        TrainDto train = (journeyDate == null || journeyDate.isBlank())
                ? trainService.getTrainDetails(trainNumber)
                : trainService.getTrainDetails(trainNumber, journeyDate);
        return ResponseEntity.ok(ApiResponse.success("Train details retrieved successfully", train));
    }

    @GetMapping("/{trainNumber}/route")
    public ResponseEntity<ApiResponse<TrainRouteDto>> getTrainRoute(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam(value = "journeyDate", required = false) String journeyDate,
            @RequestParam(value = "date", required = false) String date) {
        String effectiveDate = (journeyDate != null && !journeyDate.isBlank()) ? journeyDate : date;
        TrainRouteDto route = (effectiveDate == null || effectiveDate.isBlank())
                ? trainService.getTrainRoute(trainNumber)
                : trainService.getTrainRoute(trainNumber, effectiveDate);
        return ResponseEntity.ok(ApiResponse.success("Train route schedule retrieved successfully", route));
    }

    @GetMapping("/{trainNumber}/live")
    public ResponseEntity<ApiResponse<TrainLiveStatusDto>> getTrainLiveStatus(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam(value = "journeyDate", required = false) String journeyDate,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        String effectiveDate = (journeyDate != null && !journeyDate.isBlank()) ? journeyDate : date;
        TrainLiveStatusDto liveStatus = refresh
                ? trainService.getTrainLiveStatus(trainNumber, effectiveDate, true)
                : ((effectiveDate == null || effectiveDate.isBlank())
                        ? trainService.getTrainLiveStatus(trainNumber)
                        : trainService.getTrainLiveStatus(trainNumber, effectiveDate));
        return ResponseEntity.ok(ApiResponse.success("Live train status retrieved successfully", liveStatus));
    }

    @GetMapping("/{trainNumber}/corridor")
    public ResponseEntity<ApiResponse<TrainCorridorDto>> getTrainCorridor(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam(value = "centerStation", required = false) String centerStation,
            @RequestParam(value = "radius", defaultValue = "4") int radius,
            @RequestParam(value = "journeyDate", required = false) String journeyDate) {
        TrainCorridorDto data = trainCorridorService != null
                ? trainCorridorService.getTrainCorridor(trainNumber, centerStation, radius, journeyDate)
                : new TrainCorridorDto(trainNumber, "Train " + trainNumber, null, centerStation, centerStation,
                        null, null, true, System.currentTimeMillis(), List.of(), List.of());
        return ResponseEntity.ok(ApiResponse.success("Corridor crossing view retrieved successfully", data));
    }

    @GetMapping("/{trainNumber}/delay")
    public ResponseEntity<ApiResponse<TrainDelayReportDTO>> getTrainDelayReport(
            @PathVariable("trainNumber") String trainNumber) {
        TrainDelayReportDTO delayReport = trainService.getTrainDelayReport(trainNumber);
        return ResponseEntity.ok(ApiResponse.success("Train delay report retrieved successfully", delayReport));
    }

    @GetMapping("/{trainNumber}/fare")
    public ResponseEntity<ApiResponse<TrainFareDTO>> getTrainFare(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam("source") String source,
            @RequestParam("destination") String destination) {
        TrainFareDTO fare = trainService.getTrainFare(trainNumber, source, destination);
        return ResponseEntity.ok(ApiResponse.success("Train fare retrieved successfully", fare));
    }

    @GetMapping("/{trainNumber}/coaches")
    public ResponseEntity<ApiResponse<CoachCompositionDto>> getTrainCoaches(
            @PathVariable("trainNumber") String trainNumber,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        CoachCompositionDto coaches = trainService.getTrainCoaches(trainNumber, refresh);
        return ResponseEntity.ok(ApiResponse.success("Train coach composition retrieved successfully", coaches));
    }

    @GetMapping("/{trainNumber}/coaches/{stationCode}")
    public ResponseEntity<ApiResponse<CoachCompositionDto>> getTrainCoachesAtStation(
            @PathVariable("trainNumber") String trainNumber,
            @PathVariable("stationCode") String stationCode,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        CoachCompositionDto coaches = trainService.getTrainCoachesAtStation(trainNumber, stationCode, refresh);
        return ResponseEntity.ok(ApiResponse.success("Station coach alignment retrieved successfully", coaches));
    }

    @PostMapping("/{trainNumber}/food-guide/email")
    public ResponseEntity<ApiResponse<Boolean>> emailFoodGuide(
            @PathVariable("trainNumber") String trainNumber,
            @jakarta.validation.Valid @RequestBody com.example.railtracker.dto.FoodGuideEmailRequest request,
            java.security.Principal principal) {
        String username = (principal != null) ? principal.getName() : "Traveler";
        boolean sent = brevoEmailService.sendRouteFoodGuideEmail(
                request.email(),
                username,
                trainNumber,
                request.trainName(),
                request.stops()
        );

        if (sent) {
            return ResponseEntity.ok(ApiResponse.success(
                    "Food on Track journey meal guide sent to " + request.email() + "!",
                    true
            ));
        } else {
            return ResponseEntity.status(500).body(ApiResponse.error(
                    "Failed to dispatch food guide email. Please check your Brevo configuration or recipient email."
            ));
        }
    }
}
