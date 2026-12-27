package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "user_bookmarks", uniqueConstraints = {
    @UniqueConstraint(name = "uk_user_bookmarks_user_slug", columnNames = {"user_id", "articleSlug"})
}, indexes = {
    @Index(name = "idx_user_bookmarks_user_saved", columnList = "user_id,savedAt")
})
public class UserBookmarkEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false, length = 160)
    private String articleSlug;

    @Column(columnDefinition = "TEXT")
    private String articleJson;

    @Column(nullable = false)
    private LocalDateTime savedAt;

    public UserBookmarkEntity() {}

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }

    public String getArticleSlug() { return articleSlug; }
    public void setArticleSlug(String articleSlug) { this.articleSlug = articleSlug; }

    public String getArticleJson() { return articleJson; }
    public void setArticleJson(String articleJson) { this.articleJson = articleJson; }

    public LocalDateTime getSavedAt() { return savedAt; }
    public void setSavedAt(LocalDateTime savedAt) { this.savedAt = savedAt; }
}
