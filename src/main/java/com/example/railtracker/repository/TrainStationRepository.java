package com.example.railtracker.repository;

import com.example.railtracker.entity.TrainStation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface TrainStationRepository extends JpaRepository<TrainStation, Long> {
    List<TrainStation> findByTrainTrainNumberOrderBySequenceNumberAsc(String trainNumber);

    @Query("SELECT ts FROM TrainStation ts JOIN FETCH ts.station WHERE ts.train.trainNumber = :trainNumber ORDER BY ts.sequenceNumber ASC")
    List<TrainStation> findByTrainNumberWithStationsOrderBySequenceNumberAsc(@Param("trainNumber") String trainNumber);

    @Query("SELECT ts FROM TrainStation ts JOIN FETCH ts.station JOIN FETCH ts.train WHERE ts.train.trainNumber IN :trainNumbers ORDER BY ts.train.trainNumber ASC, ts.sequenceNumber ASC")
    List<TrainStation> findByTrainNumberInWithStationsOrderBySequenceNumberAsc(@Param("trainNumbers") java.util.Collection<String> trainNumbers);

    boolean existsByTrainTrainNumber(String trainNumber);

    List<TrainStation> findByStationStationCode(String stationCode);

    List<TrainStation> findByStationStationCodeAndStopType(String stationCode, String stopType);

    @Query("SELECT ts FROM TrainStation ts JOIN FETCH ts.train JOIN FETCH ts.station WHERE ts.station.stationCode = :stationCode")
    List<TrainStation> findByStationCodeWithDetails(@Param("stationCode") String stationCode);

    @Query("SELECT ts FROM TrainStation ts JOIN FETCH ts.train JOIN FETCH ts.station WHERE ts.station.stationCode IN :stationCodes")
    List<TrainStation> findByStationCodesWithDetails(@Param("stationCodes") java.util.Collection<String> stationCodes);
}
