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

    @Query("""
            SELECT s1.stationCode, s2.stationCode, s2.stationName, s2.latitude, s2.longitude, COUNT(DISTINCT ts1.train.id)
            FROM TrainStation ts1
            JOIN ts1.station s1
            JOIN TrainStation ts2 ON ts2.train.id = ts1.train.id
                AND (ts2.sequenceNumber = ts1.sequenceNumber - 1 OR ts2.sequenceNumber = ts1.sequenceNumber + 1)
            JOIN ts2.station s2
            WHERE s1.stationCode IN :hubCodes AND s2.stationCode <> s1.stationCode
            GROUP BY s1.stationCode, s2.stationCode, s2.stationName, s2.latitude, s2.longitude
            HAVING COUNT(DISTINCT ts1.train.id) >= 2
            ORDER BY COUNT(DISTINCT ts1.train.id) DESC
            """)
    List<Object[]> findJunctionAdjacentStations(@Param("hubCodes") java.util.Collection<String> hubCodes);
}
