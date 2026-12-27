package com.example.railtracker.repository;

import com.example.railtracker.entity.BlogTipEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface BlogTipRepository extends JpaRepository<BlogTipEntity, String> {
    List<BlogTipEntity> findByArticleSlugOrderByCreatedAtDesc(String articleSlug);
    Optional<BlogTipEntity> findByIdAndArticleSlug(String id, String articleSlug);
}
