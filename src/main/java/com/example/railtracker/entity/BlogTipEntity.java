package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "blog_tips", indexes = {
    @Index(name = "idx_blog_tips_slug_created", columnList = "articleSlug,createdAt")
})
public class BlogTipEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 160)
    private String articleSlug;

    @Column(length = 50)
    private String ownerUsername;

    @Column(nullable = false, length = 120)
    private String authorName;

    @Column(nullable = false, length = 120)
    private String authorHandle;

    @Column(nullable = false, length = 80)
    private String category;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String tipText;

    @Column(length = 500)
    private String photoUrl;

    @Column(length = 60)
    private String travelDate;

    @Column(nullable = false)
    private int likesCount = 0;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    public BlogTipEntity() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getArticleSlug() { return articleSlug; }
    public void setArticleSlug(String articleSlug) { this.articleSlug = articleSlug; }

    public String getOwnerUsername() { return ownerUsername; }
    public void setOwnerUsername(String ownerUsername) { this.ownerUsername = ownerUsername; }

    public String getAuthorName() { return authorName; }
    public void setAuthorName(String authorName) { this.authorName = authorName; }

    public String getAuthorHandle() { return authorHandle; }
    public void setAuthorHandle(String authorHandle) { this.authorHandle = authorHandle; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public String getTipText() { return tipText; }
    public void setTipText(String tipText) { this.tipText = tipText; }

    public String getPhotoUrl() { return photoUrl; }
    public void setPhotoUrl(String photoUrl) { this.photoUrl = photoUrl; }

    public String getTravelDate() { return travelDate; }
    public void setTravelDate(String travelDate) { this.travelDate = travelDate; }

    public int getLikesCount() { return likesCount; }
    public void setLikesCount(int likesCount) { this.likesCount = likesCount; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
