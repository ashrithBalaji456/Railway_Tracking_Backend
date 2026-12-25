package com.example.railtracker.service;

import com.example.railtracker.dto.RouteStationDto;
import com.example.railtracker.dto.TrainCorridorDto.CorridorSegmentDto;
import com.example.railtracker.entity.CorridorTrackSegment;
import com.example.railtracker.repository.CorridorTrackSegmentRepository;
import com.example.railtracker.service.CorridorTrackService.GeoPoint;
import com.example.railtracker.service.CorridorTrackService.RailWay;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

class CorridorTrackServiceTest {

    /** Creates N parallel north-south railway ways spaced 5.5m apart around lon=78.60, lat 17.40..17.50. */
    private static List<RailWay> parallelWays(int count) {
        List<RailWay> ways = new ArrayList<>();
        double lonStep = 5.5 / (111320.0 * Math.cos(Math.toRadians(17.45)));
        for (int i = 0; i < count; i++) {
            double lon = 78.60 + (i - (count - 1) / 2.0) * lonStep;
            // Split track into 2 joined segments at lat=17.45 to verify deduplication!
            ways.add(new RailWay(1000L + i * 2, List.of(new GeoPoint(17.40, lon), new GeoPoint(17.45, lon))));
            ways.add(new RailWay(1001L + i * 2, List.of(new GeoPoint(17.45, lon), new GeoPoint(17.50, lon))));
        }
        return ways;
    }

    @Test
    void countsOneTwoThreeAndFourParallelTracksAccuratelyWithSplitDeduplication() {
        for (int expected = 1; expected <= 4; expected++) {
            List<RailWay> ways = parallelWays(expected);
            int actual = CorridorTrackService.countTracksBetween(ways, 17.40, 78.60, 17.50, 78.60);
            assertEquals(expected, actual, "Expected " + expected + " parallel tracks");
        }
    }

    @Test
    void usesPermanentDbCacheWithoutCallingOverpassAndCanonicalizesDirection() {
        CorridorTrackSegmentRepository repo = mock(CorridorTrackSegmentRepository.class);
        when(repo.findBySegmentKeyIn(anyCollection())).thenReturn(List.of(
                new CorridorTrackSegment("CHZ|GT", "CHZ", "GT", 4, "OSM_OVERPASS", Instant.now())
        ));

        CorridorTrackService svc = spy(new CorridorTrackService(repo));
        List<RouteStationDto> reversedStops = List.of(
                new RouteStationDto("GT", "Ghatkesar", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 2, "STOPPING", true, 17.45, 78.68, 0.0, 60.0),
                new RouteStationDto("CHZ", "Charlapalli", 2, LocalTime.of(10, 15), LocalTime.of(10, 17), 1, 1, 2, "STOPPING", true, 17.43, 78.60, 12.0, 60.0)
        );

        List<CorridorSegmentDto> res = svc.resolveSegments(reversedStops);
        assertEquals(1, res.size());
        assertEquals(4, res.get(0).trackCount());
        assertEquals("OSM", res.get(0).trackSource());
        verify(svc, never()).fetchOverpassRailWays(anyDouble(), anyDouble(), anyDouble(), anyDouble());
    }

    @Test
    void gracefullyFallsBackToAutoTwoTracksWhenOverpassFails() {
        CorridorTrackSegmentRepository repo = mock(CorridorTrackSegmentRepository.class);
        when(repo.findBySegmentKeyIn(anyCollection())).thenReturn(List.of());

        CorridorTrackService svc = new CorridorTrackService(repo) {
            @Override
            protected List<RailWay> fetchOverpassRailWays(double south, double west, double north, double east) {
                return null; // simulate HTTP 429 / 502 / timeout
            }
        };

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("AAA", "Alpha", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 2, "STOPPING", true, 17.40, 78.60, 0.0, 60.0),
                new RouteStationDto("BBB", "Beta", 2, LocalTime.of(10, 15), LocalTime.of(10, 17), 1, 1, 2, "STOPPING", true, 17.50, 78.60, 11.0, 60.0)
        );
        List<CorridorSegmentDto> res = svc.resolveSegments(stops);
        assertEquals(1, res.size());
        assertEquals(2, res.get(0).trackCount());
        assertEquals("AUTO", res.get(0).trackSource());
    }

    @Test
    void wideNonStopCorridorExceedingSpanCapUsesUnionSampleBoxesInsteadOfSkipping() {
        CorridorTrackSegmentRepository repo = mock(CorridorTrackSegmentRepository.class);
        when(repo.findBySegmentKeyIn(anyCollection())).thenReturn(List.of());

        List<Integer> unionBoxCounts = new ArrayList<>();
        CorridorTrackService svc = new CorridorTrackService(repo) {
            @Override
            protected List<RailWay> fetchOverpassRailWays(double south, double west, double north, double east) {
                throw new AssertionError("Should use union sample boxes when span > 1.25 deg");
            }

            @Override
            protected List<RailWay> fetchOverpassRailWaysUnion(List<GeoBBox> boxes) {
                unionBoxCounts.add(boxes.size());
                // Build 3 parallel north-south tracks along the 2.0-degree (~220 km) span
                List<RailWay> ways = new ArrayList<>();
                double lonStep = 5.5 / (111320.0 * Math.cos(Math.toRadians(17.0)));
                for (int i = 0; i < 3; i++) {
                    double lon = 78.60 + (i - 1) * lonStep;
                    ways.add(new RailWay(2000L + i, List.of(new GeoPoint(16.0, lon), new GeoPoint(18.0, lon))));
                }
                return ways;
            }
        };

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("SRC", "South Hub", 1, LocalTime.of(8, 0), LocalTime.of(8, 5), 1, 1, 2, "STOPPING", true, 16.0, 78.60, 0.0, 80.0),
                new RouteStationDto("DST", "North Hub", 2, LocalTime.of(11, 0), LocalTime.of(11, 5), 1, 1, 2, "STOPPING", true, 18.0, 78.60, 221.0, 80.0)
        );
        List<CorridorSegmentDto> res = svc.resolveSegments(stops);
        assertEquals(List.of(3), unionBoxCounts, "Expected 3 sample cut boxes (35%, 50%, 65%) in 1 union call");
        assertEquals(1, res.size());
        assertEquals(3, res.get(0).trackCount());
        assertEquals("OSM", res.get(0).trackSource());
    }

    @Test
    void scaledCurveSnapCatchesLongCurvedGhatTracksButStaysTightOnShortCityHops() {
        // Place 2 parallel tracks offset ~4.2 km east of lon=78.60
        double offsetLon = 4200.0 / (111320.0 * Math.cos(Math.toRadians(17.5)));
        double lonStep = 5.5 / (111320.0 * Math.cos(Math.toRadians(17.5)));
        List<RailWay> curvedWays = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            double lon = 78.60 + offsetLon + i * lonStep;
            curvedWays.add(new RailWay(3000L + i, List.of(new GeoPoint(17.0, lon), new GeoPoint(18.0, lon))));
        }

        // Long ~55 km hop (0.5 deg lat): snap radius = min(6km, 55km*0.12 = 6.6km) = 6.0 km -> catches 4.2 km curve
        assertEquals(2, CorridorTrackService.countTracksBetween(curvedWays, 17.25, 78.60, 17.75, 78.60));
        // Short ~8.8 km hop (0.08 deg lat): snap radius stays 2.5 km -> does not jump to an unrelated line 4.2 km away
        assertEquals(0, CorridorTrackService.countTracksBetween(curvedWays, 17.46, 78.60, 17.54, 78.60));
    }

    @Test
    void staleCacheRefreshesInPlaceAndKeepsStaleValueWhenOverpassFails() {
        Instant staleTime = Instant.now().minus(java.time.Duration.ofDays(200));
        CorridorTrackSegment staleRow = new CorridorTrackSegment("AAA|BBB", "AAA", "BBB", 2, "OSM_OVERPASS", staleTime);

        CorridorTrackSegmentRepository repo = mock(CorridorTrackSegmentRepository.class);
        when(repo.findBySegmentKeyIn(anyCollection())).thenReturn(List.of(staleRow));

        List<RouteStationDto> stops = List.of(
                new RouteStationDto("AAA", "Alpha", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 2, "STOPPING", true, 17.40, 78.60, 0.0, 60.0),
                new RouteStationDto("BBB", "Beta", 2, LocalTime.of(10, 15), LocalTime.of(10, 17), 1, 1, 2, "STOPPING", true, 17.50, 78.60, 11.0, 60.0)
        );

        // Case 1: Overpass succeeds with 3 tracks -> updates same entity instance in-place
        CorridorTrackService svcSuccess = new CorridorTrackService(repo) {
            @Override
            protected List<RailWay> fetchOverpassRailWays(double south, double west, double north, double east) {
                return parallelWays(3);
            }
        };
        List<CorridorSegmentDto> refreshed = svcSuccess.resolveSegments(stops);
        assertEquals(3, refreshed.get(0).trackCount());
        assertEquals("OSM", refreshed.get(0).trackSource());
        assertEquals(3, staleRow.getTrackCount());
        verify(repo).saveAll(List.of(staleRow));

        // Case 2: Overpass fails for another stale row -> keeps stale DB count (4) instead of regressing to AUTO 2
        CorridorTrackSegment staleRow2 = new CorridorTrackSegment("CCC|DDD", "CCC", "DDD", 4, "OSM_OVERPASS", staleTime);
        CorridorTrackSegmentRepository repo2 = mock(CorridorTrackSegmentRepository.class);
        when(repo2.findBySegmentKeyIn(anyCollection())).thenReturn(List.of(staleRow2));
        CorridorTrackService svcFail = new CorridorTrackService(repo2) {
            @Override
            protected List<RailWay> fetchOverpassRailWays(double south, double west, double north, double east) {
                return null;
            }
        };
        List<RouteStationDto> stops2 = List.of(
                new RouteStationDto("CCC", "Gamma", 1, LocalTime.of(10, 0), LocalTime.of(10, 2), 1, 1, 2, "STOPPING", true, 17.40, 78.60, 0.0, 60.0),
                new RouteStationDto("DDD", "Delta", 2, LocalTime.of(10, 15), LocalTime.of(10, 17), 1, 1, 2, "STOPPING", true, 17.50, 78.60, 11.0, 60.0)
        );
        List<CorridorSegmentDto> kept = svcFail.resolveSegments(stops2);
        assertEquals(4, kept.get(0).trackCount());
        assertEquals("OSM", kept.get(0).trackSource());
    }
}
