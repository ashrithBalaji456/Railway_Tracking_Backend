package com.example.railtracker.controller;

import com.example.railtracker.dto.ApiResponse;
import com.example.railtracker.entity.RailAiMessageEntity;
import com.example.railtracker.entity.User;
import com.example.railtracker.entity.UserBookmarkEntity;
import com.example.railtracker.entity.UserPnrHistoryEntity;
import com.example.railtracker.repository.RailAiMessageRepository;
import com.example.railtracker.repository.UserBookmarkRepository;
import com.example.railtracker.repository.UserPnrHistoryRepository;
import com.example.railtracker.repository.UserRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Strictly authenticated cloud sync endpoints (/api/v1/user/**).
 * Every read/write is scoped exclusively to Principal's own User record.
 * SecurityConfig requires authentication via .anyRequest().authenticated().
 */
@RestController
@RequestMapping("/api/v1/user")
public class UserAccountDataController {

    private final UserRepository userRepository;
    private final UserBookmarkRepository bookmarkRepository;
    private final UserPnrHistoryRepository pnrHistoryRepository;
    private final RailAiMessageRepository railAiMessageRepository;
    private final ObjectMapper objectMapper;

    public UserAccountDataController(
            UserRepository userRepository,
            UserBookmarkRepository bookmarkRepository,
            UserPnrHistoryRepository pnrHistoryRepository,
            RailAiMessageRepository railAiMessageRepository,
            ObjectMapper objectMapper
    ) {
        this.userRepository = userRepository;
        this.bookmarkRepository = bookmarkRepository;
        this.pnrHistoryRepository = pnrHistoryRepository;
        this.railAiMessageRepository = railAiMessageRepository;
        this.objectMapper = objectMapper;
    }

    private Optional<User> resolveCurrentUser(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            return Optional.empty();
        }
        return userRepository.findByUsername(principal.getName());
    }

    // ---- Language / Account Settings ----

    @GetMapping("/settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getSettings(Principal principal) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        User u = uOpt.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("preferredLanguage", u.getPreferredLanguage() != null ? u.getPreferredLanguage() : "en");
        body.put("email", u.getEmail());
        body.put("username", u.getUsername());
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    @PutMapping("/settings")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateSettings(
            Principal principal,
            @RequestBody Map<String, String> payload
    ) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        User u = uOpt.get();
        String lang = payload != null ? payload.get("preferredLanguage") : null;
        if (lang != null && !lang.isBlank() && lang.trim().length() <= 10) {
            u.setPreferredLanguage(lang.trim().toLowerCase(Locale.ROOT));
            userRepository.save(u);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("preferredLanguage", u.getPreferredLanguage() != null ? u.getPreferredLanguage() : "en");
        return ResponseEntity.ok(ApiResponse.success(body));
    }

    // ---- Bookmarks ----

    @GetMapping("/bookmarks")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getBookmarks(Principal principal) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        List<UserBookmarkEntity> list = bookmarkRepository.findByUserIdOrderBySavedAtDesc(uOpt.get().getId());
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (UserBookmarkEntity b : list) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("slug", b.getArticleSlug());
            item.put("articleJson", b.getArticleJson());
            item.put("savedAt", b.getSavedAt());
            out.add(item);
        }
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @PutMapping("/bookmarks/{slug}")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveBookmark(
            Principal principal,
            @PathVariable String slug,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        String cleanSlug = slug != null ? slug.trim() : "";
        if (cleanSlug.isEmpty() || cleanSlug.length() > 160) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Invalid article slug"));
        }
        User u = uOpt.get();
        UserBookmarkEntity entity = bookmarkRepository.findByUserIdAndArticleSlug(u.getId(), cleanSlug)
                .orElseGet(() -> {
                    UserBookmarkEntity nb = new UserBookmarkEntity();
                    nb.setUser(u);
                    nb.setArticleSlug(cleanSlug);
                    return nb;
                });
        if (payload != null && payload.containsKey("articleJson") && payload.get("articleJson") != null) {
            entity.setArticleJson(String.valueOf(payload.get("articleJson")));
        }
        entity.setSavedAt(LocalDateTime.now());
        bookmarkRepository.save(entity);
        return ResponseEntity.ok(ApiResponse.success(Map.of("slug", cleanSlug, "saved", true)));
    }

    @DeleteMapping("/bookmarks/{slug}")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> deleteBookmark(
            Principal principal,
            @PathVariable String slug
    ) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        bookmarkRepository.deleteByUserIdAndArticleSlug(uOpt.get().getId(), slug != null ? slug.trim() : "");
        return ResponseEntity.ok(ApiResponse.success(Map.of("slug", slug, "saved", false)));
    }

    // ---- PNR Lookup History ----

    @GetMapping("/pnr-history")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getPnrHistory(Principal principal) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        List<UserPnrHistoryEntity> list = pnrHistoryRepository.findTop10ByUserIdOrderBySavedAtDesc(uOpt.get().getId());
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (UserPnrHistoryEntity p : list) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("pnr", p.getPnr());
            item.put("zone", p.getZone());
            item.put("timestamp", p.getDisplayDate());
            out.add(item);
        }
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @PutMapping("/pnr-history")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> savePnrHistory(
            Principal principal,
            @RequestBody Map<String, String> payload
    ) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        String pnr = payload != null && payload.get("pnr") != null ? payload.get("pnr").replaceAll("\\D", "") : "";
        if (pnr.length() != 10) {
            return ResponseEntity.badRequest().body(ApiResponse.error("PNR must be 10 digits"));
        }
        User u = uOpt.get();
        UserPnrHistoryEntity ent = pnrHistoryRepository.findByUserIdAndPnr(u.getId(), pnr)
                .orElseGet(() -> {
                    UserPnrHistoryEntity np = new UserPnrHistoryEntity();
                    np.setUser(u);
                    np.setPnr(pnr);
                    return np;
                });
        ent.setZone(payload.getOrDefault("zone", "Indian Railways"));
        ent.setDisplayDate(payload.getOrDefault("timestamp", ""));
        ent.setSavedAt(LocalDateTime.now());
        pnrHistoryRepository.save(ent);
        return ResponseEntity.ok(ApiResponse.success(Map.of("pnr", pnr, "saved", true)));
    }

    @DeleteMapping("/pnr-history/{pnr}")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> deletePnrHistory(
            Principal principal,
            @PathVariable String pnr
    ) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        pnrHistoryRepository.deleteByUserIdAndPnr(uOpt.get().getId(), pnr != null ? pnr.replaceAll("\\D", "") : "");
        return ResponseEntity.ok(ApiResponse.success(Map.of("pnr", pnr, "deleted", true)));
    }

    // ---- RailAI Chat History ----

    @GetMapping("/railai/history")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> getRailAiHistory(Principal principal) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        List<RailAiMessageEntity> desc = railAiMessageRepository.findTop60ByUserIdOrderByCreatedAtDescIdDesc(uOpt.get().getId());
        List<RailAiMessageEntity> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        List<Map<String, Object>> out = new ArrayList<>(asc.size());
        for (RailAiMessageEntity m : asc) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sender", m.getSender());
            item.put("text", m.getContent());
            item.put("confidence", m.getConfidence());
            item.put("responseType", m.getResponseType());
            if (m.getToolsUsedJson() != null && !m.getToolsUsedJson().isBlank()) {
                try {
                    item.put("toolsUsed", objectMapper.readValue(m.getToolsUsedJson(), new TypeReference<List<String>>() {}));
                } catch (Exception ignored) {}
            }
            item.put("createdAt", m.getCreatedAt());
            out.add(item);
        }
        return ResponseEntity.ok(ApiResponse.success(out));
    }

    @DeleteMapping("/railai/history")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> clearRailAiHistory(Principal principal) {
        Optional<User> uOpt = resolveCurrentUser(principal);
        if (uOpt.isEmpty()) return ResponseEntity.status(401).body(ApiResponse.error("Unauthorized"));
        railAiMessageRepository.deleteByUserId(uOpt.get().getId());
        return ResponseEntity.ok(ApiResponse.success(Map.of("cleared", true)));
    }
}
