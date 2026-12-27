package com.example.railtracker.controller;

import com.example.railtracker.dto.ApiResponse;
import com.example.railtracker.dto.BlogTipDTO;
import com.example.railtracker.dto.NotificationPreferencesRequest;
import com.example.railtracker.dto.NotificationPreferencesResponse;
import com.example.railtracker.entity.TravelReminder;
import com.example.railtracker.entity.User;
import com.example.railtracker.entity.UserNotificationPreferences;
import com.example.railtracker.repository.TravelReminderRepository;
import com.example.railtracker.repository.UserNotificationPreferencesRepository;
import com.example.railtracker.repository.UserRepository;
import com.example.railtracker.service.BlogService;
import com.example.railtracker.service.BrevoEmailService;
import com.example.railtracker.service.TravelReminderScheduler;
import com.example.railtracker.service.WeeklyBlogDigestScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.Principal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class UserDataIsolationAndPersistenceTest {

    @Test
    void preferencesAndRemindersIsolateSignedInUsersAndRegisteredEmailsWhileAllowingPureGuests() {
        UserNotificationPreferencesRepository prefsRepo = mock(UserNotificationPreferencesRepository.class);
        TravelReminderRepository reminderRepo = mock(TravelReminderRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        BrevoEmailService mail = mock(BrevoEmailService.class);

        User alice = new User("alice", "hash", "alice@example.com");
        when(userRepo.findByUsername("alice")).thenReturn(Optional.of(alice));
        when(userRepo.findByEmailIgnoreCase("alice@example.com")).thenReturn(Optional.of(alice));
        when(userRepo.findByEmailIgnoreCase("bob@example.com")).thenReturn(Optional.empty());
        when(userRepo.findByEmailIgnoreCase("guest@temp.com")).thenReturn(Optional.empty());

        UserNotificationPreferences alicePrefs = new UserNotificationPreferences("alice@example.com", "alice", "+919999999999");
        when(prefsRepo.findByEmailIgnoreCase("alice@example.com")).thenReturn(Optional.of(alicePrefs));
        when(prefsRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(reminderRepo.findByEmailOrderByTravelDateDesc("guest@temp.com")).thenReturn(List.of());
        when(reminderRepo.findByEmailOrderByTravelDateDesc("alice@example.com")).thenReturn(List.of());

        NotificationPreferencesController npc = new NotificationPreferencesController(prefsRepo, reminderRepo);
        ReflectionTestUtils.setField(npc, "userRepository", userRepo);
        PnrReminderController pnr = new PnrReminderController(reminderRepo, mock(TravelReminderScheduler.class), userRepo, mail);

        Principal alicePrincipal = () -> "alice";

        // 1) Signed-in Alice reading/updating Bob -> 403
        assertEquals(HttpStatus.FORBIDDEN, npc.getPreferences("bob@example.com", alicePrincipal).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, npc.getActiveReminders("bob@example.com", alicePrincipal).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, pnr.getUserReminders("bob@example.com", alicePrincipal).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, npc.updatePreferences(
                new NotificationPreferencesRequest("bob@example.com", "alice", null, true, 15, true, true),
                alicePrincipal).getStatusCode());

        // 2) Signed-in Alice reading own preferences -> 200
        ResponseEntity<NotificationPreferencesResponse> own = npc.getPreferences(null, alicePrincipal);
        assertEquals(HttpStatus.OK, own.getStatusCode());
        assertEquals("alice@example.com", own.getBody().email());

        // 3) Guest trying to read/update registered Alice email -> 403
        assertEquals(HttpStatus.FORBIDDEN, npc.getPreferences("alice@example.com", null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, npc.getActiveReminders("alice@example.com", null).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN, pnr.getUserReminders("alice@example.com", null).getStatusCode());

        // 4) Pure guest email (not tied to any registered account) -> 200 OK
        assertEquals(HttpStatus.OK, npc.getPreferences("guest@temp.com", null).getStatusCode());
        assertEquals(HttpStatus.OK, pnr.getUserReminders("guest@temp.com", null).getStatusCode());
        assertEquals(HttpStatus.OK, npc.getActiveReminders("guest@temp.com", null).getStatusCode());
        assertEquals(HttpStatus.OK, npc.updatePreferences(
                new NotificationPreferencesRequest("guest@temp.com", "Guest", null, true, 20, true, true),
                null).getStatusCode());
    }

    @Test
    void blogTipCreationRequiresSignInAndUsesPrincipalUsername() {
        BlogService blogService = mock(BlogService.class);
        WeeklyBlogDigestScheduler digest = mock(WeeklyBlogDigestScheduler.class);
        UserRepository userRepo = mock(UserRepository.class);
        BlogController controller = new BlogController(blogService, digest, userRepo);

        BlogTipDTO spoofed = new BlogTipDTO(null, "csmt", "admin", "@admin", "General Tip", "Nice view!", null, "2026-12-27", 0, LocalDateTime.now());
        // Guest blocked from posting tips
        assertEquals(HttpStatus.UNAUTHORIZED, controller.addArticleTip("csmt", spoofed, null).getStatusCode());

        // Signed-in Alice passes authenticated username to BlogService
        BlogTipDTO saved = new BlogTipDTO("id1", "csmt", "alice", "@alice", "General Tip", "Nice view!", null, "2026-12-27", 0, LocalDateTime.now(), false);
        when(blogService.addTip("csmt", spoofed, "alice")).thenReturn(saved);
        ResponseEntity<ApiResponse<BlogTipDTO>> res = controller.addArticleTip("csmt", spoofed, () -> "alice");
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("alice", res.getBody().data().authorName());
        verify(blogService).addTip("csmt", spoofed, "alice");
    }
}
