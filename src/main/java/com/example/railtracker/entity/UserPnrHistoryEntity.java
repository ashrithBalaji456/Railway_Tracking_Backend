package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "user_pnr_history", uniqueConstraints = {
    @UniqueConstraint(name = "uk_user_pnr_history_user_pnr", columnNames = {"user_id", "pnr"})
}, indexes = {
    @Index(name = "idx_user_pnr_history_user_saved", columnList = "user_id,savedAt")
})
public class UserPnrHistoryEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false, length = 16)
    private String pnr;

    @Column(length = 120)
    private String zone;

    @Column(length = 64)
    private String displayDate;

    @Column(nullable = false)
    private LocalDateTime savedAt;

    public UserPnrHistoryEntity() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }

    public String getPnr() { return pnr; }
    public void setPnr(String pnr) { this.pnr = pnr; }

    public String getZone() { return zone; }
    public void setZone(String zone) { this.zone = zone; }

    public String getDisplayDate() { return displayDate; }
    public void setDisplayDate(String displayDate) { this.displayDate = displayDate; }

    public LocalDateTime getSavedAt() { return savedAt; }
    public void setSavedAt(LocalDateTime savedAt) { this.savedAt = savedAt; }
}
