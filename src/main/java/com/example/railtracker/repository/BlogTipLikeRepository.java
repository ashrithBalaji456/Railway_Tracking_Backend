package com.example.railtracker.repository;

import com.example.railtracker.entity.BlogTipLikeEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.Collection;
import java.util.List;

@Repository
public interface BlogTipLikeRepository extends JpaRepository<BlogTipLikeEntity, Long> {
    boolean existsByTipIdAndUsername(String tipId, String username);
    List<BlogTipLikeEntity> findByUsernameAndTipIdIn(String username, Collection<String> tipIds);
}
