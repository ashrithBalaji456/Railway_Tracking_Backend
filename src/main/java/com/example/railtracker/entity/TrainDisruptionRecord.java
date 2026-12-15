package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(
    name = "train_disruption_records",
    uniqueConstraints = {
        @UniqueConstraint(name = "uk_disruption_train_date", columnNames = {"train_number", "effective_date"})
    },
    indexes = {
        @Index(name = "idx_disruption_effective_date", columnList = "effective_date"),
        @Index(name = "idx_disruption_train_number", columnList = "train_number")
    }
)
public class TrainDisruptionRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "train_number", nullable = false, length = 16)
    private String trainNumber;

    @Column(name = "effective_date", nullable = false, length = 16)
    private String effectiveDate;

    @Column(name = "train_name", length = 220)
    private String trainName;

    @Column(name = "train_type", length = 80)
    private String trainType;

    @Column(name = "source_station_code", length = 16)
    private String sourceStationCode;

    @Column(name = "source_station_name", length = 160)
    private String sourceStationName;

    @Column(name = "destination_station_code", length = 16)
    private String destinationStationCode;

    @Column(name = "destination_station_name", length = 160)
    private String destinationStationName;

    @Column(name = "status", length = 48)
    private String status;

    @Column(name = "primary_type", length = 48)
    private String primaryType;

    @Column(name = "message", columnDefinition = "TEXT")
    private String message;

    @Column(name = "exceptions_json", columnDefinition = "TEXT")
    private String exceptionsJson;

    @Column(name = "skipped_stations_json", columnDefinition = "TEXT")
    private String skippedStationsJson;

    @Column(name = "last_updated_at", length = 80)
    private String lastUpdatedAt;

    @Column(name = "running_days", length = 100)
    private String runningDays;

    private Integer distance;

    private Integer duration;

    @Column(name = "fetched_at", nullable = false)
    private LocalDateTime fetchedAt;

    public TrainDisruptionRecord() {}

    public Long getId() { return id; }
    public String getTrainNumber() { return trainNumber; }
    public void setTrainNumber(String trainNumber) { this.trainNumber = trainNumber; }
    public String getEffectiveDate() { return effectiveDate; }
    public void setEffectiveDate(String effectiveDate) { this.effectiveDate = effectiveDate; }
    public String getTrainName() { return trainName; }
    public void setTrainName(String trainName) { this.trainName = trainName; }
    public String getTrainType() { return trainType; }
    public void setTrainType(String trainType) { this.trainType = trainType; }
    public String getSourceStationCode() { return sourceStationCode; }
    public void setSourceStationCode(String sourceStationCode) { this.sourceStationCode = sourceStationCode; }
    public String getSourceStationName() { return sourceStationName; }
    public void setSourceStationName(String sourceStationName) { this.sourceStationName = sourceStationName; }
    public String getDestinationStationCode() { return destinationStationCode; }
    public void setDestinationStationCode(String destinationStationCode) { this.destinationStationCode = destinationStationCode; }
    public String getDestinationStationName() { return destinationStationName; }
    public void setDestinationStationName(String destinationStationName) { this.destinationStationName = destinationStationName; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getPrimaryType() { return primaryType; }
    public void setPrimaryType(String primaryType) { this.primaryType = primaryType; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public String getExceptionsJson() { return exceptionsJson; }
    public void setExceptionsJson(String exceptionsJson) { this.exceptionsJson = exceptionsJson; }
    public String getSkippedStationsJson() { return skippedStationsJson; }
    public void setSkippedStationsJson(String skippedStationsJson) { this.skippedStationsJson = skippedStationsJson; }
    public String getLastUpdatedAt() { return lastUpdatedAt; }
    public void setLastUpdatedAt(String lastUpdatedAt) { this.lastUpdatedAt = lastUpdatedAt; }
    public String getRunningDays() { return runningDays; }
    public void setRunningDays(String runningDays) { this.runningDays = runningDays; }
    public Integer getDistance() { return distance; }
    public void setDistance(Integer distance) { this.distance = distance; }
    public Integer getDuration() { return duration; }
    public void setDuration(Integer duration) { this.duration = duration; }
    public LocalDateTime getFetchedAt() { return fetchedAt; }
    public void setFetchedAt(LocalDateTime fetchedAt) { this.fetchedAt = fetchedAt; }
}
