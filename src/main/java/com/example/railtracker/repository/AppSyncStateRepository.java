package com.example.railtracker.repository;

import com.example.railtracker.entity.AppSyncState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AppSyncStateRepository extends JpaRepository<AppSyncState, String> {
}
