package com.example.railtracker.dto;

import java.time.LocalTime;

public record JourneyOptionDto(
    boolean direct,
    String firstTrainNumber,
    String firstTrainName,
    String originStationCode,
    String originStationName,
    LocalTime originDepartureTime,
    String destinationStationCode,
    String destinationStationName,
    LocalTime destinationArrivalTime,
    
    // Connection fields (null if direct)
    String secondTrainNumber,
    String secondTrainName,
    String transferStationCode,
    String transferStationName,
    LocalTime transferArrivalTime,
    LocalTime transferDepartureTime,
    Integer layoverMinutes,
    String layoverWarning, // TIGHT_CONNECTION, LONG_LAYOVER, or null
    
    Integer totalDurationMinutes,
    String firstTrainRunDays,
    String secondTrainRunDays,

    // Distance & Rake/Disruption fields
    Double firstLegDistanceKm,
    Double secondLegDistanceKm,
    Double totalDistanceKm,
    String firstTrainRakeType,
    String secondTrainRakeType,
    String firstTrainDisruptionStatus,
    String firstTrainDisruptionMessage,
    String secondTrainDisruptionStatus,
    String secondTrainDisruptionMessage,
    String firstTrainJourneyDate,
    String secondTrainJourneyDate
) {
    public JourneyOptionDto(
        boolean direct,
        String firstTrainNumber,
        String firstTrainName,
        String originStationCode,
        String originStationName,
        LocalTime originDepartureTime,
        String destinationStationCode,
        String destinationStationName,
        LocalTime destinationArrivalTime,
        String secondTrainNumber,
        String secondTrainName,
        String transferStationCode,
        String transferStationName,
        LocalTime transferArrivalTime,
        LocalTime transferDepartureTime,
        Integer layoverMinutes,
        String layoverWarning,
        Integer totalDurationMinutes,
        String firstTrainRunDays,
        String secondTrainRunDays,
        Double firstLegDistanceKm,
        Double secondLegDistanceKm,
        Double totalDistanceKm,
        String firstTrainRakeType,
        String secondTrainRakeType,
        String firstTrainDisruptionStatus,
        String firstTrainDisruptionMessage,
        String secondTrainDisruptionStatus,
        String secondTrainDisruptionMessage
    ) {
        this(direct, firstTrainNumber, firstTrainName, originStationCode, originStationName, originDepartureTime,
             destinationStationCode, destinationStationName, destinationArrivalTime, secondTrainNumber, secondTrainName,
             transferStationCode, transferStationName, transferArrivalTime, transferDepartureTime, layoverMinutes,
             layoverWarning, totalDurationMinutes, firstTrainRunDays, secondTrainRunDays,
             firstLegDistanceKm, secondLegDistanceKm, totalDistanceKm, firstTrainRakeType, secondTrainRakeType,
             firstTrainDisruptionStatus, firstTrainDisruptionMessage, secondTrainDisruptionStatus,
             secondTrainDisruptionMessage, null, null);
    }
    public JourneyOptionDto(
        boolean direct,
        String firstTrainNumber,
        String firstTrainName,
        String originStationCode,
        String originStationName,
        LocalTime originDepartureTime,
        String destinationStationCode,
        String destinationStationName,
        LocalTime destinationArrivalTime,
        String secondTrainNumber,
        String secondTrainName,
        String transferStationCode,
        String transferStationName,
        LocalTime transferArrivalTime,
        LocalTime transferDepartureTime,
        Integer layoverMinutes,
        String layoverWarning,
        Integer totalDurationMinutes,
        String firstTrainRunDays,
        String secondTrainRunDays,
        Double firstLegDistanceKm,
        Double secondLegDistanceKm,
        Double totalDistanceKm,
        String firstTrainRakeType,
        String secondTrainRakeType
    ) {
        this(direct, firstTrainNumber, firstTrainName, originStationCode, originStationName, originDepartureTime,
             destinationStationCode, destinationStationName, destinationArrivalTime, secondTrainNumber, secondTrainName,
             transferStationCode, transferStationName, transferArrivalTime, transferDepartureTime, layoverMinutes,
             layoverWarning, totalDurationMinutes, firstTrainRunDays, secondTrainRunDays,
             firstLegDistanceKm, secondLegDistanceKm, totalDistanceKm, firstTrainRakeType, secondTrainRakeType,
             null, null, null, null);
    }
    public JourneyOptionDto(
        boolean direct,
        String firstTrainNumber,
        String firstTrainName,
        String originStationCode,
        String originStationName,
        LocalTime originDepartureTime,
        String destinationStationCode,
        String destinationStationName,
        LocalTime destinationArrivalTime,
        String secondTrainNumber,
        String secondTrainName,
        String transferStationCode,
        String transferStationName,
        LocalTime transferArrivalTime,
        LocalTime transferDepartureTime,
        Integer layoverMinutes,
        String layoverWarning,
        Integer totalDurationMinutes,
        String firstTrainRunDays,
        String secondTrainRunDays,
        Double firstLegDistanceKm,
        Double secondLegDistanceKm,
        Double totalDistanceKm
    ) {
        this(direct, firstTrainNumber, firstTrainName, originStationCode, originStationName, originDepartureTime,
             destinationStationCode, destinationStationName, destinationArrivalTime, secondTrainNumber, secondTrainName,
             transferStationCode, transferStationName, transferArrivalTime, transferDepartureTime, layoverMinutes,
             layoverWarning, totalDurationMinutes, firstTrainRunDays, secondTrainRunDays,
             firstLegDistanceKm, secondLegDistanceKm, totalDistanceKm, null, null);
    }
    public JourneyOptionDto(
        boolean direct,
        String firstTrainNumber,
        String firstTrainName,
        String originStationCode,
        String originStationName,
        LocalTime originDepartureTime,
        String destinationStationCode,
        String destinationStationName,
        LocalTime destinationArrivalTime,
        String secondTrainNumber,
        String secondTrainName,
        String transferStationCode,
        String transferStationName,
        LocalTime transferArrivalTime,
        LocalTime transferDepartureTime,
        Integer layoverMinutes,
        String layoverWarning,
        Integer totalDurationMinutes,
        String firstTrainRunDays,
        String secondTrainRunDays
    ) {
        this(direct, firstTrainNumber, firstTrainName, originStationCode, originStationName, originDepartureTime,
             destinationStationCode, destinationStationName, destinationArrivalTime, secondTrainNumber, secondTrainName,
             transferStationCode, transferStationName, transferArrivalTime, transferDepartureTime, layoverMinutes,
             layoverWarning, totalDurationMinutes, firstTrainRunDays, secondTrainRunDays, null, null, null);
    }
}
