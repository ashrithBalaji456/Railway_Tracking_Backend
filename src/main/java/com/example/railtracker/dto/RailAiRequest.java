package com.example.railtracker.dto;

/**
 * Enhanced RailAI request supporting conversation context and train context.
 */
public record RailAiRequest(
    String prompt,
    String trainNumber,
    String conversationId,  // Optional: for maintaining conversation context
    String journeyDate      // Optional: ISO YYYY-MM-DD rake start date
) {
    // Backward-compatible constructors for existing callers
    public RailAiRequest(String prompt, String trainNumber) {
        this(prompt, trainNumber, null, null);
    }

    public RailAiRequest(String prompt, String trainNumber, String conversationId) {
        this(prompt, trainNumber, conversationId, null);
    }
}
