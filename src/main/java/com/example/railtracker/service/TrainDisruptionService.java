package com.example.railtracker.service;

import com.example.railtracker.dto.TrainExceptionDTO;
import com.example.railtracker.dto.TrainExceptionSummaryDTO;
import java.util.List;
import java.util.Optional;

public interface TrainDisruptionService {
    List<TrainExceptionDTO> getExceptions(String type);

    default List<TrainExceptionDTO> getExceptions(String type, String date, boolean forceRefresh) {
        return getExceptions(type);
    }

    TrainExceptionSummaryDTO getExceptionsSummary();

    default Optional<TrainExceptionDTO> findDisruptionForTrainOnDate(String trainNumber, String date) {
        return Optional.empty();
    }

    default List<String> getAvailableDisruptionDates() {
        return List.of();
    }

    default boolean clearStaleCancellationIfReinstated(String trainNumber, String effectiveDate) {
        return false;
    }

    default long getLastMutationMs() {
        return 0L;
    }
}

