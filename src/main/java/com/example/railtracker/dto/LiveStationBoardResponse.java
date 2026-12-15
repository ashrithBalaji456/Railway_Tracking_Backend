package com.example.railtracker.dto;

import java.util.List;

public record LiveStationBoardResponse(
    StationInfo station,
    WindowInfo window,
    List<LiveStationBoardTrain> trains
) {
    public record StationInfo(
        String code,
        String name,
        String city,
        Double lat,
        Double lng
    ) {}

    public record WindowInfo(
        String from,
        String to,
        Integer hours,
        String fromDateTime,
        String toDateTime
    ) {
        public WindowInfo(String from, String to, Integer hours) {
            this(from, to, hours, null, null);
        }
    }

    public record LiveStationBoardTrain(
        String trainNumber,
        String trainName,
        String trainType,
        StationCodeName source,
        StationCodeName destination,
        StationPassType passType,
        String scheduledArrival,
        String scheduledDeparture,
        String expectedArrival,
        String expectedDeparture,
        Integer delayMinutes,
        String platform,
        StationTrainLiveStatus liveStatus,
        String runningDays,
        String actualArrival,
        String actualDeparture,
        String journeyDate,
        String rakeType,
        String disruptionStatus,
        String disruptionMessage
    ) {
        public LiveStationBoardTrain(
            String trainNumber,
            String trainName,
            String trainType,
            StationCodeName source,
            StationCodeName destination,
            StationPassType passType,
            String scheduledArrival,
            String scheduledDeparture,
            String expectedArrival,
            String expectedDeparture,
            Integer delayMinutes,
            String platform,
            StationTrainLiveStatus liveStatus,
            String runningDays,
            String actualArrival,
            String actualDeparture,
            String journeyDate,
            String rakeType
        ) {
            this(trainNumber, trainName, trainType, source, destination, passType, scheduledArrival, scheduledDeparture,
                 expectedArrival, expectedDeparture, delayMinutes, platform, liveStatus, runningDays,
                 actualArrival, actualDeparture, journeyDate, rakeType, null, null);
        }
        public LiveStationBoardTrain(
            String trainNumber,
            String trainName,
            String trainType,
            StationCodeName source,
            StationCodeName destination,
            StationPassType passType,
            String scheduledArrival,
            String scheduledDeparture,
            String expectedArrival,
            String expectedDeparture,
            Integer delayMinutes,
            String platform,
            StationTrainLiveStatus liveStatus,
            String runningDays,
            String actualArrival,
            String actualDeparture,
            String journeyDate
        ) {
            this(trainNumber, trainName, trainType, source, destination, passType, scheduledArrival, scheduledDeparture,
                 expectedArrival, expectedDeparture, delayMinutes, platform, liveStatus, runningDays,
                 actualArrival, actualDeparture, journeyDate, null);
        }
        public LiveStationBoardTrain(
            String trainNumber,
            String trainName,
            String trainType,
            StationCodeName source,
            StationCodeName destination,
            StationPassType passType,
            String scheduledArrival,
            String scheduledDeparture,
            String expectedArrival,
            String expectedDeparture,
            Integer delayMinutes,
            String platform,
            StationTrainLiveStatus liveStatus,
            String runningDays,
            String actualArrival,
            String actualDeparture
        ) {
            this(trainNumber, trainName, trainType, source, destination, passType, scheduledArrival, scheduledDeparture,
                 expectedArrival, expectedDeparture, delayMinutes, platform, liveStatus, runningDays, actualArrival, actualDeparture, null, null);
        }

        public LiveStationBoardTrain(
            String trainNumber,
            String trainName,
            String trainType,
            StationCodeName source,
            StationCodeName destination,
            StationPassType passType,
            String scheduledArrival,
            String scheduledDeparture,
            String expectedArrival,
            String expectedDeparture,
            Integer delayMinutes,
            String platform,
            StationTrainLiveStatus liveStatus,
            String runningDays
        ) {
            this(trainNumber, trainName, trainType, source, destination, passType, scheduledArrival, scheduledDeparture,
                 expectedArrival, expectedDeparture, delayMinutes, platform, liveStatus, runningDays, null, null, null);
        }
    }

    public record StationCodeName(
        String code,
        String name
    ) {}
}
