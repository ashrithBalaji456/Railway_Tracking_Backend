package com.example.railtracker.dto;

import java.util.List;

/**
 * Quota-safe live corridor & crossing schematic payload centered around a train's current station.
 */
public record TrainCorridorDto(
        String trainNumber,
        String trainName,
        String trainType,
        String currentStationCode,
        String currentStationName,
        String focalHubCode,
        String focalHubName,
        boolean hubCacheHit,
        long fetchedAtMs,
        List<CorridorStationDto> stations,
        List<CorridorTrainDto> trains,
        List<CorridorSegmentDto> segments,
        List<CorridorBranchDto> branches
) {
    /** Backward-compatible 11-arg constructor. */
    public TrainCorridorDto(
            String trainNumber,
            String trainName,
            String trainType,
            String currentStationCode,
            String currentStationName,
            String focalHubCode,
            String focalHubName,
            boolean hubCacheHit,
            long fetchedAtMs,
            List<CorridorStationDto> stations,
            List<CorridorTrainDto> trains
    ) {
        this(trainNumber, trainName, trainType, currentStationCode, currentStationName,
                focalHubCode, focalHubName, hubCacheHit, fetchedAtMs, stations, trains, List.of(), List.of());
    }

    /** Backward-compatible 12-arg constructor. */
    public TrainCorridorDto(
            String trainNumber,
            String trainName,
            String trainType,
            String currentStationCode,
            String currentStationName,
            String focalHubCode,
            String focalHubName,
            boolean hubCacheHit,
            long fetchedAtMs,
            List<CorridorStationDto> stations,
            List<CorridorTrainDto> trains,
            List<CorridorSegmentDto> segments
    ) {
        this(trainNumber, trainName, trainType, currentStationCode, currentStationName,
                focalHubCode, focalHubName, hubCacheHit, fetchedAtMs, stations, trains, segments, List.of());
    }

    public record CorridorBranchDto(
            String junctionCode,        // e.g. "KZJ"
            String branchLabel,         // e.g. "Warangal side"
            String side,                // LEFT | RIGHT (real geo side vs corridor forward vector)
            String towardStationCode,   // off-route neighbor station code (e.g. "WL")
            List<CorridorBranchTrainDto> trains
    ) {}

    public record CorridorBranchTrainDto(
            String trainNumber,
            String trainName,
            String categoryBadge,
            String branchDirection,     // INBOUND | OUTBOUND
            String stationCode,         // real station code on branch (e.g. "WL")
            String stationName,         // real station name (e.g. "Warangal")
            String locationLabel,       // e.g. "At WARANGAL" or "WARANGAL – KAZIPET JN"
            String status,              // AT_STATION | DEPARTED | ARRIVED | UPCOMING
            Integer delayMinutes,
            String platform,
            String timeLabel,           // HH:mm 24h for 12h formatting on client
            String dataSource,          // LIVE_CACHE | HUB_LIVE
            String mergeEtaNote         // optional text-only ETA comparison at junction (nullable; never alters pin position!)
    ) {
        /** Backward-compatible 12-arg constructor. */
        public CorridorBranchTrainDto(
                String trainNumber, String trainName, String categoryBadge, String branchDirection,
                String stationCode, String stationName, String locationLabel, String status,
                Integer delayMinutes, String platform, String timeLabel, String dataSource
        ) {
            this(trainNumber, trainName, categoryBadge, branchDirection, stationCode, stationName,
                    locationLabel, status, delayMinutes, platform, timeLabel, dataSource, null);
        }
    }

    public record CorridorSegmentDto(
            String fromCode,
            String toCode,
            int trackCount,     // 1, 2, 3, or 4
            String trackSource  // OSM | LIVE_EXPANDED | AUTO
    ) {}

    public record CorridorStationDto(
            String stationCode,
            String stationName,
            String category,
            int sequenceNumber,
            double distanceKm,
            boolean isCurrentTrainHalt,
            boolean isCurrentLocation,
            int platformCount,
            String platformSource, // VERIFIED | EXPANDED | AUTO
            Integer assignedPlatformForCurrent,
            String scheduledArrival,
            String scheduledDeparture,
            String actualOrExpectedTime
    ) {}

    public record CorridorTrainDto(
            String trainNumber,
            String trainName,
            String trainType,
            String categoryBadge,   // SUF, MEX, RAJ, VB, MEMU, etc.
            String relation,        // CURRENT | AHEAD | BEHIND | CROSSING | CROSSED
            int directionSign,      // +1 = same direction (up), -1 = opposite (down)
            double corridorPos,     // continuous index in stations list (0 .. stations.size()-1)
            String trackStationCode,
            String nextStationCode,
            String locationLabel,   // e.g. "At GHATKESAR", "BIBINAGAR – PAGIDIPALLI", "Est. near CHARLAPALLI"
            String status,          // AT_STATION | ARRIVED | DEPARTED | UPCOMING | RUNNING
            Integer delayMinutes,   // signed: <0 early, 0 on time, >0 delayed
            String platform,        // real assigned PF only (nullable)
            String timeLabel,       // HH:mm 24h reference for 12h formatting on client
            String dataSource       // CURRENT_LIVE | LIVE_CACHE | HUB_LIVE | SCHEDULE_EST
    ) {}
}
