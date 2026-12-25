package com.example.railtracker.repository;

import com.example.railtracker.entity.CorridorTrackSegment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface CorridorTrackSegmentRepository extends JpaRepository<CorridorTrackSegment, Long> {
    List<CorridorTrackSegment> findBySegmentKeyIn(Collection<String> segmentKeys);
}
