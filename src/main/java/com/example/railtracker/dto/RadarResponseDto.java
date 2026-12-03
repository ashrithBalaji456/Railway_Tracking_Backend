package com.example.railtracker.dto;

import java.util.List;

public record RadarResponseDto(
        String hubCode,
        String hubName,
        Double hubLat,
        Double hubLng,
        boolean cacheHit,
        long fetchedAtEpochMs,
        List<RadarHubDto> visibleHubs,
        List<RadarTrainPinDto> trains
) {
    public record RadarHubDto(
            String stationCode,
            String stationName,
            String category,
            Double latitude,
            Double longitude
    ) {}

    public record RadarTrainPinDto(
            String trainNumber,
            String trainName,
            String trainType,
            String sourceStation,
            String destinationStation,
            String nearStationCode,
            String nearStationName,
            Double latitude,
            Double longitude,
            Double bearingDegrees,
            Integer delayMinutes,
            Boolean isHalt,
            String liveStatus,
            String scheduledTime
    ) {}
}
