package com.example.railtracker.client;

import com.example.railtracker.client.RailRadarClient.RailRadarTrainLiveStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class RailRadarClientLiveStatusMappingTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private RailRadarClient clientWithFixedIstClock(String isoInstant) {
        Clock fixed = Clock.fixed(Instant.parse(isoInstant), ZoneId.of("Asia/Kolkata"));
        return new RailRadarClient(WebClient.builder(), "https://example.invalid/v1", "test-key") {
            @Override
            protected Clock clockForIst() {
                return fixed;
            }
        };
    }

    @Test
    void preDepartureTrainDoesNotLeakLegSpeedOrShowAtStationHoursEarly() throws Exception {
        // 00:49 IST on 2026-12-05 (more than 3 hours before 03:50 IST departure from BPQ)
        RailRadarClient client = clientWithFixedIstClock("2026-12-04T19:19:00Z");

        String json = """
            {
              "startDate": "2026-12-05",
              "data": {
                "trainNumber": "17035",
                "trainName": "Balharshah - Kazipet Express",
                "runStatus": "running",
                "delayMinutes": 0,
                "currentLocation": {
                  "stationCode": "BPQ",
                  "stationName": "Balharshah",
                  "status": "at-station"
                },
                "nextHalt": {
                  "stationCode": "MAGH",
                  "stationName": "Manikgarh"
                },
                "route": [
                  {
                    "sequence": 1,
                    "stationCode": "BPQ",
                    "stationName": "Balharshah",
                    "isHalt": true,
                    "scheduledDeparture": "03:50",
                    "expectedDeparture": "03:50",
                    "status": "at-station",
                    "delayMinutes": 0,
                    "speedToNextStationKmph": 64.7
                  },
                  {
                    "sequence": 2,
                    "stationCode": "MAGH",
                    "stationName": "Manikgarh",
                    "isHalt": true,
                    "scheduledArrival": "03:59",
                    "expectedArrival": "04:32",
                    "status": "upcoming",
                    "delayMinutes": 33,
                    "speedToNextStationKmph": 80.3
                  }
                ]
              }
            }
            """;

        JsonNode root = mapper.readTree(json);
        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17035", root);

        assertNotNull(parsed);
        assertEquals("not-started", parsed.runStatus());
        assertEquals(0.0, parsed.speed());
        assertEquals("BPQ", parsed.currentStationCode());
        assertEquals("Yet to start from Balharshah (BPQ)", parsed.lastLocationInfo());
        assertEquals("scheduled", parsed.stations().get(0).status());
    }

    @Test
    void runningTrainUsesGenuineLiveSpeedAndPreservesDepartedTelemetry() throws Exception {
        // 05:10 IST on 2026-12-05 (after 03:50 departure from BPQ)
        RailRadarClient client = clientWithFixedIstClock("2026-12-04T23:40:00Z");

        String json = """
            {
              "startDate": "2026-12-05",
              "data": {
                "trainNumber": "17035",
                "trainName": "Balharshah - Kazipet Express",
                "runStatus": "running",
                "delayMinutes": 12,
                "currentLocation": {
                  "stationCode": "SKZR",
                  "stationName": "Sirpur Kaghaznagar",
                  "status": "departed",
                  "speed": 84.5
                },
                "nextHalt": {
                  "stationCode": "RECH",
                  "stationName": "Rechni Road"
                },
                "route": [
                  {
                    "sequence": 1,
                    "stationCode": "BPQ",
                    "stationName": "Balharshah",
                    "isHalt": true,
                    "scheduledDeparture": "03:50",
                    "actualDeparture": "03:52",
                    "status": "departed",
                    "speedToNextStationKmph": 64.7
                  },
                  {
                    "sequence": 2,
                    "stationCode": "SKZR",
                    "stationName": "Sirpur Kaghaznagar",
                    "isHalt": true,
                    "scheduledArrival": "04:45",
                    "actualArrival": "04:55",
                    "actualDeparture": "04:57",
                    "status": "departed",
                    "delayMinutes": 12,
                    "speedToNextStationKmph": 80.6
                  },
                  {
                    "sequence": 3,
                    "stationCode": "RECH",
                    "stationName": "Rechni Road",
                    "isHalt": true,
                    "scheduledArrival": "05:07",
                    "expectedArrival": "05:19",
                    "status": "upcoming",
                    "delayMinutes": 12
                  }
                ]
              }
            }
            """;

        JsonNode root = mapper.readTree(json);
        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17035", root);

        assertNotNull(parsed);
        assertEquals("running", parsed.runStatus());
        assertEquals(84.5, parsed.speed());
        assertEquals("SKZR", parsed.currentStationCode());
    }

    @Test
    void shortOriginatedTrainUsesNewActiveOriginAndZeroSpeedBeforeStart() throws Exception {
        // 00:49 IST on 2026-12-05; first stop BPQ is cancelled, train starts at SKZR at 04:45 IST
        RailRadarClient client = clientWithFixedIstClock("2026-12-04T19:19:00Z");

        String json = """
            {
              "startDate": "2026-12-05",
              "data": {
                "trainNumber": "17035",
                "trainName": "Balharshah - Kazipet Express",
                "runStatus": "partially-cancelled",
                "skippedStations": ["BPQ"],
                "delayMinutes": 0,
                "currentLocation": {
                  "stationCode": "BPQ",
                  "stationName": "Balharshah",
                  "status": "cancelled"
                },
                "route": [
                  {
                    "sequence": 1,
                    "stationCode": "BPQ",
                    "stationName": "Balharshah",
                    "isHalt": true,
                    "isCancelled": true,
                    "scheduledDeparture": "03:50",
                    "status": "cancelled",
                    "speedToNextStationKmph": 64.7
                  },
                  {
                    "sequence": 2,
                    "stationCode": "SKZR",
                    "stationName": "Sirpur Kaghaznagar",
                    "isHalt": true,
                    "scheduledDeparture": "04:45",
                    "expectedDeparture": "04:45",
                    "status": "at-station",
                    "speedToNextStationKmph": 80.6
                  },
                  {
                    "sequence": 3,
                    "stationCode": "KZJ",
                    "stationName": "Kazipet Jn",
                    "isHalt": true,
                    "scheduledArrival": "07:00",
                    "status": "upcoming"
                  }
                ]
              }
            }
            """;

        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17035", mapper.readTree(json));

        assertNotNull(parsed);
        assertFalse(Boolean.TRUE.equals(parsed.isCancelled()));
        assertEquals("not-started", parsed.runStatus());
        assertEquals(0.0, parsed.speed());
        assertEquals("SKZR", parsed.currentStationCode());
        assertEquals("Yet to start from Sirpur Kaghaznagar (SKZR)", parsed.lastLocationInfo());
    }

    @Test
    void shortTerminatedTrainMarksReachedAtLastActiveNonCancelledStop() throws Exception {
        RailRadarClient client = clientWithFixedIstClock("2026-12-04T23:55:00Z");

        String json = """
            {
              "startDate": "2026-12-05",
              "data": {
                "trainNumber": "17035",
                "trainName": "Balharshah - Kazipet Express",
                "runStatus": "partially-cancelled",
                "skippedStations": ["KZJ"],
                "delayMinutes": 5,
                "currentLocation": {
                  "stationCode": "MCI",
                  "stationName": "Mancherial",
                  "status": "arrived",
                  "speed": 0
                },
                "route": [
                  {
                    "sequence": 1,
                    "stationCode": "BPQ",
                    "stationName": "Balharshah",
                    "isHalt": true,
                    "scheduledDeparture": "03:50",
                    "actualDeparture": "03:50",
                    "status": "departed"
                  },
                  {
                    "sequence": 2,
                    "stationCode": "MCI",
                    "stationName": "Mancherial",
                    "isHalt": true,
                    "scheduledArrival": "05:15",
                    "actualArrival": "05:20",
                    "status": "arrived"
                  },
                  {
                    "sequence": 3,
                    "stationCode": "KZJ",
                    "stationName": "Kazipet Jn",
                    "isHalt": true,
                    "isCancelled": true,
                    "status": "cancelled"
                  }
                ]
              }
            }
            """;

        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17035", mapper.readTree(json));

        assertNotNull(parsed);
        assertFalse(Boolean.TRUE.equals(parsed.isCancelled()));
        assertEquals("reached", parsed.runStatus());
        assertEquals("-", parsed.nextStationCode());
        assertTrue(parsed.nextStationName().contains("Mancherial"));
        assertTrue(parsed.lastLocationInfo().contains("Short-Terminated"));
    }

    @Test
    void inStationTrainWithStaleDepartureIsHeldAtStationNotDeparted() throws Exception {
        // Reproduces 17405 Krishna Express at Kazipet Jn (KZJ) with 0 km/h while RailRadar reports at-station
        RailRadarClient client = clientWithFixedIstClock("2026-12-24T16:36:00Z"); // 22:06 IST

        String json = """
            {
              "startDate": "2026-12-24",
              "data": {
                "trainNumber": "17405",
                "trainName": "Krishna Express",
                "runStatus": "running",
                "delayMinutes": 289,
                "currentLocation": {
                  "stationCode": "KZJ",
                  "stationName": "Kazipet Jn",
                  "status": "at-station",
                  "speed": 0
                },
                "nextHalt": {
                  "stationCode": "GNP",
                  "stationName": "Ghanpur"
                },
                "route": [
                  {
                    "sequence": 10,
                    "stationCode": "WL",
                    "stationName": "Warangal",
                    "isHalt": true,
                    "scheduledArrival": "16:54",
                    "actualArrival": "21:40",
                    "actualDeparture": "21:45",
                    "status": "departed"
                  },
                  {
                    "sequence": 11,
                    "stationCode": "KZJ",
                    "stationName": "Kazipet Jn",
                    "isHalt": true,
                    "scheduledArrival": "17:14",
                    "scheduledDeparture": "17:15",
                    "actualArrival": "21:59",
                    "actualDeparture": "22:03",
                    "status": "departed",
                    "delayMinutes": 289
                  },
                  {
                    "sequence": 12,
                    "stationCode": "GNP",
                    "stationName": "Ghanpur",
                    "isHalt": true,
                    "scheduledArrival": "17:44",
                    "expectedArrival": "22:24",
                    "status": "upcoming"
                  }
                ]
              }
            }
            """;

        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17405", mapper.readTree(json));

        assertNotNull(parsed);
        var kzj = parsed.stations().get(1);
        assertEquals("KZJ", kzj.station().code());
        assertEquals("at-station", kzj.status());
        assertEquals("21:59", kzj.actualArrival());
        assertNull(kzj.actualDeparture(), "Premature actualDeparture must be cleared while currentLocation is at-station");
        assertEquals("22:03", kzj.expectedDeparture());
    }

    @Test
    void estimatedProvenanceDepartureIsTreatedAsExpectedNotActual() throws Exception {
        RailRadarClient client = clientWithFixedIstClock("2026-12-24T16:36:00Z");

        String json = """
            {
              "startDate": "2026-12-24",
              "data": {
                "trainNumber": "17405",
                "trainName": "Krishna Express",
                "runStatus": "running",
                "delayMinutes": 289,
                "currentLocation": {
                  "stationCode": "KZJ",
                  "stationName": "Kazipet Jn",
                  "status": "running",
                  "speed": 0
                },
                "route": [
                  {
                    "sequence": 11,
                    "stationCode": "KZJ",
                    "stationName": "Kazipet Jn",
                    "isHalt": true,
                    "scheduledArrival": "17:14",
                    "actualArrival": "21:59",
                    "actualDeparture": "22:03",
                    "provenance": "estimated",
                    "status": "departed"
                  }
                ]
              }
            }
            """;

        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("17405", mapper.readTree(json));
        var kzj = parsed.stations().get(0);
        assertNull(kzj.actualDeparture(), "Estimated provenance must never be promoted to confirmed actualDeparture");
        assertEquals("22:03", kzj.expectedDeparture());
    }

    @Test
    void departedStatusFormatsNaturalHeadlineWithoutDepartedAtBug() throws Exception {
        RailRadarClient client = clientWithFixedIstClock("2026-12-25T20:34:00Z"); // 02:04 IST
        String json = """
            {
              "startDate": "2026-12-25",
              "data": {
                "trainNumber": "22075",
                "trainName": "Charlapalli - Gorakhpur Amrit Bharat Express",
                "runStatus": "running",
                "delayMinutes": 132,
                "currentLocation": {
                  "stationCode": "KZJ",
                  "stationName": "Kazipet Jn",
                  "status": "departed",
                  "speed": 0
                },
                "route": [
                  {
                    "sequence": 16,
                    "stationCode": "KZJ",
                    "stationName": "Kazipet Jn",
                    "isHalt": true,
                    "scheduledArrival": "2026-12-25T23:28:00+05:30",
                    "actualArrival": "2026-12-26T01:40:16+05:30",
                    "scheduledDeparture": "2026-12-25T23:30:00+05:30",
                    "status": "departed"
                  },
                  {
                    "sequence": 17,
                    "stationCode": "HSP",
                    "stationName": "Hasanparti Road",
                    "isHalt": false,
                    "status": "upcoming"
                  }
                ]
              }
            }
            """;

        RailRadarTrainLiveStatus parsed = client.parseLiveStatusForTest("22075", mapper.readTree(json));
        assertEquals("Departed from Kazipet Jn", parsed.lastLocationInfo());
    }
}
