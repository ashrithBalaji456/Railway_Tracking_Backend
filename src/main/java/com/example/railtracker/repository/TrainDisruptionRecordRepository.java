package com.example.railtracker.repository;

import com.example.railtracker.entity.TrainDisruptionRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TrainDisruptionRecordRepository extends JpaRepository<TrainDisruptionRecord, Long> {

    List<TrainDisruptionRecord> findByEffectiveDateOrderByPrimaryTypeAscTrainNumberAsc(String effectiveDate);

    List<TrainDisruptionRecord> findByEffectiveDateIn(Collection<String> effectiveDates);

    Optional<TrainDisruptionRecord> findFirstByTrainNumberAndEffectiveDateOrderByFetchedAtDesc(
            String trainNumber,
            String effectiveDate
    );

    List<TrainDisruptionRecord> findByTrainNumberOrderByEffectiveDateDesc(String trainNumber);

    @Query("SELECT MAX(r.effectiveDate) FROM TrainDisruptionRecord r")
    Optional<String> findLatestEffectiveDate();

    @Query("SELECT MAX(r.fetchedAt) FROM TrainDisruptionRecord r")
    Optional<LocalDateTime> findLatestFetchedAt();

    List<TrainDisruptionRecord> findByFetchedAtGreaterThanEqualOrderByPrimaryTypeAscTrainNumberAsc(LocalDateTime cutoff);

    @Query("SELECT MAX(r.fetchedAt) FROM TrainDisruptionRecord r WHERE r.effectiveDate = :effectiveDate")
    Optional<LocalDateTime> findLatestFetchedAtByEffectiveDate(@Param("effectiveDate") String effectiveDate);

    @Query("SELECT DISTINCT r.effectiveDate FROM TrainDisruptionRecord r ORDER BY r.effectiveDate DESC")
    List<String> findDistinctEffectiveDatesDesc();
}
