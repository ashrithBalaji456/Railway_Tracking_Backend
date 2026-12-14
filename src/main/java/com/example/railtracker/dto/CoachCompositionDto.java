package com.example.railtracker.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record CoachCompositionDto(
        String trainNumber,
        String trainName,
        String rakeType,          // "LHB", "ICF", "TRAINSET", or null if unknown
        boolean rakeTypeInferred, // true if inferred from coachPosition/train category rather than explicit upstream rakeType
        Integer totalCoaches,
        String coachPosition,     // hyphen-separated formation string (e.g. ENG-EOG-A5-...-EOG)
        Map<String, Integer> summary,
        List<CoachItemDto> coaches,
        String stationCode,       // optional: populated for /coaches/{station}
        String stationName,       // optional: populated for /coaches/{station}
        String platform,          // optional: populated for /coaches/{station}
        Boolean reversal,         // optional: true if rake reverses before/at station
        Instant updatedAt,
        String source             // "database", "cache", or "railradar"
) {
    public record CoachItemDto(
            Integer position,
            String code,
            String classType,     // normalized or raw code: "1A", "2A", "3A", "3E", "SL", "CC", "EC", "EV", "EA", "2S", "GEN", "PC", "EOG", "SLRD", "LOCO"
            String className,
            String category,      // e.g. "ac", "sleeper", "seating", "loco", "slrd", "pantry", "general"
            String coachBuildType,// e.g. "LWACCW", "LWSCN", "LHB", "ICF"
            Integer totalBerths,
            Boolean hasSeats,
            String rakeCompatibility
    ) {}
}
