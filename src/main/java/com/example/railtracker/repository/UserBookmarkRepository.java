package com.example.railtracker.repository;

import com.example.railtracker.entity.UserBookmarkEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserBookmarkRepository extends JpaRepository<UserBookmarkEntity, Long> {
    List<UserBookmarkEntity> findByUserIdOrderBySavedAtDesc(Long userId);
    Optional<UserBookmarkEntity> findByUserIdAndArticleSlug(Long userId, String articleSlug);
    void deleteByUserIdAndArticleSlug(Long userId, String articleSlug);
}
