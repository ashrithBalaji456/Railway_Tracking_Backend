package com.example.railtracker.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Lightweight persisted sync marker so scheduled background jobs (e.g. 24h train
 * catalog sync) remember their last completion time across Render restarts/redeploys.
 */
@Entity
@Table(name = "app_sync_state")
public class AppSyncState {

    @Id
    @Column(name = "sync_key", length = 64)
    private String syncKey;

    @Column(name = "last_synced_at")
    private Instant lastSyncedAt;

    @Column(name = "last_status", length = 64)
    private String lastStatus;

    @Column(name = "last_added_count")
    private Integer lastAddedCount;

    @Column(name = "last_updated_count")
    private Integer lastUpdatedCount;

    @Column(name = "last_feed_count")
    private Integer lastFeedCount;

    public AppSyncState() {}

    public AppSyncState(String syncKey) {
        this.syncKey = syncKey;
    }

    public String getSyncKey() {
        return syncKey;
    }

    public void setSyncKey(String syncKey) {
        this.syncKey = syncKey;
    }

    public Instant getLastSyncedAt() {
        return lastSyncedAt;
    }

    public void setLastSyncedAt(Instant lastSyncedAt) {
        this.lastSyncedAt = lastSyncedAt;
    }

    public String getLastStatus() {
        return lastStatus;
    }

    public void setLastStatus(String lastStatus) {
        this.lastStatus = lastStatus;
    }

    public Integer getLastAddedCount() {
        return lastAddedCount;
    }

    public void setLastAddedCount(Integer lastAddedCount) {
        this.lastAddedCount = lastAddedCount;
    }

    public Integer getLastUpdatedCount() {
        return lastUpdatedCount;
    }

    public void setLastUpdatedCount(Integer lastUpdatedCount) {
        this.lastUpdatedCount = lastUpdatedCount;
    }

    public Integer getLastFeedCount() {
        return lastFeedCount;
    }

    public void setLastFeedCount(Integer lastFeedCount) {
        this.lastFeedCount = lastFeedCount;
    }
}
