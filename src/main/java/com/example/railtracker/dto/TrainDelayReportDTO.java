package com.example.railtracker.dto;

import java.io.Serializable;
import java.util.List;

public record TrainDelayReportDTO(
    String trainNumber,
    String trainName,
    Integer avgArrivalDelayMinutes,
    Integer avgDepartureDelayMinutes,
    Double ontimePercentage,
    Integer totalRunsSampled,
    String punctualityGrade,
    String remarks,
    Integer maxArrivalDelayMinutes,
    String maxDelayStationCode,
    String maxDelayStationName,
    List<StationDelayDTO> stationDelays
) implements Serializable {
    public TrainDelayReportDTO(
        String trainNumber,
        String trainName,
        Integer avgArrivalDelayMinutes,
        Integer avgDepartureDelayMinutes,
        Double ontimePercentage,
        Integer totalRunsSampled,
        String punctualityGrade,
        String remarks
    ) {
        this(
            trainNumber,
            trainName,
            avgArrivalDelayMinutes,
            avgDepartureDelayMinutes,
            ontimePercentage,
            totalRunsSampled,
            punctualityGrade,
            remarks,
            null,
            null,
            null,
            List.of()
        );
    }

    public record StationDelayDTO(
        String stationCode,
        String stationName,
        Integer averageArrivalDelayMinutes,
        Integer averageDepartureDelayMinutes,
        Double onTimePercentage
    ) implements Serializable {}

    public Double onTimePercentage() {
        return ontimePercentage;
    }

    public Integer historicalAverageDelayMinutes() {
        return avgArrivalDelayMinutes;
    }
}

