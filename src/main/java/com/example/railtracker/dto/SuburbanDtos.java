package com.example.railtracker.dto;

import java.util.List;

public class SuburbanDtos {

    public record SuburbanCityDto(
            String city,
            String networkName,
            String zones,
            int activeTrainsCount,
            boolean supportedByLiveApi
    ) {}

    public record SuburbanTrainItemDto(
            String trainNumber,
            String trainName,
            String city,
            String lineTag,
            String sourceStation,
            String destinationStation,
            String scheduledTime,
            Boolean isHalt,
            String disruptionStatus,
            String disruptionMessage
    ) {
        public SuburbanTrainItemDto(
                String trainNumber,
                String trainName,
                String city,
                String lineTag,
                String sourceStation,
                String destinationStation,
                String scheduledTime,
                Boolean isHalt
        ) {
            this(trainNumber, trainName, city, lineTag, sourceStation, destinationStation, scheduledTime, isHalt, null, null);
        }

        public SuburbanTrainItemDto(String trainNumber, String trainName, String city, String lineTag) {
            this(trainNumber, trainName, city, lineTag, null, null, null, true, null, null);
        }
    }

    public record SuburbanTrainsResponseDto(
            String city,
            String networkName,
            int totalCount,
            int returnedCount,
            boolean cacheHit,
            long cachedAtEpochMs,
            List<SuburbanTrainItemDto> trains
    ) {}
}
