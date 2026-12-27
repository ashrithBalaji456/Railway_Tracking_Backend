package com.example.railtracker.repository;

import com.example.railtracker.entity.RailAiMessageEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface RailAiMessageRepository extends JpaRepository<RailAiMessageEntity, Long> {
    List<RailAiMessageEntity> findTop60ByUserIdOrderByCreatedAtDescIdDesc(Long userId);
    void deleteByUserId(Long userId);
}
