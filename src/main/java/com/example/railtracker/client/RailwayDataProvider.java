package com.example.railtracker.client;

import com.example.railtracker.dto.*;
import java.util.List;

public interface RailwayDataProvider {
    List<StationDto> searchStations(String query);

    List<TrainDto> searchTrains(String query);

    default List<TrainDto> getCompressedTrainsLookup() {
        return List.of();
    }

    default java.util.Map<String, Integer> getSuburbanCities() {
        return java.util.Map.of();
    }

    default java.util.Map<String, String> getLocalTrainsByCity(String city) {
        return java.util.Map.of();
    }
    
    TrainDto getTrainDetails(String trainNumber);
    
    TrainDto getTrainDetails(String trainNumber, String journeyDate);
    
    TrainRouteDto getTrainRoute(String trainNumber);
    
    TrainRouteDto getTrainRoute(String trainNumber, String journeyDate);
    
    TrainLiveStatusDto getTrainLiveStatus(String trainNumber);
    
    TrainLiveStatusDto getTrainLiveStatus(String trainNumber, String journeyDate);
    
    List<StationBoardTrainDto> getStationBoard(String stationCode, boolean includeIntermediate);
    
    List<StationBoardTrainDto> getStationLiveBoard(String stationCode, int hoursAhead, String type);
    
    LiveStationBoardResponse getLiveStationBoardDetails(String stationCode, int hours);
    
    List<TrainBetweenStationsDto> getTrainsBetweenStations(String fromStationCode, String toStationCode, String date);

    TrainDelayReportDTO getTrainDelayReport(String trainNumber);

    TrainFareDTO getTrainFare(String trainNumber, String source, String destination);

    JourneyOverlayDTO getJourneyOverlay(Object requestBody);

    List<JourneyOptionDto> planMultiStopJourneys(List<String> stations, String date, Integer maxTransfers);

    default CoachCompositionDto getTrainCoaches(String trainNumber) {
        return null;
    }

    default CoachCompositionDto getTrainCoachesAtStation(String trainNumber, String stationCode) {
        return null;
    }
}

