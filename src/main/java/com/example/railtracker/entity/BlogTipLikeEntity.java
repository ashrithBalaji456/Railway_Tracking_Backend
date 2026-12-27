package com.example.railtracker.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "blog_tip_likes", uniqueConstraints = {
    @UniqueConstraint(name = "uk_blog_tip_likes_tip_user", columnNames = {"tipId", "username"})
})
public class BlogTipLikeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String tipId;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    public BlogTipLikeEntity() {}

    public BlogTipLikeEntity(String tipId, String username, LocalDateTime createdAt) {
        this.tipId = tipId;
        this.username = username;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }

    public String getTipId() { return tipId; }
    public void setTipId(String tipId) { this.tipId = tipId; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
