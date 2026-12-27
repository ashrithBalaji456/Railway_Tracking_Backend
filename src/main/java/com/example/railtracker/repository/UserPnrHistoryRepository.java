package com.example.railtracker.repository;

import com.example.railtracker.entity.UserPnrHistoryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface UserPnrHistoryRepository extends JpaRepository<UserPnrHistoryEntity, Long> {
    List<UserPnrHistoryEntity> findTop10ByUserIdOrderBySavedAtDesc(Long userId);
    Optional<UserPnrHistoryEntity> findByUserIdAndPnr(Long userId, String pnr);
    void deleteByUserIdAndPnr(Long userId, String pnr);
}
