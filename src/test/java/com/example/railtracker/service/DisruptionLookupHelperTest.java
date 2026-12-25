package com.example.railtracker.service;

import com.example.railtracker.dto.TrainExceptionDTO;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DisruptionLookupHelperTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private TrainExceptionDTO exception(String num, String startDate, String primaryType, String message) {
        return new TrainExceptionDTO(
                num, "Test Express " + num, "SUPERFAST", startDate,
                "SC", "Secunderabad", "NDLS", "New Delhi",
                primaryType, primaryType, message, List.of(), null
        );
    }

    @Test
    void activeIndexLoadsOnceAndResolvesBatchInMemory() {
        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        String today = LocalDate.now(IST).toString();
        String yesterday = LocalDate.now(IST).minusDays(1).toString();

        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                exception("12724", yesterday, "CANCELLED", "Cancelled due to NI work at BZA"),
                exception("17034", today, "PARTIALLY_CANCELLED", "Short terminated at Kazipet"),
                exception("12760", today, "DIVERTED", "Diverted via SC-KZJ"),
                exception("17201", today, "RESCHEDULED", "Rescheduled by 2 hours")
        ));

        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);
        Map<String, List<TrainExceptionDTO>> idx1 = helper.loadActiveIndex();
        Map<String, List<TrainExceptionDTO>> idx2 = helper.loadActiveIndex();

        // Batch read happens only once within 60s TTL (zero N+1 queries regardless of train count)
        verify(disruptionService, times(1)).getExceptions("ALL", null, false);
        assertSame(idx1, idx2);

        // Multi-day train originating yesterday at dayOffset=2 matches cleanly
        String computedYesterday = DisruptionLookupHelper.computeOriginDate(today, 2);
        var multiDayDis = helper.resolve(idx1, "12724", computedYesterday, true);
        assertNotNull(multiDayDis);
        assertEquals("CANCELLED", multiDayDis.status());
        assertTrue(multiDayDis.message().contains("NI work"));

        var partialDis = helper.resolve(idx1, "17034", today, true);
        assertNotNull(partialDis);
        assertEquals("PARTIALLY_CANCELLED", partialDis.status());

        var divertedDis = helper.resolve(idx1, "12760", today, true);
        assertNotNull(divertedDis);
        assertEquals("DIVERTED", divertedDis.status());

        var reschedDis = helper.resolve(idx1, "17201", today, true);
        assertNotNull(reschedDis);
        assertEquals("RESCHEDULED", reschedDis.status());

        assertNull(helper.resolve(idx1, "99999", today, true));
    }

    @Test
    void futureDateDoesNotFalselyMatchTodayOriginCancellation() {
        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        String today = LocalDate.now(IST).toString();
        String tomorrow = LocalDate.now(IST).plusDays(1).toString();

        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                exception("12724", today, "CANCELLED", "Cancelled only for today's run")
        ));
        when(disruptionService.getExceptions("ALL", tomorrow, false)).thenReturn(List.of());

        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);
        Map<String, List<TrainExceptionDTO>> tomorrowIdx = helper.loadIndexForTravelDate(tomorrow);

        // Same train originating tomorrow is NOT cancelled
        assertNull(helper.resolve(tomorrowIdx, "12724", tomorrow, false));

        // Same train originating TODAY (arrivalDay=2, passing station tomorrow) IS matched
        String originToday = DisruptionLookupHelper.computeOriginDate(tomorrow, 2);
        var activeOriginToday = helper.resolve(tomorrowIdx, "12724", originToday, false);
        assertNotNull(activeOriginToday);
        assertEquals("CANCELLED", activeOriginToday.status());
    }

    @Test
    void parsesRescheduledOffsetsAcrossFormatsAndTargetTimes() {
        assertEquals(120, DisruptionLookupHelper.parseRescheduledDelayMinutes("Rescheduled by 2 hrs", null));
        assertEquals(135, DisruptionLookupHelper.parseRescheduledDelayMinutes("Rescheduled by 2 hrs 15 mins", null));
        assertEquals(150, DisruptionLookupHelper.parseRescheduledDelayMinutes("Rescheduled by 02:30 hrs", null));
        assertEquals(45, DisruptionLookupHelper.parseRescheduledDelayMinutes("Rescheduled by 45 mins", null));
        assertEquals(120, DisruptionLookupHelper.parseRescheduledDelayMinutes(
                "Train rescheduled to 15:00", java.time.LocalTime.of(13, 0)));
    }

    @Test
    void timetableResolverPreservesExactUpcomingStartDateAndIgnoresStalePastDisruption() {
        TrainDisruptionService disruptionService = Mockito.mock(TrainDisruptionService.class);
        String today = LocalDate.now(IST).toString();
        String yesterday = LocalDate.now(IST).minusDays(1).toString();
        String tomorrow = LocalDate.now(IST).plusDays(1).toString();

        when(disruptionService.getExceptions("ALL", null, false)).thenReturn(List.of(
                exception("17035", tomorrow, "CANCELLED", "Train is Cancelled"),
                exception("12724", yesterday, "CANCELLED", "Old yesterday cancel")
        ));

        DisruptionLookupHelper helper = new DisruptionLookupHelper(disruptionService);
        Map<String, List<TrainExceptionDTO>> idx = helper.loadActiveIndex();

        // 17035 at MCI has arrivalDay=2 -> today's expectedOrigin is yesterday (not cancelled).
        // Timetable resolver surfaces tomorrow's cancellation with startDate=tomorrow so the UI
        // flags strictly the 27 Dec (day+1) arrival rather than the running overnight rake.
        var dis17035 = helper.resolveForStationTimetable(idx, "17035", yesterday, today);
        assertNotNull(dis17035);
        assertEquals("CANCELLED", dis17035.status());
        assertEquals(tomorrow, dis17035.startDate());

        // Strict resolve with allowTodayFallback=false returns null for yesterday's/today's origin
        assertNull(helper.resolve(idx, "17035", yesterday, false));
        assertNull(helper.resolve(idx, "17035", today, false));

        // If a train only had a stale past disruption that doesn't match expectedOrigin, skip it
        assertNull(helper.resolveForStationTimetable(idx, "12724", today, today));
    }
}
