package com.example.railtracker.controller;

import com.example.railtracker.dto.ApiResponse;
import com.example.railtracker.dto.DisruptionAlertRequest;
import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainExceptionSummaryDTO;
import com.example.railtracker.service.BrevoEmailService;
import com.example.railtracker.service.TrainDisruptionService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/disruptions")
public class TrainDisruptionController {

    private static final Logger log = LoggerFactory.getLogger(TrainDisruptionController.class);

    private final TrainDisruptionService disruptionService;
    private final BrevoEmailService brevoEmailService;

    public TrainDisruptionController(
            TrainDisruptionService disruptionService,
            BrevoEmailService brevoEmailService) {
        this.disruptionService = disruptionService;
        this.brevoEmailService = brevoEmailService;
    }

    @GetMapping("/exceptions")
    public ResponseEntity<ApiResponse<List<TrainExceptionDTO>>> getExceptions(
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        List<TrainExceptionDTO> exceptions = disruptionService.getExceptions(type, date, refresh);
        return ResponseEntity.ok(ApiResponse.success("Train exceptions retrieved successfully", exceptions));
    }

    @GetMapping("/lookup")
    public ResponseEntity<ApiResponse<TrainExceptionDTO>> lookupTrainDisruptionOnDate(
            @RequestParam("trainNumber") String trainNumber,
            @RequestParam(value = "date", required = false) String date) {
        TrainExceptionDTO found = disruptionService.findDisruptionForTrainOnDate(trainNumber, date).orElse(null);
        return ResponseEntity.ok(ApiResponse.success(
                found != null ? "Historical disruption record found" : "No disruption recorded on selected date",
                found
        ));
    }

    @GetMapping("/dates")
    public ResponseEntity<ApiResponse<List<String>>> getArchivedDates() {
        return ResponseEntity.ok(ApiResponse.success(
                "Archived disruption dates retrieved",
                disruptionService.getAvailableDisruptionDates()
        ));
    }

    @GetMapping("/summary")
    public ResponseEntity<ApiResponse<TrainExceptionSummaryDTO>> getSummary() {
        TrainExceptionSummaryDTO summary = disruptionService.getExceptionsSummary();
        return ResponseEntity.ok(ApiResponse.success("Disruptions summary retrieved successfully", summary));
    }

    @PostMapping("/alert")
    public ResponseEntity<ApiResponse<Map<String, Object>>> registerDisruptionAlert(
            @Valid @RequestBody DisruptionAlertRequest request,
            Principal principal) {
        log.info("Disruption alert preview logged (not persisted) for Train={} Type={}",
                request.trainNumber(), request.disruptionType());

        return ResponseEntity.ok(ApiResponse.success(
                "Automated background disruption alerts are not persisted yet. Use 'Send Test Email' to preview an advisory, or schedule a PNR travel reminder for automated updates.",
                Map.of("trainNumber", request.trainNumber(), "email", request.email(), "status", "NOT_PERSISTED")
        ));
    }

    @PostMapping("/alert/test")
    public ResponseEntity<ApiResponse<Boolean>> testDisruptionAlert(
            @Valid @RequestBody DisruptionAlertRequest request,
            Principal principal) {
        String username = (principal != null) ? principal.getName() : "Passenger";
        boolean sent = brevoEmailService.sendDisruptionAdvisoryEmail(
                request.email(),
                username,
                request.trainNumber(),
                request.trainName(),
                request.disruptionType(),
                request.message(),
                request.sourceStation(),
                request.destStation(),
                request.alternativeRoute(),
                request.effectiveDate()
        );

        if (sent) {
            return ResponseEntity.ok(ApiResponse.success(
                    "Sample Route Disruption & Safety Advisory email sent to " + request.email() + "!",
                    true
            ));
        } else {
            return ResponseEntity.status(500).body(ApiResponse.error(
                    "Failed to dispatch disruption advisory email via Brevo. Please check email address."
            ));
        }
    }
}
