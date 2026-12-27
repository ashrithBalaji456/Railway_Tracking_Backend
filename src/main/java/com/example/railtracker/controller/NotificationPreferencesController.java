package com.example.railtracker.controller;

import com.example.railtracker.dto.NotificationPreferencesRequest;
import com.example.railtracker.dto.NotificationPreferencesResponse;
import com.example.railtracker.entity.TravelReminder;
import com.example.railtracker.entity.User;
import com.example.railtracker.entity.UserNotificationPreferences;
import com.example.railtracker.repository.TravelReminderRepository;
import com.example.railtracker.repository.UserNotificationPreferencesRepository;
import com.example.railtracker.repository.UserRepository;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationPreferencesController {

    private static final Logger log = LoggerFactory.getLogger(NotificationPreferencesController.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private final UserNotificationPreferencesRepository preferencesRepository;
    private final TravelReminderRepository travelReminderRepository;

    @Autowired(required = false)
    private UserRepository userRepository;

    public NotificationPreferencesController(
            UserNotificationPreferencesRepository preferencesRepository,
            TravelReminderRepository travelReminderRepository) {
        this.preferencesRepository = preferencesRepository;
        this.travelReminderRepository = travelReminderRepository;
    }

    /**
     * Enforces account isolation while preserving guest functionality:
     * - Signed-in users can ONLY access/modify their own account email (403 on mismatch).
     * - Unauthenticated guests CANNOT read/overwrite an email owned by a registered user account (403).
     * Returns Optional.empty() when forbidden; otherwise returns the normalized authorized email (or null if none).
     */
    private Optional<String> resolveAuthorizedEmail(String suppliedEmail, Principal principal) {
        String cleanSupplied = (suppliedEmail != null && !suppliedEmail.isBlank())
                ? suppliedEmail.trim().toLowerCase()
                : null;
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            String accountEmail = null;
            if (userRepository != null) {
                accountEmail = userRepository.findByUsername(principal.getName())
                        .map(User::getEmail)
                        .map(e -> e != null ? e.trim().toLowerCase() : null)
                        .orElse(null);
            }
            if (accountEmail == null) {
                accountEmail = principal.getName().trim().toLowerCase();
            }
            if (cleanSupplied != null && !cleanSupplied.equalsIgnoreCase(accountEmail)) {
                return Optional.empty();
            }
            return Optional.of(accountEmail);
        }
        // Guest caller: block access to any email registered to a real user account
        if (cleanSupplied != null && userRepository != null && userRepository.findByEmailIgnoreCase(cleanSupplied).isPresent()) {
            return Optional.empty();
        }
        return Optional.ofNullable(cleanSupplied);
    }

    @GetMapping("/preferences")
    public ResponseEntity<NotificationPreferencesResponse> getPreferences(
            @RequestParam(required = false) String email,
            Principal principal) {
        if ((email == null || email.isBlank()) && principal == null) {
            return ResponseEntity.ok(new NotificationPreferencesResponse(
                    null, "", null, "", true, 15, true, true, LocalDateTime.now(IST_ZONE)
            ));
        }
        Optional<String> authEmail = resolveAuthorizedEmail(email, principal);
        if (authEmail.isEmpty()) {
            return ResponseEntity.status(403).build();
        }
        String effectiveEmail = authEmail.get();

        Optional<UserNotificationPreferences> existing = preferencesRepository.findByEmailIgnoreCase(effectiveEmail);
        if (existing.isPresent()) {
            UserNotificationPreferences p = existing.get();
            return ResponseEntity.ok(toResponse(p));
        }

        // Return default settings for new email
        return ResponseEntity.ok(new NotificationPreferencesResponse(
                null,
                effectiveEmail,
                principal != null ? principal.getName() : null,
                "",
                true,
                15,
                true,
                true,
                LocalDateTime.now(IST_ZONE)
        ));
    }

    @PutMapping("/preferences")
    public ResponseEntity<NotificationPreferencesResponse> updatePreferences(
            @Valid @RequestBody NotificationPreferencesRequest req,
            Principal principal) {
        if ((req.email() == null || req.email().isBlank()) && principal == null) {
            return ResponseEntity.badRequest().build();
        }
        Optional<String> authEmail = resolveAuthorizedEmail(req.email(), principal);
        if (authEmail.isEmpty()) {
            return ResponseEntity.status(403).build();
        }
        String effectiveEmail = authEmail.get();

        UserNotificationPreferences prefs = preferencesRepository.findByEmailIgnoreCase(effectiveEmail)
                .orElseGet(() -> {
                    UserNotificationPreferences np = new UserNotificationPreferences();
                    np.setEmail(effectiveEmail);
                    return np;
                });

        if (req.username() != null && !req.username().isBlank()) {
            prefs.setUsername(req.username().trim());
        } else if (principal != null && prefs.getUsername() == null) {
            prefs.setUsername(principal.getName());
        }

        if (req.whatsappPhone() != null) {
            prefs.setWhatsappPhone(req.whatsappPhone().trim());
        }
        if (req.weeklyDigestEnabled() != null) {
            prefs.setWeeklyDigestEnabled(req.weeklyDigestEnabled());
        }
        if (req.delayAlertThresholdMinutes() != null) {
            prefs.setDelayAlertThresholdMinutes(req.delayAlertThresholdMinutes());
        }
        if (req.travelReminderEnabled() != null) {
            prefs.setTravelReminderEnabled(req.travelReminderEnabled());
        }
        if (req.stationWakeUpAlarmEnabled() != null) {
            prefs.setStationWakeUpAlarmEnabled(req.stationWakeUpAlarmEnabled());
        }

        UserNotificationPreferences saved = preferencesRepository.save(prefs);
        log.info("Saved notification preferences for email={}", saved.getEmail());
        return ResponseEntity.ok(toResponse(saved));
    }

    @GetMapping("/active-reminders")
    public ResponseEntity<List<TravelReminder>> getActiveReminders(
            @RequestParam(required = false) String email,
            Principal principal) {
        if ((email == null || email.isBlank()) && principal == null) {
            return ResponseEntity.ok(Collections.emptyList());
        }
        Optional<String> authEmail = resolveAuthorizedEmail(email, principal);
        if (authEmail.isEmpty()) {
            return ResponseEntity.status(403).build();
        }
        String effectiveEmail = authEmail.get();

        List<TravelReminder> list = travelReminderRepository.findByEmailOrderByTravelDateDesc(effectiveEmail);
        return ResponseEntity.ok(list);
    }

    @DeleteMapping("/reminders/{id}")
    public ResponseEntity<Map<String, Object>> cancelReminder(
            @PathVariable Long id,
            @RequestParam(required = false) String email,
            Principal principal) {
        Optional<TravelReminder> reminderOpt = travelReminderRepository.findById(id);
        if (reminderOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        TravelReminder reminder = reminderOpt.get();
        String suppliedEmail = (email != null && !email.isBlank()) ? email.trim() : null;
        String principalName = (principal != null && principal.getName() != null && !principal.getName().isBlank())
                ? principal.getName().trim() : null;

        boolean matchesEmail = suppliedEmail != null && reminder.getEmail() != null
                && reminder.getEmail().equalsIgnoreCase(suppliedEmail);
        boolean matchesPrincipal = principalName != null && (
                (reminder.getUsername() != null && reminder.getUsername().equalsIgnoreCase(principalName))
                        || (reminder.getEmail() != null && reminder.getEmail().equalsIgnoreCase(principalName))
        );

        if (!matchesEmail && !matchesPrincipal) {
            return ResponseEntity.status(403).body(Map.of("success", false, "message", "Unauthorized to cancel this reminder"));
        }

        travelReminderRepository.delete(reminder);
        log.info("Cancelled travel reminder id={} for pnr={}", id, reminder.getPnr());
        return ResponseEntity.ok(Map.of("success", true, "message", "Reminder cancelled successfully"));
    }

    private NotificationPreferencesResponse toResponse(UserNotificationPreferences p) {
        return new NotificationPreferencesResponse(
                p.getId(),
                p.getEmail(),
                p.getUsername(),
                p.getWhatsappPhone() != null ? p.getWhatsappPhone() : "",
                p.getWeeklyDigestEnabled(),
                p.getDelayAlertThresholdMinutes(),
                p.getTravelReminderEnabled(),
                p.getStationWakeUpAlarmEnabled(),
                p.getUpdatedAt()
        );
    }
}

