package com.example.railtracker.controller;

import com.example.railtracker.dto.ApiResponse;
import com.example.railtracker.dto.RailAiRequest;
import com.example.railtracker.dto.RailAiResponse;
import com.example.railtracker.entity.RailAiMessageEntity;
import com.example.railtracker.entity.User;
import com.example.railtracker.repository.RailAiMessageRepository;
import com.example.railtracker.repository.UserRepository;
import com.example.railtracker.service.RailAiService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@RestController
@RequestMapping("/api/v1/railai")
public class RailAiController {

    private static final Logger log = LoggerFactory.getLogger(RailAiController.class);

    private final RailAiService railAiService;

    @Autowired(required = false)
    private RailAiMessageRepository messageRepository;

    @Autowired(required = false)
    private UserRepository userRepository;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    public RailAiController(RailAiService railAiService) {
        this.railAiService = railAiService;
    }

    @PostMapping("/chat")
    public ResponseEntity<ApiResponse<RailAiResponse>> getAiResponse(
            Principal principal,
            @RequestBody RailAiRequest request) {
        boolean authenticated = principal != null && principal.getName() != null && !principal.getName().isBlank();
        String username = authenticated ? principal.getName() : "guest";
        RailAiResponse response = railAiService.getAiResponse(username, request);

        // Persist chat turns ONLY for signed-in users (isolated per user; guests stay stateless)
        if (authenticated && messageRepository != null && userRepository != null && request != null
                && request.prompt() != null && !request.prompt().isBlank() && response != null) {
            try {
                Optional<User> userOpt = userRepository.findByUsername(username);
                if (userOpt.isPresent()) {
                    User user = userOpt.get();
                    LocalDateTime now = LocalDateTime.now();

                    RailAiMessageEntity userMsg = new RailAiMessageEntity();
                    userMsg.setUser(user);
                    userMsg.setSender("user");
                    userMsg.setContent(request.prompt());
                    userMsg.setCreatedAt(now);

                    RailAiMessageEntity aiMsg = new RailAiMessageEntity();
                    aiMsg.setUser(user);
                    aiMsg.setSender("ai");
                    aiMsg.setContent(response.response() != null ? response.response() : "");
                    aiMsg.setConfidence(response.confidence());
                    aiMsg.setResponseType(response.responseType());
                    if (objectMapper != null && response.toolsUsed() != null && !response.toolsUsed().isEmpty()) {
                        aiMsg.setToolsUsedJson(objectMapper.writeValueAsString(response.toolsUsed()));
                    }
                    aiMsg.setCreatedAt(now.plusNanos(1_000_000L)); // Ensure AI reply always orders right after prompt

                    messageRepository.saveAll(List.of(userMsg, aiMsg));
                }
            } catch (Exception e) {
                log.warn("Skipped saving RailAI chat history for user={}: {}", username, e.getMessage());
            }
        }

        return ResponseEntity.ok(ApiResponse.success(response));
    }
}
