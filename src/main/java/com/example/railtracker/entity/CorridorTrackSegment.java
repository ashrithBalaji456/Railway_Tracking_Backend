package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.Instant;

/**
 * Permanent PostgreSQL cache of physical railway block-section track counts (1..4)
 * derived from OpenStreetMap Overpass perpendicular cross-section analysis.
 * Canonical key stores min(codeA,codeB)|max(codeA,codeB) so both directions share 1 row forever.
 */
@Entity
@Table(name = "corridor_track_segments", indexes = {
        @Index(name = "idx_corridor_track_seg_key", columnList = "segmentKey", unique = true)
})
public class CorridorTrackSegment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 32)
    private String segmentKey;

    @Column(nullable = false, length = 16)
    private String stationA;

    @Column(nullable = false, length = 16)
    private String stationB;

    @Column(nullable = false)
    private Integer trackCount;

    @Column(nullable = false, length = 24)
    private String source; // OSM_OVERPASS

    @Column(nullable = false)
    private Instant updatedAt;

    public CorridorTrackSegment() {}

    public CorridorTrackSegment(String segmentKey, String stationA, String stationB, int trackCount, String source, Instant updatedAt) {
        this.segmentKey = segmentKey;
        this.stationA = stationA;
        this.stationB = stationB;
        this.trackCount = trackCount;
        this.source = source;
        this.updatedAt = updatedAt;
    }

    public Long getId() { return id; }
    public String getSegmentKey() { return segmentKey; }
    public void setSegmentKey(String segmentKey) { this.segmentKey = segmentKey; }
    public String getStationA() { return stationA; }
    public void setStationA(String stationA) { this.stationA = stationA; }
    public String getStationB() { return stationB; }
    public void setStationB(String stationB) { this.stationB = stationB; }
    public Integer getTrackCount() { return trackCount; }
    public void setTrackCount(Integer trackCount) { this.trackCount = trackCount; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
