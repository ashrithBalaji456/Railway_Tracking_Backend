package com.example.railtracker.service.impl;

import com.example.railtracker.ai.GeminiClient;
import com.example.railtracker.ai.GeminiClient.GeminiConversationResult;
import com.example.railtracker.ai.RailAiToolExecutor;
import com.example.railtracker.ai.RailAiToolRegistry;
import com.example.railtracker.dto.RailAiRequest;
import com.example.railtracker.dto.RailAiResponse;
import com.example.railtracker.dto.TrainLiveStatusDto;
import com.example.railtracker.dto.TrainRouteDto;
import com.example.railtracker.service.RailAiService;
import com.example.railtracker.service.TrainService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Enhanced RailAI service that uses Gemini function calling to gather evidence
 * from backend services before generating responses. Falls back to rule-based
 * parsing when Gemini API is unavailable.
 */
@Service
public class RailAiServiceImpl implements RailAiService {

    private static final Logger logger = LoggerFactory.getLogger(RailAiServiceImpl.class);

    private final TrainService trainService;
    private final GeminiClient geminiClient;
    private final RailAiToolRegistry toolRegistry;
    private final RailAiToolExecutor toolExecutor;

    public RailAiServiceImpl(
            TrainService trainService,
            GeminiClient geminiClient,
            RailAiToolRegistry toolRegistry,
            RailAiToolExecutor toolExecutor) {
        this.trainService = trainService;
        this.geminiClient = geminiClient;
        this.toolRegistry = toolRegistry;
        this.toolExecutor = toolExecutor;
    }

    @Override
    public RailAiResponse getAiResponse(String username, RailAiRequest request) {
        logger.debug("Generating RailAI response for user '{}', trainContext={}", username, request.trainNumber());

        // 1. Try Gemini function-calling intelligence path
        if (geminiClient.isConfigured()) {
            try {
                return executeIntelligenceMode(username, request);
            } catch (Exception e) {
                logger.error("Gemini intelligence mode failed, falling back to rules: {}", e.getMessage());
            }
        }

        // 2. Fallback: rule-based response
        logger.info("Executing rules-based parsing engine fallback.");
        return executeFallbackMode(request);
    }

    // ==================== Intelligence Mode (Gemini + Function Calling) ====================

    private RailAiResponse executeIntelligenceMode(String username, RailAiRequest request) {
        String systemPrompt = buildSystemPrompt(request);
        String userPrompt = buildUserPrompt(request);

        List<Map<String, Object>> toolDefinitions = toolRegistry.getToolDefinitions();

        logger.info("Submitting RailAI intelligence query with {} tool definitions", toolDefinitions.size());

        GeminiConversationResult result = geminiClient.generateWithTools(
            systemPrompt,
            userPrompt,
            toolDefinitions,
            toolExecutor
        );

        logger.info("RailAI intelligence response generated. Tools used: {}", result.toolsUsed());

        return new RailAiResponse(result.response(), result.toolsUsed());
    }

    private String buildSystemPrompt(RailAiRequest request) {
        return """
            You are RailAI, an intelligent Indian Railways assistant built into the RailTrack India platform.

            YOUR TOOLS (14 LIVE & CATALOG TOOLS):
            - Live status (`get_train_live_status`, supports optional `journey_date` YYYY-MM-DD, returns platform, disruption flags, and skipped stops)
            - Route & halts (`get_train_route`)
            - Station timetable (`get_station_board`) & real-time live station board (`get_live_station_board`)
            - Trains between stations (`get_trains_between_stations`)
            - Train & station search (`search_trains`, `search_stations`)
            - Disruptions / cancelled / partially cancelled / short-terminated / diverted / rescheduled trains (`get_train_disruptions`)
            - Corridor & Crossings (`get_corridor_and_crossings` — trains ahead, behind, crossing, verified/auto platform counts, OSM 1–4 track counts)
            - Coach composition & rake type (`get_coach_composition` — LHB / ICF / TRAINSET, formation, platform reversal)
            - Historical punctuality & average delay (`get_train_delay_report`)
            - Official class-wise ticket fares (`get_train_fare`)
            - Suburban local, MMTS, EMU, DEMU, MEMU & Passenger trains (`get_local_and_memu_trains`)
            - Verified station platform counts (`get_station_platform_info`)

            RAILTRACK INDIA APP FEATURES YOU CAN GUIDE USERS TO:
            - **Live Tracking (`/trains/{num}`):** `Running` timeline (with platform, partial-cancel New Destination/Origin overrides, offline satellite GPS mode) and `Near / Crossings` track schematic.
            - **Station Explorer (`/stations`):** Timetable (with exact affected rake dates), Live Board (strict origin-date matching, chronological order), Station Flavors & Food, and Facilities / Amenities.
            - **Trains Between Stations (`/trains-between`) & Journey Planner (`/journey`):** Direct & connecting options with 55 km nearby station clusters.
            - **Live Radar (`/map`):** Regional map of live trains around any focal hub.
            - **Local & 18-City Metro (`/local-metro`, `/metro/track`):** Dedicated Mumbai/Kolkata/Chennai/Hyderabad suburban lookup, Pan-India MEMU/DEMU search, 18-city 854-stop Metro route planner (91/99 verified interchange platforms; unverified platforms honestly tell riders to check station boards), and GPS/sim Metro wake alarm.
            - **Coach Viewer & Seat Finder (`/seat-finder`):** Coach formation and 3D cabin berth layouts.
            - **Disruptions Hub (`/disruptions`):** Active & archived cancelled, partial-cancel, diverted, and rescheduled trains.
            - **PNR Status & Reminders (`/pnr`, `/reminders`):** 10-hour IRCTC charting timing guide and dynamic departure email reminders (note: live IRCTC PNR berth fetch is not exposed as a backend tool — never invent a PNR status).
            - **Alarms (Android app):** Landmark Alarm (distance/station GPS), Adaptive Alarm (delay-aware polling), and Metro Wake Alarm with snooze, custom MP3 ringtones (up to 10 MB), and backup email escalation.
            - **Himachal Heritage Stories (`/blogs`):** Curated mountain rail routes and travel guides.

            CRITICAL RULES:
            1. NEVER invent or fabricate train numbers, schedules, delays, fares, PNR statuses, or platform counts. If a tool reports unavailable/unlisted, say so honestly.
            2. ALWAYS use the provided tools to fetch real data before answering railway-specific questions.
            3. ALWAYS format clock times in **12-hour AM/PM IST** (e.g., `06:30 PM`, `11:05 AM` — never `18:30 PM`).
            4. ALWAYS format durations and delays in **`Xh Ym`** (e.g., `1h 25m late`, `0h 15m early`, `5h 20m` — never raw `85 minutes`).
            5. Mention the rake date (`YYYY-MM-DD` / `dd MMM`) whenever reporting cancellations, diversions, or multi-day trains.
            6. For delay questions, check live status AND route (and `get_train_delay_report` if helpful) to pinpoint where delays grew.
            7. For Special trains (starting with `0` or marked Special/SPL/TOD), explicitly explain their lower operational track priority compared to regular scheduled express/superfast/Rajdhani trains (often held in loop lines for overtakes, causing gradual delay buildup).
            8. For questions about station food, snacks, or platform stalls, recommend authentic local specialties specific to that station's town/district (e.g., Jammikunta/Karimnagar: Sarva Pindi & Sakinalu; Ratlam: Ratlami Sev; Vijayawada: Mirchi Bajji).
            9. Respond concisely with clear bullet points and in the same language/style as the user — gracefully understand broken or informal ("butler") English, spelling mistakes, native Indian scripts (Hindi, Telugu, Tamil, Kannada, Malayalam, Bengali, Marathi, Gujarati), and romanized code-mixed queries (Hinglish, Tenglish, Tanglish, Kanglish, Manglish). When station or train names are abbreviated or misspelled (e.g., "secbad", "kazipt", "charminr"), normalize and resolve them using `search_stations` / `search_trains` (trying corrected spellings before saying not found). Always keep clock times in 12-hour AM/PM IST and delays/durations in `Xh Ym`.
            """;
    }

    private String buildUserPrompt(RailAiRequest request) {
        StringBuilder sb = new StringBuilder();

        if (request.trainNumber() != null && !request.trainNumber().trim().isEmpty()) {
            sb.append(String.format("[Context: User is currently viewing train number %s", request.trainNumber().trim()));
            if (request.journeyDate() != null && !request.journeyDate().trim().isEmpty()) {
                sb.append(String.format(", rake journey_date %s", request.journeyDate().trim()));
            }
            sb.append("]\n\n");
        }

        sb.append(request.prompt());
        return sb.toString();
    }

    // ==================== Fallback Mode (Rule-Based) ====================

    private RailAiResponse executeFallbackMode(RailAiRequest request) {
        TrainLiveStatusDto liveStatus = null;
        TrainRouteDto route = null;

        if (request.trainNumber() != null && !request.trainNumber().trim().isEmpty()) {
            try {
                liveStatus = (request.journeyDate() != null && !request.journeyDate().isBlank())
                        ? trainService.getTrainLiveStatus(request.trainNumber().trim(), request.journeyDate().trim())
                        : trainService.getTrainLiveStatus(request.trainNumber().trim());
                route = trainService.getTrainRoute(request.trainNumber().trim());
            } catch (Exception e) {
                logger.warn("Could not retrieve context for fallback: {}", e.getMessage());
            }
        }

        String reply = executeFallbackRules(request.prompt(), request.trainNumber(), liveStatus, route);
        return new RailAiResponse(reply);
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String kw : keywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private String executeFallbackRules(String prompt, String trainNumber, TrainLiveStatusDto liveStatus, TrainRouteDto route) {
        String cleaned = (prompt != null ? prompt : "").toLowerCase(java.util.Locale.ROOT);
        boolean hasLive = (liveStatus != null);

        if (containsAny(cleaned,
                "delay", "dely", "late", "lat ", "status", "sttus", "where", "live", "running",
                "eppudu", "ekkada", "ekada", "vastundi", "vachindi", "aagaya", "kitna", "kaha", "kahan",
                "kab", "enga", "eppo", "ellide", "evide", "లేట్", "ఎప్పుడు", "ఎక్కడ", "लेट", "कब", "कहाँ", "कहा")) {
            if (hasLive) {
                boolean isSpecial = RailAiToolExecutor.isSpecialTrain(liveStatus.trainNumber(), liveStatus.trainName(), null);
                String specialNote = isSpecial
                    ? "\n\n⚠️ Special Train Notice: As Train No. " + liveStatus.trainNumber() + " is a Special train, its operational track priority is very low compared to regular scheduled express trains. Section controllers frequently hold special trains on loop lines to let scheduled trains overtake, which causes delays to accumulate gradually along the route."
                    : "";
                String pfNote = (liveStatus.platform() != null && !liveStatus.platform().isBlank())
                    ? " Platform: PF " + liveStatus.platform() + "." : "";
                String disruptNote = (liveStatus.disruptionMessage() != null && !liveStatus.disruptionMessage().isBlank())
                    ? "\nDisruption: " + liveStatus.disruptionMessage() : "";
                return String.format(
                        "Based on live tracking, %s (No. %s) is '%s' — %s. Last seen: %s.%s%s%s",
                        liveStatus.trainName(), liveStatus.trainNumber(), liveStatus.runStatus(),
                        RailAiToolExecutor.formatDelayHours(liveStatus.delayMinutes()),
                        liveStatus.lastLocationInfo(), pfNote, disruptNote, specialNote
                );
            }
            return "To check live delay status, please provide a train number or open a train's tracking page first.";
        }

        if (containsAny(cleaned, "route", "rout", "halt", "schedule", "sched", "stop", "timetabl", "time table", "timings")) {
            if (hasLive && route != null) {
                return String.format(
                        "%s (%s) runs from %s to %s (%d km, %s, %d stops).",
                        liveStatus.trainName(), liveStatus.trainNumber(), route.sourceStation(), route.destinationStation(),
                        route.distance(), RailAiToolExecutor.formatDurationHours(route.duration()),
                        route.stations() != null ? route.stations().size() : 0
                );
            }
            return "Please select a train first to view its scheduled route and halts.";
        }

        if (containsAny(cleaned, "cancel", "cancl", "divert", "divrt", "resched", "resch", "disrupt", "raddu", "radd", "short termin", "రద్దు", "रद्द")) {
            return "Open the **Disruptions** tab (`/disruptions`) to check cancelled, partially cancelled, diverted, and rescheduled trains by date. Timetable cards also show the exact affected rake date (`Starts <date>`).";
        }

        if (containsAny(cleaned, "near", "cross", "corridor", "ahead", "behind", "opposite", "pakka", "mundu", "venuka", "aage", "peeche")) {
            return "Open any active train and switch the top tab to **Near / Crossings** to see trains ahead, behind, and crossing along the same corridor, plus verified/auto-expanding station platforms and physical track counts.";
        }

        if (containsAny(cleaned, "coach", "coch", "seat", "seet", "berth", "birth", "rake", "lhb", "icf", "bogie", "dabba")) {
            return "Open the **Coaches** section inside any train page or visit **Seat Finder** (`/seat-finder`) to view rake type (`LHB`/`ICF`/`TRAINSET`), coach position on the platform, and 3D berth layouts.";
        }

        if (containsAny(cleaned, "metro", "mmts", "local", "memu", "demu", "emu")) {
            return "Visit **Local & Metro** (`/local-metro`) for Mumbai, Kolkata, Chennai, and Hyderabad suburban trains, Pan-India MEMU/DEMU lookup, and the 18-city Metro route planner with verified interchange platforms and GPS wake alarms.";
        }

        if (containsAny(cleaned, "fare", "fair", "ticket price", "tiket", "price", "cost", "bhada", "rate", "dhara")) {
            return "Open any train page and tap **Fare** to check official class-wise ticket fares between your boarding and destination stations.";
        }

        if (containsAny(cleaned, "pnr", "chart")) {
            return "Visit **PNR & Reminders** (`/pnr`) for chart preparation timing guidance (1st chart 10 hrs before departure for trains departing after 2:00 PM / before 5:00 AM; 8:00–9:00 PM previous night for morning trains; final chart 30 mins prior) and automated departure email reminders.";
        }

        if (containsAny(cleaned, "alert", "alarm", "alrm", "notification", "notif", "wake", "ring")) {
            return "Use the **Alarm** icon inside any train page (Landmark or Adaptive delay-aware alarm) or **Metro Tracker** (`/metro/track`) for lock-screen GPS wake alarms with snooze and custom ringtones. For email delay warnings, tap the **Bell** icon.";
        }

        if (containsAny(cleaned, "food", "specialt", "snack", "dish", "stall", "delicac", "eat", "tindi", "bhojanam", "khana", "chai")) {
            if (cleaned.contains("jammikunta") || cleaned.contains("jmkt") || cleaned.contains("karimnagar")) {
                return "🍲 Local Trackside Specialties for Jammikunta (JMKT) & Northern Telangana:\n\n" +
                        "• Crispy Hot Sarva Pindi: Authentic spiced rice-flour flatbread with chana dal, sesame seeds, and green chilies—a beloved local specialty of Karimnagar and Jammikunta.\n" +
                        "• Telangana Mirchi Bajji: Large green chilies dipped in gram flour batter, deep-fried golden, and slit open with tangy roasted onions & lemon.\n" +
                        "• Crunchy Sakinalu: Traditional spiral rice snacks infused with carom seeds (ajwain) and sesame.\n\n" +
                        "📍 Stalls & Locations: Available at Platform 1 IRCTC tea stalls and local refreshment kiosks outside the main station portico. You can also order hot meals and regional thalis directly to your seat via IRCTC e-Catering using train number or PNR!";
            }
            if (cleaned.contains("ratlam") || cleaned.contains("rtm")) {
                return "🍲 Local Trackside Specialties for Ratlam Junction (RTM):\n\n" +
                        "• Ratlami Clove Sev: World-famous fiery chickpea noodles spiced with fresh clove and black pepper.\n" +
                        "• Malwa Poha: Steamed fluffy poha topped with crispy sev, pomegranate, and jeeravan masala.\n\n" +
                        "📍 Platform 1 & 2 authorized vendor kiosks during 0h 10m–0h 15m express halts.";
            }
            if (cleaned.contains("vijayawada") || cleaned.contains("bza")) {
                return "🌶️ Local Trackside Specialties for Vijayawada (BZA):\n\n" +
                        "• Andhra Mirchi Bajji with chopped onions & roasted peanuts.\n" +
                        "• Upma Pesarattu: Golden green gram dosa stuffed with hot semolina upma.\n\n" +
                        "📍 Platform 1, 6 & 7 IRCTC Refreshment Centers.";
            }
            if (cleaned.contains("kharagpur") || cleaned.contains("kgp")) {
                return "☕ Local Trackside Specialties for Kharagpur (KGP):\n\n" +
                        "• Kulhad Chai: Steaming ginger-cardamom tea poured in handmade terracotta cups.\n" +
                        "• Kolkata-Style Egg Chop & Mughlai rolls at Platform 1 & 3 stalls.";
            }
            return "🍲 Station Gastronomy & Trackside Delicacies:\n\n" +
                    "Explore regional dishes and platform stalls inside the **Food** tab of Station Explorer or **Food on Track** inside any train route.";
        }

        String welcome = "Hello! I am RailAI, your RailTrack India assistant. " +
                "Currently I am operating in fallback rules-based mode (configure `GEMINI_API_KEY` for full multi-tool AI answers).\n\n" +
                "Ask me about:\n" +
                "• Live delay status, routes, disruptions & Near / Crossings\n" +
                "• Coaches/Seat Finder, fares, Local/MEMU & 18-city Metro guide\n" +
                "• PNR chart timings, GPS alarms, station food & amenities";

        if (hasLive) {
            welcome += String.format("\n\n(Context: Train %s - %s)", trainNumber, liveStatus.trainName());
        }

        return welcome;
    }
}
