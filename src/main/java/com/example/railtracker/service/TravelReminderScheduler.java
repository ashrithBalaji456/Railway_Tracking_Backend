package com.example.railtracker.service;

import com.example.railtracker.client.RailwayDataProvider;
import com.example.railtracker.dto.TrainLiveStatusDto;
import com.example.railtracker.dto.TravelReminderRequest;
import com.example.railtracker.entity.TravelReminder;
import com.example.railtracker.repository.TravelReminderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
public class TravelReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(TravelReminderScheduler.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private final TravelReminderRepository reminderRepository;
    private final RailwayDataProvider railwayDataProvider;
    private final BrevoEmailService brevoEmailService;
    private final TrainService trainService;

    public TravelReminderScheduler(
            TravelReminderRepository reminderRepository,
            RailwayDataProvider railwayDataProvider,
            BrevoEmailService brevoEmailService) {
        this(reminderRepository, railwayDataProvider, brevoEmailService, null);
    }

    @Autowired
    public TravelReminderScheduler(
            TravelReminderRepository reminderRepository,
            RailwayDataProvider railwayDataProvider,
            BrevoEmailService brevoEmailService,
            @Autowired(required = false) TrainService trainService) {
        this.reminderRepository = reminderRepository;
        this.railwayDataProvider = railwayDataProvider;
        this.brevoEmailService = brevoEmailService;
        this.trainService = trainService;
    }

    /**
     * Runs daily at 06:00 AM IST to notify passengers traveling today.
     */
    @Scheduled(cron = "${app.reminder.cron:0 0 6 * * *}", zone = "Asia/Kolkata")
    public void dispatchMorningTravelReminders() {
        LocalDate today = LocalDate.now(IST_ZONE);
        List<TravelReminder> todaysReminders = reminderRepository.findByTravelDateAndReminderSentFalse(today);

        if (todaysReminders.isEmpty()) {
            return;
        }

        log.info("[TravelReminderScheduler] Found {} travel reminders scheduled for today ({})",
                todaysReminders.size(), today);

        Map<String, Optional<TrainLiveStatusDto>> perRunCache = new HashMap<>();
        for (TravelReminder reminder : todaysReminders) {
            try {
                String jDate = reminder.getTravelDate() != null ? reminder.getTravelDate().toString() : null;
                Optional<TrainLiveStatusDto> liveStatusOpt = fetchLiveStatusCached(reminder.getTrainNumber(), jDate, perRunCache);
                sendDepartureReminder(reminder, liveStatusOpt);
            } catch (Exception e) {
                log.warn("[TravelReminderScheduler] Failed dispatching reminder for PNR {}: {}",
                        reminder.getPnr(), e.getMessage());
            }
        }
    }

    /**
     * Periodic dynamic check (every 15 minutes) to evaluate dynamic departure
     * wake-up alarms
     * based on: (Scheduled Departure + Live Delay) - Advance Warning Minutes.
     */
    @Scheduled(cron = "${app.reminder.dynamic-cron:0 */15 * * * *}", zone = "Asia/Kolkata")
    public void dispatchDynamicDepartureAlarms() {
        LocalDate today = LocalDate.now(IST_ZONE);
        List<TravelReminder> candidateReminders = new ArrayList<>();
        candidateReminders.addAll(reminderRepository.findByTravelDateAndReminderSentFalse(today));
        // Include early-morning next-day departures (00:00–04:59 AM) whose wake-up falls tonight
        for (TravelReminder nextDay : reminderRepository.findByTravelDateAndReminderSentFalse(today.plusDays(1))) {
            LocalTime t = parseTimeSafe(nextDay.getDepartureTime());
            if (t != null && t.isBefore(LocalTime.of(5, 0))) {
                candidateReminders.add(nextDay);
            }
        }

        if (candidateReminders.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now(IST_ZONE);
        Map<String, Optional<TrainLiveStatusDto>> perRunCache = new HashMap<>();

        for (TravelReminder reminder : candidateReminders) {
            try {
                evaluateAndTriggerDynamicAlarm(reminder, now, perRunCache);
            } catch (Exception e) {
                log.warn("[TravelReminderScheduler] Dynamic check error for PNR {}: {}",
                        reminder.getPnr(), e.getMessage());
            }
        }
    }

    private Optional<TrainLiveStatusDto> fetchLiveStatusCached(
            String trainNumber,
            String journeyDate,
            Map<String, Optional<TrainLiveStatusDto>> perRunCache) {
        String key = trainNumber != null ? trainNumber.trim() : "";
        if (key.isEmpty()) {
            return Optional.empty();
        }
        String cacheKey = key + "_" + (journeyDate != null && !journeyDate.isBlank() ? journeyDate.trim() : "current");
        if (perRunCache != null && perRunCache.containsKey(cacheKey)) {
            return perRunCache.get(cacheKey);
        }
        Optional<TrainLiveStatusDto> resolved = Optional.empty();
        try {
            TrainLiveStatusDto dto = trainService != null
                    ? (journeyDate != null && !journeyDate.isBlank()
                            ? trainService.getTrainLiveStatus(key, journeyDate)
                            : trainService.getTrainLiveStatus(key))
                    : railwayDataProvider.getTrainLiveStatus(key);
            resolved = Optional.ofNullable(dto);
        } catch (Exception e) {
            log.debug("[TravelReminderScheduler] Live status fetch failed for {} ({}): {}", key, journeyDate, e.getMessage());
        }
        if (perRunCache != null) {
            perRunCache.put(cacheKey, resolved);
        }
        return resolved;
    }

    private void evaluateAndTriggerDynamicAlarm(
            TravelReminder reminder,
            LocalDateTime now,
            Map<String, Optional<TrainLiveStatusDto>> perRunCache) {
        if (reminder.getDepartureTime() == null || reminder.getDepartureTime().isBlank()) {
            // No explicit departure time configured; will be handled by the 06:00 AM job
            return;
        }

        LocalTime parsedTime = parseTimeSafe(reminder.getDepartureTime());
        if (parsedTime == null) {
            return;
        }

        LocalDateTime scheduledDeparture = reminder.getTravelDate().atTime(parsedTime);
        int advanceMinutes = reminder.getAdvanceMinutes() != null ? reminder.getAdvanceMinutes() : 150;

        // Pre-filter BEFORE calling live API: alert target is (scheduled + delay - advance) >= (scheduled - advance).
        // Skip trains far in the future or long past scheduled departure.
        LocalDateTime earliestPossiblePoll = scheduledDeparture.minusMinutes(advanceMinutes + 5L);
        if (now.isBefore(earliestPossiblePoll) || now.isAfter(scheduledDeparture.plusHours(6))) {
            return;
        }

        // Fetch live train delay once per train/date per run (backed by 2-min train:live cache)
        String jDate = reminder.getTravelDate() != null ? reminder.getTravelDate().toString() : null;
        Optional<TrainLiveStatusDto> liveStatusOpt = fetchLiveStatusCached(reminder.getTrainNumber(), jDate, perRunCache);
        int delayMinutes = 0;
        if (liveStatusOpt.isPresent()) {
            TrainLiveStatusDto liveStatus = liveStatusOpt.get();
            String statusUpper = ((liveStatus.runStatus() != null ? liveStatus.runStatus() : "")
                    + " " + (liveStatus.lastLocationInfo() != null ? liveStatus.lastLocationInfo() : "")).toUpperCase(Locale.ROOT);
            if (statusUpper.contains("CANCELLED") && !statusUpper.contains("PARTIAL")) {
                return;
            }
            if (statusUpper.contains("COMPLETED") || statusUpper.contains("ARRIVED AT DESTINATION")
                    || statusUpper.contains("REACHED DESTINATION")) {
                return;
            }
            if (liveStatus.delayMinutes() != null) {
                delayMinutes = Math.max(0, liveStatus.delayMinutes());
                String extractedPlatform = extractPlatformForStation(liveStatus, reminder.getBoardingStation());
                if (extractedPlatform != null && !extractedPlatform.isBlank()
                        && !Objects.equals(extractedPlatform, reminder.getPlatform())) {
                    reminder.setPlatform(extractedPlatform);
                    reminderRepository.save(reminder);
                }
            }
        }

        LocalDateTime expectedDeparture = scheduledDeparture.plusMinutes(delayMinutes);
        if (now.isAfter(expectedDeparture.plusMinutes(60))) {
            return;
        }
        LocalDateTime alertTargetTime = expectedDeparture.minusMinutes(advanceMinutes);

        // Trigger if current time has reached or passed alertTargetTime (with a 5-min lead buffer)
        boolean triggerNow = (now.isEqual(alertTargetTime) || now.isAfter(alertTargetTime.minusMinutes(5)))
                && now.isBefore(expectedDeparture);
        if (triggerNow) {
            sendDepartureReminder(reminder, liveStatusOpt);
        }
    }

    private void sendDepartureReminder(TravelReminder reminder, Optional<TrainLiveStatusDto> preloadedLiveStatusOpt) {
        String liveLocation = "Live tracking available on RailTrack";
        Integer delay = 0;
        String platform = reminder.getPlatform() != null ? reminder.getPlatform() : "TBA";

        Optional<TrainLiveStatusDto> liveStatusOpt = preloadedLiveStatusOpt != null
                ? preloadedLiveStatusOpt
                : fetchLiveStatusCached(reminder.getTrainNumber(),
                        reminder.getTravelDate() != null ? reminder.getTravelDate().toString() : null, null);
        if (liveStatusOpt.isPresent()) {
            TrainLiveStatusDto liveStatus = liveStatusOpt.get();
            delay = liveStatus.delayMinutes() != null ? liveStatus.delayMinutes() : 0;
            String extractedPlatform = extractPlatformForStation(liveStatus, reminder.getBoardingStation());
            if (extractedPlatform != null && !extractedPlatform.isBlank()) {
                platform = extractedPlatform;
                reminder.setPlatform(platform);
            }
            if (liveStatus.currentStationName() != null) {
                liveLocation = "Currently at " + liveStatus.currentStationName();
            } else if (liveStatus.lastLocationInfo() != null) {
                liveLocation = liveStatus.lastLocationInfo();
            }
        }

        String scheduledTime = reminder.getDepartureTime() != null ? reminder.getDepartureTime() : "Morning";
        String expectedTime = scheduledTime;

        LocalTime parsed = parseTimeSafe(reminder.getDepartureTime());
        if (parsed != null && delay > 0) {
            expectedTime = parsed.plusMinutes(delay).format(DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH));
        }

        boolean sent;
        if (reminder.getBoardingStation() != null && !reminder.getBoardingStation().isBlank()) {
            sent = brevoEmailService.sendDepartureWakeUpEmail(
                    reminder.getEmail(),
                    reminder.getUsername(),
                    reminder.getPnr(),
                    reminder.getTrainNumber(),
                    reminder.getTrainName(),
                    reminder.getTravelDate(),
                    reminder.getBoardingStation(),
                    platform,
                    scheduledTime,
                    expectedTime,
                    delay,
                    reminder.getAdvanceMinutes() != null ? reminder.getAdvanceMinutes() : 150);
        } else {
            sent = brevoEmailService.sendTravelDayReminderEmail(
                    reminder.getEmail(),
                    reminder.getUsername(),
                    reminder.getPnr(),
                    reminder.getTrainNumber(),
                    reminder.getTrainName(),
                    reminder.getTravelDate(),
                    liveLocation,
                    delay);
        }

        if (sent) {
            reminder.setReminderSent(true);
            reminderRepository.save(reminder);
            log.info("[TravelReminderScheduler] Dispatched departure wake-up reminder for PNR {} to {}",
                    reminder.getPnr(), reminder.getEmail());
        }
    }

    /**
     * Dispatches an instant test reminder for preview.
     */
    public boolean sendTestReminder(TravelReminderRequest request) {
        String liveLocation = "En Route (Live tracking active)";
        Integer delay = 0;
        String platform = "3";

        Optional<TrainLiveStatusDto> liveStatusOpt = fetchLiveStatusCached(
                request.trainNumber(),
                request.travelDate() != null ? request.travelDate().toString() : null,
                null);
        if (liveStatusOpt.isPresent()) {
            TrainLiveStatusDto liveStatus = liveStatusOpt.get();
            delay = liveStatus.delayMinutes() != null ? liveStatus.delayMinutes() : 0;
            String extractedPlatform = extractPlatformForStation(liveStatus, request.boardingStation());
            if (extractedPlatform != null && !extractedPlatform.isBlank()) {
                platform = extractedPlatform;
            }
            if (liveStatus.currentStationName() != null) {
                liveLocation = "Near " + liveStatus.currentStationName();
            }
        }

        String boardingStation = request.boardingStation() != null && !request.boardingStation().isBlank()
                ? request.boardingStation().trim()
                : "New Delhi (NDLS)";
        String scheduledTime = request.departureTime() != null && !request.departureTime().isBlank()
                ? request.departureTime().trim()
                : "05:15 AM";
        int advanceMinutes = request.advanceMinutes() != null ? request.advanceMinutes() : 150;

        LocalTime parsed = parseTimeSafe(scheduledTime);
        String expectedTime = scheduledTime;
        if (parsed != null && delay > 0) {
            expectedTime = parsed.plusMinutes(delay).format(DateTimeFormatter.ofPattern("hh:mm a", Locale.ENGLISH));
        } else if (delay > 0) {
            expectedTime = "Delayed by " + delay + " mins";
        }

        return brevoEmailService.sendDepartureWakeUpEmail(
                request.email(),
                request.username() != null ? request.username() : "Passenger",
                request.pnr(),
                request.trainNumber(),
                request.trainName(),
                request.travelDate(),
                boardingStation,
                platform,
                scheduledTime,
                expectedTime,
                delay,
                advanceMinutes);
    }

    private String extractPlatformForStation(TrainLiveStatusDto liveStatus, String boardingStation) {
        if (liveStatus == null) {
            return null;
        }
        if (liveStatus.stations() != null && boardingStation != null && !boardingStation.isBlank()) {
            String query = boardingStation.trim().toUpperCase(Locale.ROOT);
            for (TrainLiveStatusDto.StationStatusDto stop : liveStatus.stations()) {
                if (stop.platform() != null && !stop.platform().isBlank() && !stop.platform().equalsIgnoreCase("null")) {
                    if (stop.stationCode() != null && !stop.stationCode().isBlank()) {
                        String code = stop.stationCode().trim().toUpperCase(Locale.ROOT);
                        Pattern tokenPattern = Pattern.compile("(?<![A-Z0-9])" + Pattern.quote(code) + "(?![A-Z0-9])");
                        if (tokenPattern.matcher(query).find()) {
                            return stop.platform();
                        }
                    }
                    if (stop.stationName() != null && !stop.stationName().isBlank()) {
                        String name = stop.stationName().trim().toUpperCase(Locale.ROOT);
                        if (query.equals(name) || query.contains(name)) {
                            return stop.platform();
                        }
                    }
                }
            }
        }
        return liveStatus.platform();
    }

    private LocalTime parseTimeSafe(String timeStr) {
        if (timeStr == null || timeStr.isBlank())
            return null;
        String clean = timeStr.trim();
        try {
            return LocalTime.parse(clean, DateTimeFormatter.ofPattern("HH:mm"));
        } catch (Exception e1) {
            try {
                return LocalTime.parse(clean.toUpperCase(), new DateTimeFormatterBuilder()
                        .parseCaseInsensitive()
                        .appendPattern("h:mm a")
                        .toFormatter(Locale.ENGLISH));
            } catch (Exception e2) {
                try {
                    return LocalTime.parse(clean.toUpperCase(), new DateTimeFormatterBuilder()
                            .parseCaseInsensitive()
                            .appendPattern("hh:mm a")
                            .toFormatter(Locale.ENGLISH));
                } catch (Exception e3) {
                    return null;
                }
            }
        }
    }
}
