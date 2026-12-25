package com.example.railtracker.service;

import com.example.railtracker.dto.FoodGuideEmailRequest.FoodStopDto;
import com.example.railtracker.dto.JourneyOptionDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class BrevoEmailService {

    private static final Logger log = LoggerFactory.getLogger(BrevoEmailService.class);
    private static final String BREVO_API_URL = "https://api.brevo.com/v3/smtp/email";

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${brevo.api-key:${BREVO_API_KEY:}}")
    private String apiKey;

    @Value("${brevo.from-email:${BREVO_FROM_EMAIL:support@railtrack.com}}")
    private String fromEmail;

    @Value("${brevo.from-name:${BREVO_FROM_NAME:RailTrack Alerts}}")
    private String fromName;

    @Value("${app.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    @Value("${app.public-frontend-url:https://railway-tracking-frontend.vercel.app}")
    private String publicFrontendUrl;

    public String resolvePublicFrontendUrl() {
        String fallback = (publicFrontendUrl != null && !publicFrontendUrl.isBlank())
                ? publicFrontendUrl.trim().replaceAll("/+$", "")
                : "https://railway-tracking-frontend.vercel.app";

        if (frontendUrl != null && !frontendUrl.isBlank()) {
            String firstNonLocalHttp = null;
            for (String token : frontendUrl.split(",")) {
                String candidate = token.trim().replaceAll("/+$", "");
                if (candidate.isEmpty()) continue;
                String lower = candidate.toLowerCase();
                boolean isLocal = lower.contains("localhost") || lower.contains("127.0.0.1") || lower.contains("0.0.0.0");
                boolean isPlaceholder = lower.contains("railtrack.in") || lower.contains("railtrack.com");
                if (!isLocal && !isPlaceholder && (lower.startsWith("https://") || lower.startsWith("http://"))) {
                    if (lower.startsWith("https://")) {
                        return candidate;
                    }
                    if (firstNonLocalHttp == null) {
                        firstNonLocalHttp = candidate;
                    }
                }
            }
            if (firstNonLocalHttp != null) {
                return firstNonLocalHttp;
            }
        }
        return fallback;
    }

    private static String escapeHtml(String input) {
        if (input == null) return "";
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String formatTipHtml(String rawTip) {
        String cleaned = (rawTip == null || rawTip.isBlank())
                ? "Always verify your platform number and coach position before boarding, and save offline copies of your tickets."
                : rawTip.trim();
        String escaped = escapeHtml(cleaned);
        int emDashIdx = escaped.indexOf(" — ");
        if (emDashIdx > 0 && emDashIdx < 90) {
            return "<strong style=\"color: #ffffff;\">" + escaped.substring(0, emDashIdx) + "</strong><br/>"
                    + escaped.substring(emDashIdx + 3).replace("\n", "<br/>");
        }
        int colonIdx = escaped.indexOf(":");
        if (colonIdx > 0 && colonIdx < 60 && !escaped.substring(0, colonIdx).contains("http")) {
            return "<strong style=\"color: #ffffff;\">" + escaped.substring(0, colonIdx + 1) + "</strong> "
                    + escaped.substring(colonIdx + 1).trim().replace("\n", "<br/>");
        }
        return escaped.replace("\n", "<br/>");
    }

    private static String resolveAssetUrl(String baseUrl, String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) return null;
        String clean = pathOrUrl.trim();
        if (clean.startsWith("https://") || clean.startsWith("http://")) {
            return clean;
        }
        if (!clean.startsWith("/")) {
            clean = "/" + clean;
        }
        return baseUrl + clean;
    }

    public BrevoEmailService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Sends an email via Brevo's v3 transactional SMTP API.
     */
    public boolean sendEmail(String toEmail, String toName, String subject, String htmlContent) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            log.warn("[BrevoEmailService] BREVO_API_KEY is not configured! Simulated email to '{}' with subject: '{}'", toEmail, subject);
            return false;
        }

        try {
            Map<String, Object> payload = new HashMap<>();

            // Sender
            Map<String, String> sender = new HashMap<>();
            sender.put("name", (fromName != null && !fromName.isBlank()) ? fromName : "RailTrack Alerts");
            sender.put("email", (fromEmail != null && !fromEmail.isBlank()) ? fromEmail : "support@railtrack.com");
            payload.put("sender", sender);

            // Recipient
            List<Map<String, String>> toList = new ArrayList<>();
            Map<String, String> recipient = new HashMap<>();
            recipient.put("email", toEmail);
            if (toName != null && !toName.isBlank()) {
                recipient.put("name", toName);
            }
            toList.add(recipient);
            payload.put("to", toList);

            // Subject & HTML Content
            payload.put("subject", subject);
            payload.put("htmlContent", htmlContent);

            String jsonPayload = objectMapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(BREVO_API_URL))
                    .timeout(Duration.ofSeconds(15))
                    .header("accept", "application/json")
                    .header("api-key", apiKey.trim())
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload))
                    .build();

            log.info("[BrevoEmailService] Sending transactional email to '{}' via Brevo API...", toEmail);
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("[BrevoEmailService] Email successfully sent to '{}'. Status: {}", toEmail, response.statusCode());
                return true;
            } else {
                log.error("[BrevoEmailService] Failed to send email to '{}'. Brevo Status: {}, Response: {}",
                        toEmail, response.statusCode(), response.body());
                return false;
            }
        } catch (Exception e) {
            log.error("[BrevoEmailService] Exception while sending email to '{}': {}", toEmail, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Sends a branded Password Reset OTP email.
     */
    public boolean sendPasswordResetOtpEmail(String toEmail, String username, String otp) {
        String subject = "🚆 Your RailTrack Password Reset OTP: " + otp;
        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 540px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #4f46e5 0%%, #3b82f6 100%%); padding: 24px; text-align: center; }
                .header h1 { margin: 0; color: #ffffff; font-size: 22px; font-weight: 700; letter-spacing: 0.5px; }
                .content { padding: 32px 24px; }
                .greeting { font-size: 16px; color: #e2e8f0; margin-bottom: 16px; }
                .message { font-size: 14px; color: #94a3b8; line-height: 1.6; margin-bottom: 24px; }
                .otp-box { background-color: #0f172a; border: 2px dashed #6366f1; border-radius: 8px; padding: 18px; text-align: center; margin-bottom: 24px; }
                .otp-code { font-size: 32px; font-weight: 800; letter-spacing: 6px; color: #818cf8; font-family: 'Courier New', monospace; }
                .expiry { font-size: 13px; color: #f59e0b; margin-top: 8px; font-weight: 500; }
                .warning { font-size: 12px; color: #64748b; line-height: 1.5; border-top: 1px solid #334155; padding-top: 20px; }
                .footer { background-color: #0f172a; padding: 16px 24px; text-align: center; font-size: 12px; color: #64748b; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <h1>🚆 RailTrack India</h1>
                </div>
                <div class="content">
                  <div class="greeting">Hello %s,</div>
                  <div class="message">
                    We received a request to reset your password for your <strong>RailTrack</strong> account. Use the one-time verification code below to complete your password reset:
                  </div>
                  <div class="otp-box">
                    <div class="otp-code">%s</div>
                    <div class="expiry">⏱️ Valid for 15 minutes</div>
                  </div>
                  <div class="message" style="margin-bottom: 16px;">
                    Enter this code on the password reset screen along with your new password.
                  </div>
                  <div class="warning">
                    ⚠️ If you did not request this password reset, please ignore this email or contact support. Your password will remain unchanged.
                  </div>
                </div>
                <div class="footer">
                  © 2026 RailTrack India • Live Train Intelligence & Tracking
                </div>
              </div>
            </body>
            </html>
            """.formatted(username != null ? username : "Passenger", otp);

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a confirmation email after successful password reset.
     */
    public boolean sendPasswordResetSuccessEmail(String toEmail, String username) {
        String subject = "🚆 Your RailTrack Password Has Been Reset";
        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 540px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #10b981 0%%, #059669 100%%); padding: 24px; text-align: center; }
                .header h1 { margin: 0; color: #ffffff; font-size: 22px; font-weight: 700; }
                .content { padding: 32px 24px; }
                .greeting { font-size: 16px; color: #e2e8f0; margin-bottom: 16px; }
                .message { font-size: 14px; color: #94a3b8; line-height: 1.6; margin-bottom: 24px; }
                .footer { background-color: #0f172a; padding: 16px 24px; text-align: center; font-size: 12px; color: #64748b; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <h1>🚆 RailTrack India</h1>
                </div>
                <div class="content">
                  <div class="greeting">Hello %s,</div>
                  <div class="message">
                    Your <strong>RailTrack</strong> password was successfully updated just now. You can now log in using your new credentials.
                  </div>
                  <div class="message" style="color: #ef4444; font-size: 13px;">
                    If you did not perform this action, please contact support immediately to secure your account.
                  </div>
                </div>
                <div class="footer">
                  © 2026 RailTrack India • Live Train Intelligence & Tracking
                </div>
              </div>
            </body>
            </html>
            """.formatted(username != null ? username : "Passenger");

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a rich train delay alert notification.
     */
    public boolean sendTrainDelayAlertEmail(
            String toEmail,
            String username,
            String trainNumber,
            String trainName,
            int delayMinutes,
            int thresholdMinutes,
            String currentStationName,
            String nextStationName,
            String runStatus,
            String lastLocationInfo) {

        String subject = "⚠️ RailTrack Alert: Train %s (%s) is Delayed by %d Mins".formatted(
                trainNumber,
                trainName != null ? trainName : "Express",
                delayMinutes);

        String trackUrl = resolvePublicFrontendUrl() + "/trains/" + trainNumber;

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 580px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #f59e0b 0%%, #d97706 100%%); padding: 24px; text-align: center; }
                .header h1 { margin: 0; color: #0f172a; font-size: 22px; font-weight: 800; }
                .header p { margin: 4px 0 0; color: #1e293b; font-size: 14px; font-weight: 600; }
                .content { padding: 30px 24px; }
                .greeting { font-size: 16px; color: #e2e8f0; margin-bottom: 14px; }
                .alert-card { background-color: #0f172a; border-left: 4px solid #f59e0b; border-radius: 6px; padding: 16px 20px; margin-bottom: 24px; }
                .alert-title { font-size: 18px; font-weight: 700; color: #fbbf24; margin-bottom: 6px; }
                .alert-desc { font-size: 13px; color: #94a3b8; }
                .details-table { width: 100%%; border-collapse: collapse; margin-bottom: 24px; }
                .details-table td { padding: 10px 12px; font-size: 14px; border-bottom: 1px solid #334155; }
                .label { color: #94a3b8; width: 40%%; font-weight: 500; }
                .value { color: #f8fafc; font-weight: 600; }
                .delay-badge { background-color: #dc2626; color: #ffffff; padding: 3px 8px; border-radius: 4px; font-weight: 700; }
                .btn-container { text-align: center; margin: 28px 0 16px; }
                .button { background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff !important; padding: 12px 28px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 14px; display: inline-block; }
                .tip { background-color: #0f172a; border-radius: 6px; padding: 14px 18px; font-size: 12px; color: #64748b; line-height: 1.5; }
                .footer { background-color: #0f172a; padding: 16px 24px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <h1>🚆 RailTrack Live Alert</h1>
                  <p>Train Delay Notification</p>
                </div>
                <div class="content">
                  <div class="greeting">Hello %s,</div>
                  <div class="alert-card">
                    <div class="alert-title">Train Delay Exceeded Your Alert Threshold</div>
                    <div class="alert-desc">Your alert threshold was set for %d mins delay.</div>
                  </div>

                  <table class="details-table">
                    <tr>
                      <td class="label">Train</td>
                      <td class="value"><strong>%s - %s</strong></td>
                    </tr>
                    <tr>
                      <td class="label">Current Delay</td>
                      <td class="value"><span class="delay-badge">+%d minutes</span></td>
                    </tr>
                    <tr>
                      <td class="label">Status</td>
                      <td class="value">%s</td>
                    </tr>
                    <tr>
                      <td class="label">Current Location</td>
                      <td class="value">%s</td>
                    </tr>
                    <tr>
                      <td class="label">Next Station</td>
                      <td class="value">%s</td>
                    </tr>
                  </table>

                  <div class="btn-container">
                    <a href="%s" class="button">Track Train Live on RailTrack</a>
                  </div>

                  <div class="tip">
                    💡 <strong>Traveler Tip:</strong> Station platforms may adjust dynamically for delayed trains. Please verify platform display boards upon arrival at the station.
                  </div>
                </div>
                <div class="footer">
                  You received this email because you subscribed to delay alerts on RailTrack India.<br/>
                  © 2026 RailTrack India • Live Train Intelligence & Tracking
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                username != null ? username : "Passenger",
                thresholdMinutes,
                trainNumber,
                trainName != null ? trainName : "Express",
                delayMinutes,
                runStatus != null ? runStatus : "RUNNING",
                currentStationName != null && !currentStationName.isBlank() ? currentStationName : (lastLocationInfo != null ? lastLocationInfo : "En Route"),
                nextStationName != null && !nextStationName.isBlank() ? nextStationName : "Upcoming Station",
                trackUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a warm welcome email to newly registered users.
     */
    public boolean sendWelcomeEmail(String toEmail, String username) {
        String subject = "🚆 Welcome aboard RailTrack, %s! Your live train companion".formatted(
                username != null ? username : "Passenger");

        String appUrl = resolvePublicFrontendUrl();

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 580px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #4f46e5 0%%, #3b82f6 100%%); padding: 32px 24px; text-align: center; }
                .header h1 { margin: 0; color: #ffffff; font-size: 24px; font-weight: 800; }
                .header p { margin: 6px 0 0; color: #e0e7ff; font-size: 14px; font-weight: 500; }
                .content { padding: 32px 24px; }
                .greeting { font-size: 18px; color: #f8fafc; font-weight: 700; margin-bottom: 12px; }
                .intro { font-size: 14px; color: #94a3b8; line-height: 1.6; margin-bottom: 24px; }
                .features { margin-bottom: 28px; }
                .feature-item { background-color: #0f172a; border: 1px solid #334155; border-radius: 8px; padding: 14px 16px; margin-bottom: 10px; }
                .feature-title { font-size: 14px; font-weight: 700; color: #e2e8f0; margin-bottom: 2px; }
                .feature-desc { font-size: 12px; color: #94a3b8; line-height: 1.4; }
                .btn-container { text-align: center; margin: 28px 0 16px; }
                .button { background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff !important; padding: 14px 32px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 15px; display: inline-block; }
                .footer { background-color: #0f172a; padding: 20px 24px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; line-height: 1.6; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <h1>🚆 RailTrack India</h1>
                  <p>Live Train Telemetry & Travel Intelligence</p>
                </div>
                <div class="content">
                  <div class="greeting">Welcome aboard, %s! 🎉</div>
                  <div class="intro">
                    Thank you for joining <strong>RailTrack</strong>. You now have access to real-time train tracking, automated delay warnings, and intelligent journey planning.
                  </div>

                  <div class="features">
                    <div class="feature-item">
                      <div class="feature-title">📍 Live GPS Train Tracking</div>
                      <div class="feature-desc">Track live speed, delay, coordinates, and intermediate stops on an interactive map.</div>
                    </div>

                    <div class="feature-item">
                      <div class="feature-title">⚠️ Automated Delay Notifications</div>
                      <div class="feature-desc">Set custom delay thresholds and receive real-time email alerts straight to your inbox.</div>
                    </div>

                    <div class="feature-item">
                      <div class="feature-title">🚉 Live Station Boards</div>
                      <div class="feature-desc">Check upcoming arrivals and departures with live platform numbers across 8,000+ Indian stations.</div>
                    </div>

                    <div class="feature-item">
                      <div class="feature-title">🤖 RailAI Travel Assistant</div>
                      <div class="feature-desc">Ask questions about coach positions, train schedules, and best transit routes anytime.</div>
                    </div>
                  </div>

                  <div class="btn-container">
                    <a href="%s" class="button">Start Exploring RailTrack</a>
                  </div>
                </div>
                <div class="footer">
                  Happy Journey! 🛤️<br/>
                  © 2026 RailTrack India • All Rights Reserved
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                username != null ? username : "Passenger",
                appUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Converts LocalTime to 12-hour AM/PM format (e.g. 04:50 -> 4:50 AM, 19:55 -> 7:55 PM).
     */
    private String formatTimeTo12Hour(LocalTime time) {
        if (time == null) return "--:--";
        int hour = time.getHour();
        int minute = time.getMinute();
        String ampm = hour >= 12 ? "PM" : "AM";
        int h12 = hour % 12;
        if (h12 == 0) h12 = 12;
        return String.format("%02d:%02d %s", h12, minute, ampm);
    }

    /**
     * Converts any time string (HH:mm, HH:mm:ss, ISO-8601 e.g. 2026-11-06T15:59:00+05:30)
     * to a clean 12-hour AM/PM format (e.g. 03:59 PM).
     */
    public static String formatTimeStringTo12Hour(String rawTime) {
        if (rawTime == null || rawTime.isBlank()) {
            return "--:--";
        }
        String s = rawTime.trim();
        if (s.equalsIgnoreCase("null") || s.equalsIgnoreCase("undefined") || s.equals("--:--")) {
            return "--:--";
        }
        if (s.toUpperCase().contains("AM") || s.toUpperCase().contains("PM")) {
            return s;
        }

        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:T|\\s|^)(\\d{1,2}):(\\d{2})").matcher(s);
            if (m.find()) {
                int hour = Integer.parseInt(m.group(1));
                int minute = Integer.parseInt(m.group(2));
                String ampm = hour >= 12 ? "PM" : "AM";
                int h12 = hour % 12;
                if (h12 == 0) h12 = 12;
                return String.format("%02d:%02d %s", h12, minute, ampm);
            }
        } catch (Exception ignored) {}

        return s;
    }

    /**
     * Formats duration into human-readable hours and minutes (e.g. 399 mins -> 6h 39m).
     */
    private String formatDurationHoursMinutes(Integer minutes) {
        if (minutes == null || minutes <= 0) return "0m";
        int days = minutes / 1440;
        int rem = minutes % 1440;
        int hours = rem / 60;
        int mins = rem % 60;
        if (days > 0) {
            return days + " day" + (days > 1 ? "s " : " ") + (hours > 0 ? hours + "h " : "") + (mins > 0 ? mins + "m" : "");
        }
        if (hours > 0) {
            return mins > 0 ? hours + "h " + mins + "m" : hours + "h";
        }
        return mins + "m";
    }

    /**
     * Generates a pre-filled 1-click Google Calendar add link.
     */
    private String generateGoogleCalendarUrl(JourneyOptionDto journey, String travelDate) {
        try {
            LocalDate startDate;
            if (travelDate != null && !travelDate.isBlank()) {
                try {
                    startDate = LocalDate.parse(travelDate.trim());
                } catch (Exception e) {
                    startDate = LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
                }
            } else {
                startDate = LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));
            }

            LocalTime depTime = journey.originDepartureTime() != null ? journey.originDepartureTime() : LocalTime.of(8, 0);
            LocalDateTime startDt = LocalDateTime.of(startDate, depTime);
            int durationMins = journey.totalDurationMinutes() != null ? journey.totalDurationMinutes() : 180;
            LocalDateTime endDt = startDt.plusMinutes(durationMins);

            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
            String datesParam = startDt.format(fmt) + "/" + endDt.format(fmt);

            String title = "🚆 Train: " + journey.originStationCode() + " to " + journey.destinationStationCode()
                    + " (" + journey.firstTrainNumber() + (journey.direct() ? "" : " + " + journey.secondTrainNumber()) + ")";

            StringBuilder details = new StringBuilder();
            details.append("Train: ").append(journey.firstTrainNumber()).append(" - ").append(journey.firstTrainName()).append("\n");
            details.append("Departure: ").append(formatTimeTo12Hour(journey.originDepartureTime()))
                   .append(" from ").append(journey.originStationName()).append(" (").append(journey.originStationCode()).append(")\n");
            if (!journey.direct() && journey.secondTrainNumber() != null) {
                details.append("Transfer: ").append(journey.transferStationName()).append(" (").append(journey.transferStationCode()).append(")\n");
                details.append("Layover: ").append(formatDurationHoursMinutes(journey.layoverMinutes())).append("\n");
                details.append("Connecting Train: ").append(journey.secondTrainNumber()).append(" - ").append(journey.secondTrainName()).append("\n");
            }
            details.append("Arrival: ").append(formatTimeTo12Hour(journey.destinationArrivalTime()))
                   .append(" at ").append(journey.destinationStationName()).append(" (").append(journey.destinationStationCode()).append(")\n\n");
            details.append("Track Train Live: ").append(resolvePublicFrontendUrl())
                   .append("/trains/").append(journey.firstTrainNumber());

            String location = journey.originStationName() + " (" + journey.originStationCode() + ") to "
                    + journey.destinationStationName() + " (" + journey.destinationStationCode() + ")";

            return "https://calendar.google.com/calendar/render?action=TEMPLATE"
                    + "&text=" + URLEncoder.encode(title, StandardCharsets.UTF_8)
                    + "&dates=" + datesParam
                    + "&details=" + URLEncoder.encode(details.toString(), StandardCharsets.UTF_8)
                    + "&location=" + URLEncoder.encode(location, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Failed to generate Google Calendar URL: {}", e.getMessage());
            return "https://calendar.google.com";
        }
    }

    /**
     * Sends a detailed journey itinerary memo with 12-hour clock, layover in hours, checklist, and Google Calendar button.
     */
    public boolean sendJourneyItineraryEmail(
            String toEmail,
            String recipientName,
            String travelDate,
            JourneyOptionDto journey) {

        if (journey == null) return false;

        String origin = journey.originStationCode();
        String dest = journey.destinationStationCode();
        String subject = "🚆 RailTrack Travel Memo: %s ➔ %s (%s)".formatted(
                origin,
                dest,
                journey.firstTrainNumber()
        );

        String trackUrl = resolvePublicFrontendUrl() + "/trains/" + journey.firstTrainNumber();
        String gCalUrl = generateGoogleCalendarUrl(journey, travelDate);

        String durationStr = formatDurationHoursMinutes(journey.totalDurationMinutes());

        StringBuilder legsHtml = new StringBuilder();

        // First Leg (12-hour AM/PM times, clear train number and name separation)
        legsHtml.append("""
            <div style="background-color: #0f172a; border: 1px solid #334155; border-radius: 8px; padding: 18px; margin-bottom: 14px;">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; border-bottom: 1px solid #1e293b; padding-bottom: 8px;">
                <span style="font-size: 15px; font-weight: 800; color: #818cf8;">Train #%s &nbsp;•&nbsp; <span style="font-size: 13px; font-weight: 600; color: #cbd5e1;">%s</span></span>
              </div>
              <table style="width: 100%%; font-size: 13px; color: #94a3b8;">
                <tr>
                  <td style="padding: 4px 0; width: 100px;"><strong>Departure:</strong></td>
                  <td style="color: #f8fafc; font-weight: 700;">%s from %s (%s)</td>
                </tr>
                <tr>
                  <td style="padding: 4px 0;"><strong>Arrival:</strong></td>
                  <td style="color: #f8fafc; font-weight: 700;">%s at %s (%s)</td>
                </tr>
              </table>
            </div>
            """.formatted(
                journey.firstTrainNumber(),
                journey.firstTrainName() != null ? journey.firstTrainName() : "Express",
                formatTimeTo12Hour(journey.originDepartureTime()),
                journey.originStationName(),
                journey.originStationCode(),
                formatTimeTo12Hour(journey.direct() ? journey.destinationArrivalTime() : journey.transferArrivalTime()),
                journey.direct() ? journey.destinationStationName() : journey.transferStationName(),
                journey.direct() ? journey.destinationStationCode() : journey.transferStationCode()
        ));

        // If connecting journey (Convert layover to hours and minutes, e.g. 6h 39m layover)
        if (!journey.direct() && journey.secondTrainNumber() != null) {
            String layoverDuration = formatDurationHoursMinutes(journey.layoverMinutes());
            legsHtml.append("""
                <div style="background-color: #451a03; border-left: 4px solid #f59e0b; padding: 12px 16px; border-radius: 6px; margin-bottom: 14px; font-size: 13px; color: #fde68a;">
                  🔄 <strong>Transit at %s (%s):</strong> %s layover %s
                </div>
                """.formatted(
                    journey.transferStationName(),
                    journey.transferStationCode(),
                    layoverDuration,
                    journey.layoverWarning() != null ? "• " + journey.layoverWarning() : "• safe connection"
            ));

            legsHtml.append("""
                <div style="background-color: #0f172a; border: 1px solid #334155; border-radius: 8px; padding: 18px; margin-bottom: 14px;">
                  <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; border-bottom: 1px solid #1e293b; padding-bottom: 8px;">
                    <span style="font-size: 15px; font-weight: 800; color: #818cf8;">Train #%s &nbsp;•&nbsp; <span style="font-size: 13px; font-weight: 600; color: #cbd5e1;">%s</span></span>
                  </div>
                  <table style="width: 100%%; font-size: 13px; color: #94a3b8;">
                    <tr>
                      <td style="padding: 4px 0; width: 100px;"><strong>Departure:</strong></td>
                      <td style="color: #f8fafc; font-weight: 700;">%s from %s (%s)</td>
                    </tr>
                    <tr>
                      <td style="padding: 4px 0;"><strong>Final Arrival:</strong></td>
                      <td style="color: #f8fafc; font-weight: 700;">%s at %s (%s)</td>
                    </tr>
                  </table>
                </div>
                """.formatted(
                    journey.secondTrainNumber(),
                    journey.secondTrainName() != null ? journey.secondTrainName() : "Express",
                    formatTimeTo12Hour(journey.transferDepartureTime()),
                    journey.transferStationName(),
                    journey.transferStationCode(),
                    formatTimeTo12Hour(journey.destinationArrivalTime()),
                    journey.destinationStationName(),
                    journey.destinationStationCode()
            ));
        }

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 580px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #4f46e5 0%%, #3b82f6 100%%); padding: 28px 24px; text-align: center; }
                .header h1 { margin: 0; color: #ffffff; font-size: 22px; font-weight: 800; }
                .header p { margin: 6px 0 0; color: #e0e7ff; font-size: 14px; font-weight: 500; }
                .content { padding: 30px 24px; }
                .greeting { font-size: 16px; color: #e2e8f0; margin-bottom: 12px; }
                .route-summary { background-color: #0f172a; border-radius: 8px; padding: 16px 20px; margin-bottom: 24px; text-align: center; border: 1px solid #334155; }
                .route-codes { font-size: 22px; font-weight: 800; color: #818cf8; letter-spacing: 1px; }
                .route-names { font-size: 13px; color: #94a3b8; margin-top: 4px; }
                .meta-tags { margin-top: 10px; display: inline-flex; gap: 8px; font-size: 11px; font-weight: 700; }
                .tag { background-color: #1e293b; padding: 3px 10px; border-radius: 9999px; color: #cbd5e1; border: 1px solid #334155; }
                .btn-container { text-align: center; margin: 26px 0 20px; display: flex; flex-wrap: wrap; justify-content: center; gap: 10px; }
                .button-cal { background-color: #2563eb; color: #ffffff !important; padding: 12px 20px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 13px; display: inline-block; box-shadow: 0 4px 12px rgba(37,99,235,0.3); }
                .button-live { background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff !important; padding: 12px 20px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 13px; display: inline-block; box-shadow: 0 4px 12px rgba(99,102,241,0.3); }
                .checklist-card { background-color: #0f172a; border: 1px solid #334155; border-radius: 8px; padding: 18px 20px; margin-top: 24px; }
                .checklist-title { font-size: 13px; font-weight: 800; color: #38bdf8; text-transform: uppercase; letter-spacing: 0.5px; margin: 0 0 10px 0; }
                .checklist-table { width: 100%%; font-size: 12.5px; color: #cbd5e1; line-height: 1.6; }
                .footer { background-color: #0f172a; padding: 18px 24px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <h1>🚆 RailTrack Journey Itinerary</h1>
                  <p>Your Confirmed Travel Memo & Schedule</p>
                </div>
                <div class="content">
                  <div class="greeting">Hello %s,</div>
                  <div style="font-size: 13px; color: #94a3b8; margin-bottom: 20px;">
                    Here is your travel itinerary from <strong>%s</strong> to <strong>%s</strong>%s.
                  </div>

                  <div class="route-summary">
                    <div class="route-codes">%s ➔ %s</div>
                    <div class="route-names">%s to %s</div>
                    <div class="meta-tags">
                      <span class="tag">⏱️ Total: %s</span>
                      <span class="tag">%s</span>
                      %s
                    </div>
                  </div>

                  <h3 style="font-size: 14px; font-weight: 700; color: #cbd5e1; margin-bottom: 12px; text-transform: uppercase; letter-spacing: 0.5px;">Train Schedule Details</h3>
                  %s

                  <div class="btn-container">
                    <a href="%s" class="button-cal" target="_blank">📅 Add to Google Calendar</a>
                    <a href="%s" class="button-live" target="_blank">🚆 Track Train Live on RailTrack</a>
                  </div>

                  <!-- Mandatory Traveler Checklist -->
                  <div class="checklist-card">
                    <div class="checklist-title">🧳 Mandatory Journey Checklist — Items You Must Carry</div>
                    <table class="checklist-table">
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Valid Government Photo ID:</strong> Original Aadhaar Card, Voter ID, Driving License, or Passport (strictly required by TTE).</td>
                      </tr>
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Ticket / E-Reservation Slip (ERS):</strong> Digital copy on mobile (IRCTC app / SMS confirmation) or printed copy.</td>
                      </tr>
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Mobile Charger & Power Bank:</strong> Critical for continuous battery backup and offline journey access.</td>
                      </tr>
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Personal Medications & First-Aid:</strong> Motion sickness, headache, prescription medicines, and disinfectant wipes.</td>
                      </tr>
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Water Bottle & Quick Snacks:</strong> Stay hydrated and keep light snacks handy during intermediate station layovers.</td>
                      </tr>
                      <tr>
                        <td style="padding: 3px 6px 3px 0; vertical-align: top; width: 22px; color: #38bdf8; font-weight: bold;">☑</td>
                        <td style="padding: 3px 0;"><strong>Luggage Chain & Padlock:</strong> Recommended for securing bags under lower berths on overnight expresses.</td>
                      </tr>
                    </table>
                  </div>

                  <div style="background-color: #0f172a; border-radius: 6px; padding: 14px 18px; font-size: 12px; color: #64748b; line-height: 1.5; margin-top: 20px;">
                    💡 <strong>Traveler Reminder:</strong> Confirm live platform numbers and train delays before heading to the station. Reach the platform at least 20 minutes before scheduled departure.
                  </div>
                </div>
                <div class="footer">
                  Generated by RailTrack India • Live Train Telemetry & Intelligence<br/>
                  © 2026 RailTrack India • All Rights Reserved
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                recipientName != null ? recipientName : "Passenger",
                journey.originStationName(),
                journey.destinationStationName(),
                travelDate != null && !travelDate.isBlank() ? " scheduled for " + travelDate : "",
                origin,
                dest,
                journey.originStationName(),
                journey.destinationStationName(),
                durationStr,
                journey.direct() ? "Direct Route" : "Connecting Route",
                travelDate != null && !travelDate.isBlank() ? "<span class=\"tag\">📅 " + travelDate + "</span>" : "",
                legsHtml.toString(),
                gCalUrl,
                trackUrl
            );

        return sendEmail(toEmail, recipientName, subject, htmlContent);
    }

    /**
     * Sends the weekly curated rail blog digest using table-based, 100% inline-styled HTML
     * so Gmail Mobile/Web, Outlook, and Apple Mail render cover stories, tips, and links reliably.
     */
    public boolean sendWeeklyBlogDigestEmail(
            String toEmail,
            String username,
            BlogDigestRotatorService.WeeklyDigestBundle digest) {

        if (digest == null || digest.spotlight() == null) return false;

        var spotlight = digest.spotlight();
        String subject = "📰 RailTrack Weekly #%d: %s".formatted(
                digest.editionNumber(),
                spotlight.title()
        );

        String baseUrl = resolvePublicFrontendUrl();
        String spotlightSlug = spotlight.slug() != null ? spotlight.slug().trim() : "";
        String spotlightUrl = baseUrl + "/blogs/" + spotlightSlug;
        String blogsIndexUrl = baseUrl + "/blogs";
        String exploreUrl = baseUrl + "/explore";
        String stationsUrl = baseUrl + "/stations";

        String spotlightCoverUrl = resolveAssetUrl(baseUrl, spotlight.coverImage());
        String spotlightCoverHtml = "";
        if (spotlightCoverUrl != null) {
            spotlightCoverHtml = "<a href=\"" + escapeHtml(spotlightUrl) + "\" target=\"_blank\" style=\"display:block;text-decoration:none;margin-bottom:14px;\">"
                    + "<img src=\"" + escapeHtml(spotlightCoverUrl) + "\" alt=\"" + escapeHtml(spotlight.title())
                    + "\" width=\"520\" style=\"display:block;width:100%;max-width:100%;height:auto;max-height:240px;object-fit:cover;border-radius:8px;border:1px solid #334155;\"/>"
                    + "</a>";
        }

        String spotlightTrainHintHtml = "";
        if (spotlight.relatedTrains() != null && !spotlight.relatedTrains().isEmpty()) {
            var rt = spotlight.relatedTrains().get(0);
            if (rt != null && rt.trainName() != null && !rt.trainName().isBlank()) {
                spotlightTrainHintHtml = "<div style=\"margin:0 0 14px 0;padding:8px 10px;background-color:#172554;border-radius:6px;border:1px solid #1e40af;font-size:12px;color:#93c5fd;line-height:1.4;\">"
                        + "🚆 <strong style=\"color:#ffffff;\">Featured Rail Link:</strong> "
                        + escapeHtml(rt.trainNumber()) + " " + escapeHtml(rt.trainName())
                        + (rt.route() != null && !rt.route().isBlank() ? " &bull; " + escapeHtml(rt.route()) : "")
                        + "</div>";
            }
        }

        StringBuilder secondariesHtml = new StringBuilder();
        if (digest.secondaries() != null) {
            for (var article : digest.secondaries()) {
                String articleSlug = article.slug() != null ? article.slug().trim() : "";
                String articleUrl = baseUrl + "/blogs/" + articleSlug;
                String artCoverUrl = resolveAssetUrl(baseUrl, article.coverImage());
                String catLabel = escapeHtml(article.category() != null ? article.category() : "Explore");
                String artTitle = escapeHtml(article.title() != null ? article.title() : "Featured Story");
                String artSub = escapeHtml(article.subtitle() != null ? article.subtitle() : "");
                int readMins = article.readTimeMinutes() != null ? article.readTimeMinutes() : 5;

                secondariesHtml.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" bgcolor=\"#0f172a\" style=\"width:100%;background-color:#0f172a;border:1px solid #334155;border-radius:10px;margin-bottom:14px;\">");
                if (artCoverUrl != null) {
                    secondariesHtml.append("<tr><td style=\"padding:14px 14px 0 14px;\">")
                            .append("<a href=\"").append(escapeHtml(articleUrl)).append("\" target=\"_blank\" style=\"display:block;text-decoration:none;\">")
                            .append("<img src=\"").append(escapeHtml(artCoverUrl)).append("\" alt=\"").append(artTitle)
                            .append("\" width=\"520\" style=\"display:block;width:100%;max-width:100%;height:auto;max-height:170px;object-fit:cover;border-radius:8px;border:1px solid #1e293b;\"/>")
                            .append("</a></td></tr>");
                }
                secondariesHtml.append("<tr><td style=\"padding:14px;\">")
                        .append("<div style=\"margin:0 0 8px 0;\"><span style=\"display:inline-block;background-color:#4f46e5;color:#ffffff;font-size:10px;font-weight:700;padding:3px 9px;border-radius:4px;text-transform:uppercase;letter-spacing:0.5px;\">")
                        .append(catLabel).append("</span></div>")
                        .append("<h4 style=\"margin:0 0 6px 0;font-size:16px;font-weight:700;line-height:1.35;color:#f8fafc;\">")
                        .append("<a href=\"").append(escapeHtml(articleUrl)).append("\" target=\"_blank\" style=\"color:#f8fafc;text-decoration:none;\">").append(artTitle).append("</a>")
                        .append("</h4>")
                        .append("<p style=\"margin:0 0 12px 0;font-size:13px;color:#cbd5e1;line-height:1.5;\">").append(artSub).append("</p>")
                        .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
                        .append("<td style=\"font-size:12px;color:#94a3b8;vertical-align:middle;\">⏱️ ").append(readMins).append(" min read</td>")
                        .append("<td align=\"right\" style=\"vertical-align:middle;\">")
                        .append("<a href=\"").append(escapeHtml(articleUrl)).append("\" target=\"_blank\" style=\"display:inline-block;background-color:#312e81;color:#e0e7ff;border:1px solid #4f46e5;font-size:12px;font-weight:700;padding:6px 12px;border-radius:6px;text-decoration:none;\">Read story &rarr;</a>")
                        .append("</td></tr></table>")
                        .append("</td></tr></table>");
            }
        }

        String displayName = escapeHtml(username != null && !username.isBlank() ? username : "Passenger");
        String spotlightCat = escapeHtml(spotlight.category() != null ? spotlight.category() : "Cover Story");
        String spotlightTitle = escapeHtml(spotlight.title() != null ? spotlight.title() : "Weekly Rail Feature");
        String spotlightSub = escapeHtml(spotlight.subtitle() != null ? spotlight.subtitle() : "");
        int spotlightMins = spotlight.readTimeMinutes() != null ? spotlight.readTimeMinutes() : 5;
        String spotlightAuthor = escapeHtml(spotlight.author() != null ? spotlight.author() : "RailTrack Editorial");
        String tipHtml = formatTipHtml(digest.travelerTip());

        String htmlContent = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <meta name="color-scheme" content="dark">
              <title>RailTrack Weekly Gazette</title>
            </head>
            <body bgcolor="#0b1120" style="margin:0;padding:0;background-color:#0b1120;color:#f8fafc;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;-webkit-text-size-adjust:100%;">
              <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" bgcolor="#0b1120" style="width:100%;background-color:#0b1120;">
                <tr>
                  <td align="center" style="padding:14px 8px;">
                    <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" bgcolor="#1e293b" style="width:100%;max-width:600px;background-color:#1e293b;border:1px solid #334155;border-radius:14px;overflow:hidden;">
                      <!-- Header -->
                      <tr>
                        <td align="center" bgcolor="#1e1b4b" style="background-color:#1e1b4b;padding:26px 20px;border-bottom:2px solid #4f46e5;">
                          <div style="font-size:11px;font-weight:800;letter-spacing:1.8px;text-transform:uppercase;color:#a5b4fc;margin:0 0 6px 0;">
                            RAILTRACK WEEKLY GAZETTE &bull; ISSUE #{{EDITION}}
                          </div>
                          <h1 style="margin:0;color:#ffffff;font-size:23px;font-weight:800;line-height:1.25;">
                            🚆 Stories Along the Tracks
                          </h1>
                        </td>
                      </tr>

                      <!-- Body Content -->
                      <tr>
                        <td style="padding:22px 16px;">
                          <p style="margin:0 0 18px 0;font-size:15px;color:#e2e8f0;line-height:1.55;">
                            Hello <strong style="color:#ffffff;">{{USERNAME}}</strong>, here is your curated selection of rail journeys, scenic routes, and travel stories for the week:
                          </p>

                          <!-- Cover Story Card -->
                          <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" bgcolor="#0f172a" style="width:100%;background-color:#0f172a;border:1px solid #4338ca;border-radius:12px;margin-bottom:24px;">
                            <tr>
                              <td style="padding:16px;">
                                {{SPOTLIGHT_COVER}}
                                <div style="margin:0 0 10px 0;">
                                  <span style="display:inline-block;background-color:#4338ca;color:#e0e7ff;font-size:10px;font-weight:800;padding:4px 9px;border-radius:4px;text-transform:uppercase;letter-spacing:0.6px;">
                                    {{SPOTLIGHT_CATEGORY}}
                                  </span>
                                </div>
                                <h2 style="margin:0 0 8px 0;font-size:20px;font-weight:800;line-height:1.3;color:#ffffff;">
                                  <a href="{{SPOTLIGHT_URL}}" target="_blank" style="color:#ffffff;text-decoration:none;">{{SPOTLIGHT_TITLE}}</a>
                                </h2>
                                <p style="margin:0 0 12px 0;font-size:13px;color:#cbd5e1;line-height:1.55;">
                                  {{SPOTLIGHT_SUBTITLE}}
                                </p>
                                {{SPOTLIGHT_TRAIN_HINT}}
                                <div style="font-size:12px;color:#94a3b8;margin:0 0 16px 0;">
                                  ⏱️ {{SPOTLIGHT_MINS}} min read &bull; By {{SPOTLIGHT_AUTHOR}}
                                </div>
                                <table role="presentation" cellpadding="0" cellspacing="0" border="0">
                                  <tr>
                                    <td bgcolor="#4f46e5" style="background-color:#4f46e5;border-radius:8px;">
                                      <a href="{{SPOTLIGHT_URL}}" target="_blank" style="display:inline-block;padding:12px 22px;font-size:13px;font-weight:700;color:#ffffff;text-decoration:none;">
                                        Read Full Story &rarr;
                                      </a>
                                    </td>
                                  </tr>
                                </table>
                              </td>
                            </tr>
                          </table>

                          <!-- More Stories Header -->
                          <div style="font-size:12px;font-weight:800;text-transform:uppercase;letter-spacing:1px;color:#94a3b8;margin:0 0 12px 0;">
                            MORE STORIES IN THIS ISSUE
                          </div>

                          {{SECONDARIES_HTML}}

                          <!-- Rail Traveler Tip Box -->
                          <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" bgcolor="#172554" style="width:100%;background-color:#172554;border-left:4px solid #3b82f6;border-radius:8px;margin-top:10px;">
                            <tr>
                              <td style="padding:14px 16px;font-size:13px;color:#dbeafe;line-height:1.55;">
                                <div style="font-size:13px;font-weight:800;color:#93c5fd;margin:0 0 6px 0;">
                                  💡 Rail Traveler Tip of the Week
                                </div>
                                {{TIP_HTML}}
                              </td>
                            </tr>
                          </table>
                        </td>
                      </tr>

                      <!-- Footer -->
                      <tr>
                        <td align="center" bgcolor="#0f172a" style="background-color:#0f172a;padding:18px 16px;text-align:center;font-size:12px;color:#94a3b8;border-top:1px solid #334155;">
                          <div style="margin:0 0 10px 0;">
                            <a href="{{BLOGS_URL}}" target="_blank" style="color:#818cf8;text-decoration:none;font-weight:700;">All Rail Stories</a>
                            &nbsp;&bull;&nbsp;
                            <a href="{{EXPLORE_URL}}" target="_blank" style="color:#818cf8;text-decoration:none;font-weight:700;">Live Train Radar</a>
                            &nbsp;&bull;&nbsp;
                            <a href="{{STATIONS_URL}}" target="_blank" style="color:#818cf8;text-decoration:none;font-weight:700;">Station Boards</a>
                          </div>
                          <div style="color:#64748b;font-size:11px;">
                            Curated with ❤️ by RailTrack India &bull; Live Train Intelligence<br/>
                            &copy; 2026 RailTrack India. All rights reserved.
                          </div>
                        </td>
                      </tr>
                    </table>
                  </td>
                </tr>
              </table>
            </body>
            </html>
            """
            .replace("{{EDITION}}", String.valueOf(digest.editionNumber()))
            .replace("{{USERNAME}}", displayName)
            .replace("{{SPOTLIGHT_COVER}}", spotlightCoverHtml)
            .replace("{{SPOTLIGHT_CATEGORY}}", spotlightCat)
            .replace("{{SPOTLIGHT_URL}}", escapeHtml(spotlightUrl))
            .replace("{{SPOTLIGHT_TITLE}}", spotlightTitle)
            .replace("{{SPOTLIGHT_SUBTITLE}}", spotlightSub)
            .replace("{{SPOTLIGHT_TRAIN_HINT}}", spotlightTrainHintHtml)
            .replace("{{SPOTLIGHT_MINS}}", String.valueOf(spotlightMins))
            .replace("{{SPOTLIGHT_AUTHOR}}", spotlightAuthor)
            .replace("{{SECONDARIES_HTML}}", secondariesHtml.toString())
            .replace("{{TIP_HTML}}", tipHtml)
            .replace("{{BLOGS_URL}}", escapeHtml(blogsIndexUrl))
            .replace("{{EXPLORE_URL}}", escapeHtml(exploreUrl))
            .replace("{{STATIONS_URL}}", escapeHtml(stationsUrl));

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends an automated Travel Day Morning Reminder.
     */
    public boolean sendTravelDayReminderEmail(
            String toEmail,
            String username,
            String pnr,
            String trainNumber,
            String trainName,
            java.time.LocalDate travelDate,
            String liveLocation,
            Integer delayMinutes) {

        String trainLabel = (trainName != null && !trainName.isBlank()) ? trainName : "Express";
        String subject = "🚆 Travel Day Reminder: Your train %s (%s) is scheduled for today!".formatted(trainNumber, trainLabel);

        String baseUrl = resolvePublicFrontendUrl();
        String trackUrl = baseUrl + "/trains/" + trainNumber;
        String stationsUrl = baseUrl + "/stations";

        String delayText = (delayMinutes != null && delayMinutes > 0)
                ? "<span style=\"color: #f87171; font-weight: 700;\">Running " + delayMinutes + " mins late</span>"
                : "<span style=\"color: #34d399; font-weight: 700;\">Expected On-Time</span>";

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0f172a; color: #f8fafc; margin: 0; padding: 24px; }
                .container { max-width: 580px; margin: 0 auto; background-color: #1e293b; border-radius: 12px; border: 1px solid #334155; overflow: hidden; }
                .header { background: linear-gradient(135deg, #0284c7 0%%, #2563eb 100%%); padding: 28px 24px; text-align: center; }
                .header-tag { font-size: 11px; font-weight: 800; letter-spacing: 2px; text-transform: uppercase; color: #bae6fd; margin-bottom: 4px; }
                .header h1 { margin: 0; color: #ffffff; font-size: 24px; font-weight: 800; }
                .content { padding: 30px 24px; }
                .greeting { font-size: 16px; color: #f8fafc; font-weight: 700; margin-bottom: 12px; }
                .reminder-box { background-color: #0f172a; border: 1px solid #0284c7; border-radius: 10px; padding: 20px; margin-bottom: 24px; }
                .table-row { display: flex; justify-content: space-between; padding: 8px 0; border-bottom: 1px solid #1e293b; font-size: 13px; }
                .table-label { color: #94a3b8; font-weight: 500; }
                .table-val { color: #f8fafc; font-weight: 700; }
                .pnr-badge { background-color: #1e1b4b; border: 1px solid #4f46e5; color: #a5b4fc; font-family: monospace; font-size: 14px; font-weight: 800; padding: 2px 8px; border-radius: 6px; letter-spacing: 1px; }
                .btn-group { display: flex; gap: 10px; margin: 24px 0 16px; }
                .btn-primary { background: linear-gradient(135deg, #0284c7 0%%, #2563eb 100%%); color: #ffffff !important; padding: 12px 20px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 13px; text-align: center; flex: 1; }
                .btn-secondary { background-color: #1e293b; border: 1px solid #475569; color: #e2e8f0 !important; padding: 12px 20px; text-decoration: none; border-radius: 8px; font-weight: 700; font-size: 13px; text-align: center; flex: 1; }
                .checklist { background-color: #0f172a; border-radius: 8px; padding: 16px; border: 1px solid #334155; font-size: 12px; color: #94a3b8; line-height: 1.6; }
                .footer { background-color: #0f172a; padding: 18px 24px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="header-tag">TRAVEL DAY REMINDER</div>
                  <h1>🚆 Your Journey is Today!</h1>
                </div>
                <div class="content">
                  <div class="greeting">Good morning %s! 🌅</div>
                  <p style="font-size: 13px; color: #94a3b8; margin: 0 0 20px 0; line-height: 1.5;">
                    This is a reminder that your train journey on <strong>Train %s (%s)</strong> is scheduled for today (%s).
                  </p>

                  <div class="reminder-box">
                    <div class="table-row">
                      <span class="table-label">PNR Number:</span>
                      <span class="pnr-badge">%s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Train:</span>
                      <span class="table-val">%s - %s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Expected Status:</span>
                      <span>%s</span>
                    </div>
                    <div class="table-row" style="border-bottom: none;">
                      <span class="table-label">Live Telemetry:</span>
                      <span class="table-val" style="color: #38bdf8;">%s</span>
                    </div>
                  </div>

                  <div class="btn-group">
                    <a href="%s" class="btn-primary">Track Train Live</a>
                    <a href="%s" class="btn-secondary">Station Platform Board</a>
                  </div>

                  <div class="checklist">
                    <strong style="color: #e2e8f0;">✈️ Pre-Departure Checklist:</strong><br/>
                    &bull; Keep a valid original Government ID proof (Aadhaar, Voter ID, Passport, DL).<br/>
                    &bull; Arrive at your boarding station at least 30-45 minutes before departure.<br/>
                    &bull; Re-check the station display boards as platform allocations may dynamically shift.
                  </div>
                </div>
                <div class="footer">
                  Have a pleasant and safe journey!<br/>
                  &copy; 2026 RailTrack India &bull; Live Train Telemetry & Travel Assistance
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                username != null ? username : "Passenger",
                trainNumber,
                trainLabel,
                travelDate != null ? travelDate.toString() : "Today",
                pnr,
                trainNumber,
                trainLabel,
                delayText,
                liveLocation != null && !liveLocation.isBlank() ? liveLocation : "Telemetry live on RailTrack",
                trackUrl,
                stationsUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends an urgent Station Approaching & Wake-Up alarm email via Brevo.
     */
    public boolean sendStationApproachingAlarmEmail(
            String toEmail,
            String username,
            String trainNumber,
            String trainName,
            String stationCode,
            String stationName,
            Integer etaMinutes,
            Integer distanceKm,
            String platform) {
        return sendStationApproachingAlarmEmail(toEmail, username, trainNumber, trainName, stationCode, stationName, etaMinutes, distanceKm, platform, null);
    }

    public boolean sendStationApproachingAlarmEmail(
            String toEmail,
            String username,
            String trainNumber,
            String trainName,
            String stationCode,
            String stationName,
            Integer etaMinutes,
            Integer distanceKm,
            String platform,
            String action) {

        if (toEmail == null || toEmail.isBlank()) {
            return false;
        }

        String trainLabel = (trainName != null && !trainName.isBlank()) ? trainName : "Express";
        String stationLabel = (stationName != null && !stationName.isBlank()) ? stationName : stationCode;
        String etaText = (etaMinutes != null && etaMinutes > 0) ? etaMinutes + " minutes" : "Very soon (under 15 mins)";
        String distText = (distanceKm != null && distanceKm > 0) ? distanceKm + " km away" : "Approaching outer limits";
        String platformText = (platform != null && !platform.isBlank()) ? "Platform " + platform : "Check Station Indicators";

        String act = action != null ? action.trim().toUpperCase() : "APPROACHING";

        String badgeText;
        String subject;
        String bannerHeadline;
        String bannerSubline;
        String headerGradient;
        String bannerBgStyle;
        String bannerTextColor;

        if (act.equals("AWAKE") || act.equals("DISMISS") || act.equals("STOP")) {
            badgeText = "✅ PASSENGER AWAKE • ALARM STOPPED";
            subject = "✅ WAKE-UP CONFIRMED: Passenger Awake for Train " + trainNumber + " at " + stationLabel + " (" + stationCode + ")";
            bannerHeadline = "Passenger Awake Confirmed • Train " + trainNumber + " (" + trainLabel + ")";
            bannerSubline = "You acknowledged and stopped the wake-up alarm for " + stationLabel + ". Have a pleasant and safe journey!";
            headerGradient = "background: linear-gradient(135deg, #064e3b 0%, #065f46 50%, #047857 100%);";
            bannerBgStyle = "background: rgba(16, 185, 129, 0.15); border: 1px solid rgba(16, 185, 129, 0.4);";
            bannerTextColor = "#6ee7b7";
        } else if (act.equals("SNOOZE_5M") || act.equals("SNOOZE")) {
            badgeText = "⏰ 5-MINUTE SNOOZE ACTIVE";
            subject = "⏰ ALARM SNOOZED: 5-Minute Snooze Active for Train " + trainNumber + " at " + stationLabel + " (" + stationCode + ")";
            bannerHeadline = "Alarm Snoozed for 5 Minutes • Train " + trainNumber + " (" + trainLabel + ")";
            bannerSubline = "Your alarm has been snoozed and will sound again in 5 minutes for " + stationLabel + " (" + platformText + ").";
            headerGradient = "background: linear-gradient(135deg, #78350f 0%, #92400e 50%, #b45309 100%);";
            bannerBgStyle = "background: rgba(245, 158, 11, 0.15); border: 1px solid rgba(245, 158, 11, 0.4);";
            bannerTextColor = "#fde047";
        } else if (act.equals("SNOOZE_ARRIVAL_5M") || act.equals("ARRIVAL_BUFFER")) {
            badgeText = "⏰ FINAL ARRIVAL BUFFER (5M) ACTIVE";
            subject = "⏰ FINAL ARRIVAL SNOOZE: 5m Warning Active for Train " + trainNumber + " at " + stationLabel + " (" + stationCode + ")";
            bannerHeadline = "Snoozed until 5 Minutes Before Train Arrival • Train " + trainNumber + " (" + trainLabel + ")";
            bannerSubline = "Alarm will ring dynamically 5 minutes before train pulls into " + stationLabel + " (" + platformText + ").";
            headerGradient = "background: linear-gradient(135deg, #312e81 0%, #3730a3 50%, #4338ca 100%);";
            bannerBgStyle = "background: rgba(99, 102, 241, 0.15); border: 1px solid rgba(99, 102, 241, 0.4);";
            bannerTextColor = "#a5b4fc";
        } else {
            badgeText = "⏰ WAKE-UP CALL • ARRIVAL IMMINENT";
            subject = "🚨 WAKE-UP ALARM: Train " + trainNumber + " is approaching " + stationLabel + " (" + stationCode + ") in ~" + etaText + "!";
            bannerHeadline = "Train " + trainNumber + " (" + trainLabel + ") is arriving in ~" + etaText + "!";
            bannerSubline = "Distance remaining: " + distText + " • Expected Platform: " + platformText;
            headerGradient = "background: linear-gradient(135deg, #7f1d1d 0%, #991b1b 50%, #b91c1c 100%);";
            bannerBgStyle = "background: rgba(239, 68, 68, 0.15); border: 1px solid rgba(239, 68, 68, 0.4);";
            bannerTextColor = "#fca5a5";
        }

        String publicBaseUrl = resolvePublicFrontendUrl();
        String trackUrl = publicBaseUrl + "/trains/" + trainNumber;
        String stationUrl = publicBaseUrl + "/stations/" + stationCode;

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 12px 6px; }
                .container { max-width: 620px; width: 100%%; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 2px solid #ef4444; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(239, 68, 68, 0.35); }
                .header { %s padding: 24px 18px; text-align: center; }
                .badge { display: inline-block; padding: 6px 14px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: rgba(0, 0, 0, 0.4); color: #fef08a; border: 1px solid rgba(254, 240, 138, 0.4); margin-bottom: 10px; }
                .title { margin: 0; font-size: 24px; font-weight: 900; color: #ffffff; letter-spacing: -0.02em; }
                .content { padding: 20px 16px; }
                .urgent-banner { %s border-radius: 12px; padding: 14px 16px; margin-bottom: 20px; text-align: center; }
                .card { background: #1e293b; border-radius: 14px; padding: 16px 18px; margin: 16px 0; border: 1px solid #334155; }
                .table-row { display: flex; justify-content: space-between; padding: 9px 0; border-bottom: 1px solid #334155; font-size: 13px; }
                .table-label { color: #94a3b8; font-weight: 500; }
                .table-val { color: #ffffff; font-weight: 700; text-align: right; }
                .btn-group { display: flex; gap: 10px; margin: 20px 0 10px 0; }
                .btn-primary { flex: 1; display: block; text-align: center; background: #dc2626; color: #ffffff; padding: 12px 14px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 13px; }
                .btn-secondary { flex: 1; display: block; text-align: center; background: #1e293b; color: #cbd5e1; padding: 12px 14px; border-radius: 10px; font-weight: 700; text-decoration: none; font-size: 13px; border: 1px solid #475569; }
                .checklist-box { background: rgba(245, 158, 11, 0.08); border: 1px dashed rgba(245, 158, 11, 0.4); border-radius: 12px; padding: 16px; margin-top: 20px; font-size: 13px; color: #fbbf24; line-height: 1.6; }
                .footer { padding: 18px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">%s</div>
                  <h1 class="title">Approaching %s</h1>
                </div>
                <div class="content">
                  <div class="urgent-banner">
                    <strong style="color: %s; font-size: 16px;">%s</strong><br/>
                    <span style="font-size: 12px; color: #f1f5f9;">%s</span>
                  </div>

                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0; line-height: 1.6;">
                    Hello %s, your station alert status has been recorded. Review your station details and travel action checklists below.
                  </p>

                  <div class="card">
                    <div class="table-row">
                      <span class="table-label">Station:</span>
                      <span class="table-val" style="color: #f87171;">%s (%s)</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Train:</span>
                      <span class="table-val">%s - %s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Estimated Time:</span>
                      <span class="table-val" style="color: #fde047;">~%s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Distance:</span>
                      <span class="table-val">%s</span>
                    </div>
                    <div class="table-row" style="border-bottom: none;">
                      <span class="table-label">Assigned Platform:</span>
                      <span class="table-val" style="color: #38bdf8;">%s</span>
                    </div>
                  </div>

                  <div class="btn-group">
                    <a href="%s" class="btn-primary">View Live Train Coordinates</a>
                    <a href="%s" class="btn-secondary">Station Live Board</a>
                  </div>

                  <div class="checklist-box">
                    <div style="font-weight: 800; font-size: 14px; color: #fde047; margin-bottom: 10px;">
                      📋 Station Journey Action Checklists
                    </div>

                    <div style="margin-bottom: 14px; padding-bottom: 12px; border-bottom: 1px solid rgba(245, 158, 11, 0.25);">
                      <strong style="color: #67e8f9; font-size: 13px;">🎒 Onboarding Checklist (If Boarding Here):</strong><br/>
                      &bull; Check platform electronic coach indicator displays for coach position.<br/>
                      &bull; Keep Government ID &amp; IRCTC ticket / PNR ready for TTE inspection.<br/>
                      &bull; Verify train number &amp; coach (e.g. S4, B2, A1) before boarding.<br/>
                      &bull; Keep water, essential medicines, and tickets in easy reach.
                    </div>

                    <div>
                      <strong style="color: #fca5a5; font-size: 13px;">🧳 Deboarding Checklist (If Deboarding Here):</strong><br/>
                      &bull; Check under the berth and charging pockets for bags, shoes, and chargers.<br/>
                      &bull; Collect personal electronics, phone, wallet/purse, and glasses.<br/>
                      &bull; Verify total luggage count before heading to the coach door.<br/>
                      &bull; Move toward the coach vestibule safely only after the train slows down.
                    </div>
                  </div>
                </div>
                <div class="footer">
                  Safe travels &bull; Automated Night Alarm by RailTrack Telemetry
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                headerGradient,
                bannerBgStyle,
                badgeText,
                stationLabel,
                bannerTextColor,
                bannerHeadline,
                bannerSubline,
                username != null && !username.isBlank() ? username : "Passenger",
                stationLabel,
                stationCode,
                trainNumber,
                trainLabel,
                etaText,
                distText,
                platformText,
                trackUrl,
                stationUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a real-time Station Live Board Timetable snapshot via Brevo.
     */
    public boolean sendStationBoardSnapshotEmail(
            String toEmail,
            String username,
            com.example.railtracker.dto.LiveStationBoardResponse boardData) {

        if (toEmail == null || toEmail.isBlank() || boardData == null || boardData.station() == null) {
            return false;
        }

        String stationCode = boardData.station().code();
        String stationName = boardData.station().name() != null ? boardData.station().name() : stationCode;
        Integer hours = boardData.window() != null && boardData.window().hours() != null ? boardData.window().hours() : 4;
        String windowText = (boardData.window() != null && boardData.window().from() != null && boardData.window().to() != null)
                ? boardData.window().from() + " - " + boardData.window().to()
                : "Next " + hours + " Hours";

        String subject = "📊 Station Live Board: " + stationName + " (" + stationCode + ") - Next " + hours + " Hours";
        String stationUrl = resolvePublicFrontendUrl() + "/stations?code=" + stationCode;

        StringBuilder tableRows = new StringBuilder();
        var trains = boardData.trains();
        int displayCount = trains != null ? Math.min(trains.size(), 20) : 0;

        if (trains == null || trains.isEmpty()) {
            tableRows.append("""
                <tr>
                  <td colspan="5" style="text-align: center; padding: 18px; color: #94a3b8; font-style: italic;">
                    No trains scheduled in this %d-hour window.
                  </td>
                </tr>
            """.formatted(hours));
        } else {
            for (int i = 0; i < displayCount; i++) {
                var t = trains.get(i);
                String trainNum = t.trainNumber() != null ? t.trainNumber() : "---";
                String trainName = t.trainName() != null ? t.trainName() : "Express";
                String src = t.source() != null && t.source().code() != null ? t.source().code() : "";
                String dest = t.destination() != null && t.destination().code() != null ? t.destination().code() : "";
                String route = (!src.isBlank() && !dest.isBlank()) ? src + " &rarr; " + dest : "En Route";

                String rawSch = t.scheduledArrival() != null ? t.scheduledArrival() : (t.scheduledDeparture() != null ? t.scheduledDeparture() : "--:--");
                String rawExp = t.expectedArrival() != null ? t.expectedArrival() : (t.expectedDeparture() != null ? t.expectedDeparture() : rawSch);

                String schTime = formatTimeStringTo12Hour(rawSch);
                String expTime = formatTimeStringTo12Hour(rawExp);

                Integer delay = t.delayMinutes() != null ? t.delayMinutes() : 0;
                String timeDisplay;
                if (delay <= 0 || schTime.equalsIgnoreCase(expTime)) {
                    timeDisplay = "<strong style=\"color: #38bdf8; font-size: 12px; white-space: nowrap;\">" + expTime + "</strong>";
                } else {
                    timeDisplay = "<span style=\"color: #94a3b8; text-decoration: line-through; font-size: 10px; white-space: nowrap;\">" + schTime + "</span><br/>"
                                + "<strong style=\"color: #f87171; font-size: 12px; white-space: nowrap;\">" + expTime + "</strong>";
                }

                String delayBadge;
                if (delay <= 0) {
                    delayBadge = "<span style=\"display: inline-block; padding: 2px 6px; border-radius: 6px; background: rgba(16, 185, 129, 0.15); color: #34d399; font-weight: 700; font-size: 11px; white-space: nowrap;\">✓ On Time</span>";
                } else if (delay < 30) {
                    delayBadge = "<span style=\"display: inline-block; padding: 2px 6px; border-radius: 6px; background: rgba(245, 158, 11, 0.15); color: #fbbf24; font-weight: 700; font-size: 11px; white-space: nowrap;\">+" + delay + "m Late</span>";
                } else {
                    delayBadge = "<span style=\"display: inline-block; padding: 2px 6px; border-radius: 6px; background: rgba(239, 68, 68, 0.15); color: #f87171; font-weight: 700; font-size: 11px; white-space: nowrap;\">+" + delay + "m Late</span>";
                }

                String pf = (t.platform() != null && !t.platform().isBlank() && !t.platform().equalsIgnoreCase("null") && !t.platform().equalsIgnoreCase("undefined")) ? "PF " + t.platform() : "TBD";

                tableRows.append("""
                    <tr style="border-bottom: 1px solid #1e293b;">
                      <td style="padding: 10px 8px; font-weight: 700; color: #f1f5f9;">
                        %s<br/><span style="font-size: 11px; color: #94a3b8; font-weight: 500;">%s</span>
                      </td>
                      <td style="padding: 10px 8px; font-size: 11px; color: #cbd5e1; font-weight: 600; white-space: nowrap;">%s</td>
                      <td style="padding: 10px 8px; font-family: monospace; font-size: 12px; color: #e2e8f0; white-space: nowrap;">
                        %s
                      </td>
                      <td style="padding: 10px 8px; font-size: 12px; white-space: nowrap;">%s</td>
                      <td style="padding: 10px 8px; text-align: center; white-space: nowrap;">
                        <span style="display: inline-block; padding: 3px 8px; border-radius: 6px; background: #0f172a; border: 1px solid #38bdf8; color: #38bdf8; font-weight: 800; font-size: 11px; white-space: nowrap;">
                          %s
                        </span>
                      </td>
                    </tr>
                """.formatted(trainNum, trainName, route, timeDisplay, delayBadge, pf));
            }
        }

        String recipient = (username != null && !username.isBlank()) ? username : "Passenger";

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 12px 6px; }
                .container { max-width: 680px; width: 100%%; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 1px solid #334155; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(0, 0, 0, 0.5); }
                .header { background: linear-gradient(135deg, #1e1b4b 0%%, #312e81 50%%, #4338ca 100%%); padding: 22px 16px; text-align: center; }
                .badge { display: inline-block; padding: 5px 12px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: rgba(0, 0, 0, 0.4); color: #a5b4fc; border: 1px solid rgba(165, 180, 252, 0.3); margin-bottom: 8px; }
                .title { margin: 0; font-size: 22px; font-weight: 900; color: #ffffff; }
                .subtitle { margin-top: 6px; font-size: 13px; color: #c7d2fe; }
                .content { padding: 16px 12px; }
                .meta-bar { display: flex; flex-wrap: wrap; gap: 8px; justify-content: space-between; align-items: center; background: #1e293b; border-radius: 12px; padding: 10px 14px; margin-bottom: 16px; font-size: 12px; border: 1px solid #334155; }
                .table-responsive { width: 100%%; overflow-x: auto; -webkit-overflow-scrolling: touch; margin-top: 10px; border-radius: 10px; }
                table { width: 100%%; min-width: 460px; border-collapse: collapse; font-size: 12px; }
                th { text-align: left; padding: 10px 8px; background: #1e293b; color: #94a3b8; font-weight: 700; font-size: 11px; text-transform: uppercase; letter-spacing: 0.05em; border-bottom: 2px solid #334155; white-space: nowrap; }
                .btn { display: block; text-align: center; background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff; padding: 12px 18px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 14px; margin-top: 20px; }
                .footer { padding: 16px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">📊 LIVE STATION DEPARTURE & ARRIVAL BOARD</div>
                  <h1 class="title">%s (%s)</h1>
                  <div class="subtitle">Live Timetable Snapshot &bull; %s</div>
                </div>
                <div class="content">
                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0;">
                    Hello %s, here is your requested live timetable snapshot for <strong>%s (%s)</strong>.
                  </p>

                  <div class="meta-bar">
                    <span><strong>Coverage Window:</strong> %s (%d Hours)</span>
                    <span style="color: #38bdf8; font-weight: 700;">Showing %d Upcoming Trains</span>
                  </div>

                  <div class="table-responsive">
                    <table>
                      <thead>
                        <tr>
                          <th>Train</th>
                          <th>Route</th>
                          <th>Sch / Exp</th>
                          <th>Status</th>
                          <th style="text-align: center;">Platform</th>
                        </tr>
                      </thead>
                      <tbody>
                        %s
                      </tbody>
                    </table>
                  </div>

                  <a href="%s" class="btn">View Real-Time Interactive Board</a>

                  <p style="font-size: 11px; color: #94a3b8; margin-top: 18px; text-align: center; line-height: 1.5;">
                    💡 <em>Note: Platform numbers are subject to dynamic station master operational changes. Please verify station audio announcements upon arrival.</em>
                  </p>
                </div>
                <div class="footer">
                  Automated Station Intelligence &bull; &copy; 2026 RailTrack Telemetry
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                stationName,
                stationCode,
                windowText,
                recipient,
                stationName,
                stationCode,
                windowText,
                hours,
                displayCount,
                tableRows.toString(),
                stationUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends an automated or test IRCTC Chart Preparation Notification email.
     */
    public boolean sendChartPreparationEmail(
            String toEmail,
            String username,
            String pnr,
            String trainNumber,
            String trainName,
            String chartType,
            String departureTime,
            String travelDate,
            String confirmationProbability) {

        String recipient = (username != null && !username.isBlank()) ? username : "Passenger";
        String effectiveTrainName = (trainName != null && !trainName.isBlank()) ? trainName : "Express";
        String effectiveChartType = (chartType != null && !chartType.isBlank()) ? chartType : "Chart 1 (First Reservation Chart)";
        String effectiveDep = (departureTime != null && !departureTime.isBlank()) ? departureTime : "Scheduled Time";
        String probText = (confirmationProbability != null && !confirmationProbability.isBlank()) ? confirmationProbability : "High / Confirmed";

        String subject = "📊 IRCTC %s Finalized: Train %s (%s) • PNR %s".formatted(
                effectiveChartType.contains("Chart 2") ? "Final Chart (Chart 2)" : "Chart 1",
                trainNumber,
                effectiveTrainName,
                pnr
        );

        String publicBase = resolvePublicFrontendUrl();
        String trackUrl = "%s/trains/%s".formatted(
                publicBase,
                trainNumber
        );

        String pnrUrl = "%s/pnr?pnr=%s".formatted(
                publicBase,
                pnr
        );

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 24px; }
                .container { max-width: 600px; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 1px solid #334155; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(0, 0, 0, 0.5); }
                .header { background: linear-gradient(135deg, #1e1b4b 0%%, #312e81 50%%, #4338ca 100%%); padding: 28px 24px; text-align: center; }
                .badge { display: inline-block; padding: 6px 14px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: rgba(0, 0, 0, 0.4); color: #a5b4fc; border: 1px solid rgba(165, 180, 252, 0.3); margin-bottom: 8px; }
                .title { margin: 0; font-size: 24px; font-weight: 900; color: #ffffff; }
                .subtitle { margin-top: 6px; font-size: 13px; color: #c7d2fe; }
                .content { padding: 24px; }
                .card { background: #1e293b; border-radius: 14px; padding: 18px; margin-bottom: 20px; border: 1px solid #334155; }
                .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-top: 10px; font-size: 13px; }
                .stat-box { background: #0b0f19; padding: 12px; border-radius: 10px; border: 1px solid #1e293b; }
                .stat-label { font-size: 11px; text-transform: uppercase; color: #94a3b8; font-weight: 700; margin-bottom: 4px; }
                .stat-value { font-size: 15px; font-weight: 800; color: #f8fafc; }
                .prob-tag { color: #34d399; font-weight: 800; }
                .btn { display: block; text-align: center; background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff; padding: 14px 20px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 14px; margin-top: 20px; }
                .tips { background: rgba(59, 130, 246, 0.1); border: 1px solid rgba(59, 130, 246, 0.2); border-radius: 12px; padding: 14px; margin-top: 20px; font-size: 12px; color: #bfdbfe; line-height: 1.6; }
                .footer { padding: 18px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">📊 IRCTC RESERVATION CHART ALERT</div>
                  <h1 class="title">%s PREPARED</h1>
                  <div class="subtitle">Train %s &bull; %s</div>
                </div>
                <div class="content">
                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0;">
                    Hello %s, Indian Railways has finalized <strong>%s</strong> for your upcoming journey on Train <strong>%s</strong>.
                  </p>

                  <div class="card">
                    <div style="font-size: 11px; font-weight: 800; text-transform: uppercase; color: #818cf8; letter-spacing: 0.05em; margin-bottom: 8px;">
                      JOURNEY & CHARTING DETAILS
                    </div>
                    <div class="grid">
                      <div class="stat-box">
                        <div class="stat-label">PNR Number</div>
                        <div class="stat-value" style="font-family: monospace; color: #a5b4fc;">%s</div>
                      </div>
                      <div class="stat-box">
                        <div class="stat-label">Travel Date & Time</div>
                        <div class="stat-value">%s (%s)</div>
                      </div>
                      <div class="stat-box">
                        <div class="stat-label">Chart Status</div>
                        <div class="stat-value" style="color: #38bdf8;">Finalized & Locked</div>
                      </div>
                      <div class="stat-box">
                        <div class="stat-label">Confirmation Forecast</div>
                        <div class="stat-value prob-tag">%s</div>
                      </div>
                    </div>
                  </div>

                  <div class="tips">
                    <strong>📌 Important Next Steps for Passengers:</strong>
                    <ul style="margin: 8px 0 0; padding-left: 18px;">
                      <li>Check your confirmed <strong>Coach (e.g. B3) and Berth (e.g. 47 LB)</strong> on IRCTC or at the station charting board.</li>
                      <li><strong>+20-Minute Upload Buffer:</strong> Dispatched 20 minutes after official charting commenced to ensure the manifest is fully processed and viewable on IRCTC servers.</li>
                      <li>For waitlisted e-tickets that remain fully unconfirmed after Chart 2, tickets are auto-cancelled with 100%% refund.</li>
                      <li>Current Booking counter remains open until 30 minutes prior to departure for any unallocated berths.</li>
                    </ul>
                  </div>

                  <a href="https://www.irctc.co.in/online-charts/" class="btn" style="background: linear-gradient(135deg, #059669 0%%, #10b981 100%%); margin-bottom: 10px;">Check Coach & Berth on IRCTC Online Charts</a>
                  <a href="%s" class="btn">View Live Train GPS Tracking & Platform</a>

                  <p style="text-align: center; margin-top: 14px;">
                    <a href="%s" style="color: #818cf8; font-size: 12px; text-decoration: underline;">Re-verify PNR on RailTrack</a>
                  </p>
                </div>
                <div class="footer">
                  Automated Indian Railways Charting Intelligence &bull; &copy; 2026 RailTrack Telemetry
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                effectiveChartType.toUpperCase(),
                trainNumber,
                effectiveTrainName,
                recipient,
                effectiveChartType,
                trainNumber,
                pnr,
                travelDate,
                effectiveDep,
                probText,
                trackUrl,
                pnrUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Dispatches an automated or test Route Disruption & Weather Safety Advisory email.
     */
    public boolean sendDisruptionAdvisoryEmail(
            String toEmail,
            String username,
            String trainNumber,
            String trainName,
            String disruptionType,
            String message,
            String sourceStation,
            String destStation,
            String alternativeRoute,
            String effectiveDate) {

        String recipient = (username != null && !username.isBlank()) ? username : "Passenger";
        String effectiveTrainName = (trainName != null && !trainName.isBlank()) ? trainName : "Express";
        String effectiveType = (disruptionType != null && !disruptionType.isBlank()) ? disruptionType.toUpperCase() : "DISRUPTED";
        String effectiveNotice = (message != null && !message.isBlank()) ? message : "Operational disruption reported along scheduled route.";
        String effectiveRoute = (sourceStation != null && destStation != null) ? "%s ➔ %s".formatted(sourceStation, destStation) : "Scheduled Route";
        String dateStr = (effectiveDate != null && !effectiveDate.isBlank()) ? effectiveDate : "Current Date";

        String subject = "⚠️ Route Disruption Advisory: Train %s (%s) • %s".formatted(
                trainNumber,
                effectiveTrainName,
                effectiveType
        );

        String publicBase = resolvePublicFrontendUrl();
        String trackUrl = "%s/trains/%s".formatted(
                publicBase,
                trainNumber
        );

        String altUrl = "%s/disruptions".formatted(
                publicBase
        );

        String badgeBg = effectiveType.contains("CANCEL") ? "#e11d48" : effectiveType.contains("DIVERT") ? "#d97706" : "#2563eb";

        String divertedHtml = "";
        if (alternativeRoute != null && !alternativeRoute.isBlank()) {
            divertedHtml = """
                <div style="background: rgba(217, 119, 6, 0.15); border: 1px solid rgba(217, 119, 6, 0.4); border-radius: 10px; padding: 12px 16px; margin-top: 14px;">
                  <span style="font-size: 11px; font-weight: 800; text-transform: uppercase; color: #fbbf24; letter-spacing: 0.05em; display: block; margin-bottom: 4px;">Diverted Route</span>
                  <span style="font-size: 13px; color: #fef3c7; font-weight: 600;">%s</span>
                </div>
            """.formatted(alternativeRoute);
        }

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 24px; }
                .container { max-width: 620px; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 1px solid #334155; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(0, 0, 0, 0.5); }
                .header { background: linear-gradient(135deg, #1e1b4b 0%%, #312e81 50%%, #4338ca 100%%); padding: 28px 24px; text-align: center; }
                .badge { display: inline-block; padding: 6px 14px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: %s; color: #ffffff; margin-bottom: 8px; }
                .title { margin: 0; font-size: 22px; font-weight: 900; color: #ffffff; }
                .subtitle { margin-top: 6px; font-size: 13px; color: #c7d2fe; }
                .content { padding: 24px; }
                .card { background: #1e293b; border-radius: 14px; padding: 18px; margin-bottom: 20px; border: 1px solid #334155; }
                .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-top: 10px; font-size: 13px; }
                .stat-box { background: #0b0f19; padding: 12px; border-radius: 10px; border: 1px solid #1e293b; }
                .stat-label { font-size: 11px; text-transform: uppercase; color: #94a3b8; font-weight: 700; margin-bottom: 4px; }
                .stat-value { font-size: 14px; font-weight: 800; color: #f8fafc; }
                .notice-box { background: rgba(225, 29, 72, 0.1); border: 1px solid rgba(225, 29, 72, 0.3); border-radius: 12px; padding: 14px; margin: 16px 0; font-size: 13px; color: #fecdd3; line-height: 1.5; }
                .refund-box { background: rgba(16, 185, 129, 0.1); border: 1px solid rgba(16, 185, 129, 0.3); border-radius: 12px; padding: 14px; margin-top: 20px; font-size: 12px; color: #a7f3d0; line-height: 1.6; }
                .btn { display: block; text-align: center; background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff; padding: 13px 20px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 14px; margin-top: 20px; }
                .footer { padding: 18px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">%s</div>
                  <h1 class="title">Train %s • %s</h1>
                  <div class="subtitle">%s</div>
                </div>
                <div class="content">
                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0;">
                    Hello %s, Indian Railways has reported a service exception affecting your route on Train <strong>%s (%s)</strong>.
                  </p>

                  <div class="card">
                    <div style="font-size: 11px; font-weight: 800; text-transform: uppercase; color: #818cf8; letter-spacing: 0.05em; margin-bottom: 8px;">
                      SERVICE EXCEPTION DETAILS
                    </div>
                    <div class="grid">
                      <div class="stat-box">
                        <div class="stat-label">Disruption Status</div>
                        <div class="stat-value" style="color: #f43f5e;">%s</div>
                      </div>
                      <div class="stat-box">
                        <div class="stat-label">Effective Date</div>
                        <div class="stat-value">%s</div>
                      </div>
                      <div class="stat-box" style="grid-column: span 2;">
                        <div class="stat-label">Origin & Destination Route</div>
                        <div class="stat-value">%s</div>
                      </div>
                    </div>
                    %s
                  </div>

                  <div class="notice-box">
                    <strong>📢 Official Railway Notice:</strong><br>
                    %s
                  </div>

                  <div class="refund-box">
                    <strong>💰 IRCTC Refund & Passenger Rights Guidance:</strong>
                    <ul style="margin: 6px 0 0; padding-left: 18px;">
                      <li><strong>Fully Cancelled Trains:</strong> 100%% fare refund is credited automatically for online e-tickets. No TDR filing is required.</li>
                      <li><strong>Diverted Route:</strong> If the train is diverted and you choose not to travel, file a TDR on IRCTC within 72 hours for a full refund without cancellation deductions.</li>
                      <li><strong>Rescheduled > 3 Hours:</strong> Eligible for 100%% refund upon TDR filing before train departure.</li>
                    </ul>
                  </div>

                  <a href="%s" class="btn">View Alternate Connecting Trains</a>

                  <p style="text-align: center; margin-top: 14px;">
                    <a href="%s" style="color: #818cf8; font-size: 12px; text-decoration: underline;">View Live GPS Coordinates & Route Halts</a>
                  </p>
                </div>
                <div class="footer">
                  Automated Indian Railways Operational Advisory &bull; &copy; 2026 RailTrack Telemetry
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                badgeBg,
                effectiveType,
                trainNumber,
                effectiveTrainName,
                effectiveRoute,
                recipient,
                trainNumber,
                effectiveTrainName,
                effectiveType,
                dateStr,
                effectiveRoute,
                divertedHtml,
                effectiveNotice,
                altUrl,
                trackUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a formatted Food on Track & Journey Meal Planner guide email via Brevo.
     */
    public boolean sendRouteFoodGuideEmail(
            String toEmail,
            String username,
            String trainNumber,
            String trainName,
            List<FoodStopDto> stops) {

        String recipient = (username != null && !username.isBlank()) ? username : "Foodie Traveler";
        String effectiveTrainName = (trainName != null && !trainName.isBlank()) ? trainName : "Express";

        String subject = "🍱 Food on Track: Route Platform Delicacy & Meal Planner • Train %s (%s)".formatted(
                trainNumber,
                effectiveTrainName
        );

        String trackUrl = "%s/trains/%s".formatted(
                resolvePublicFrontendUrl(),
                trainNumber
        );

        StringBuilder stopsHtml = new StringBuilder();
        if (stops != null && !stops.isEmpty()) {
            for (FoodStopDto stop : stops) {
                int halt = stop.haltMinutes() != null ? stop.haltMinutes() : 5;
                boolean isSafeHalt = halt >= 10;
                String haltBadge = isSafeHalt
                        ? "<span style=\"background: rgba(16, 185, 129, 0.2); color: #34d399; border: 1px solid rgba(16, 185, 129, 0.4); padding: 2px 8px; border-radius: 6px; font-size: 11px; font-weight: 700;\">%d min halt (Safe Step-Out)</span>".formatted(halt)
                        : "<span style=\"background: rgba(245, 158, 11, 0.2); color: #fbbf24; border: 1px solid rgba(245, 158, 11, 0.4); padding: 2px 8px; border-radius: 6px; font-size: 11px;\">%d min quick stop</span>".formatted(halt);

                String mealPhaseBadge = stop.mealPhase() != null
                        ? "<span style=\"background: rgba(99, 102, 241, 0.2); color: #a5b4fc; border: 1px solid rgba(99, 102, 241, 0.3); padding: 2px 8px; border-radius: 6px; font-size: 10px; font-weight: 800; text-transform: uppercase;\">%s</span>".formatted(stop.mealPhase())
                        : "";

                stopsHtml.append("""
                    <div style="background: #1e293b; border: 1px solid #334155; border-radius: 12px; padding: 16px; margin-bottom: 14px;">
                      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
                        <div>
                          <strong style="color: #ffffff; font-size: 15px;">%s (%s)</strong>
                          <span style="color: #94a3b8; font-size: 12px; margin-left: 6px;">&bull; Arr %s</span>
                        </div>
                        <div style="display: flex; gap: 6px; align-items: center;">
                          %s
                          %s
                        </div>
                      </div>
                      <div style="font-size: 14px; font-weight: 800; color: #38bdf8; margin-bottom: 4px;">
                        %s %s
                      </div>
                      <div style="font-size: 12px; color: #cbd5e1; line-height: 1.4;">
                        <strong>📍 Best Stall:</strong> %s
                      </div>
                      %s
                    </div>
                """.formatted(
                        stop.stationName() != null ? stop.stationName() : stop.stationCode(),
                        stop.stationCode(),
                        stop.arrivalTime() != null ? stop.arrivalTime() : "--:--",
                        mealPhaseBadge,
                        haltBadge,
                        stop.badgeEmoji() != null ? stop.badgeEmoji() : "🍲",
                        stop.delicacyTitle() != null ? stop.delicacyTitle() : "Platform Delicacy",
                        stop.bestPlatformOrStall() != null ? stop.bestPlatformOrStall() : "Platform 1 IRCTC Kiosk",
                        stop.mustTryItems() != null && !stop.mustTryItems().isBlank()
                                ? "<div style=\"font-size: 11px; color: #a5b4fc; margin-top: 4px;\"><strong>✨ Must Try:</strong> %s</div>".formatted(stop.mustTryItems())
                                : ""
                ));
            }
        } else {
            stopsHtml.append("<div style=\"color: #94a3b8; text-align: center; padding: 20px;\">No specific gastronomy stops listed for this segment.</div>");
        }

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 24px; }
                .container { max-width: 640px; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 1px solid #334155; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(0, 0, 0, 0.5); }
                .header { background: linear-gradient(135deg, #1e1b4b 0%%, #312e81 50%%, #4338ca 100%%); padding: 28px 24px; text-align: center; }
                .badge { display: inline-block; padding: 6px 14px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: rgba(0,0,0,0.4); color: #fbbf24; border: 1px solid rgba(251, 191, 36, 0.3); margin-bottom: 8px; }
                .title { margin: 0; font-size: 24px; font-weight: 900; color: #ffffff; }
                .subtitle { margin-top: 6px; font-size: 13px; color: #c7d2fe; }
                .content { padding: 24px; }
                .tips { background: rgba(245, 158, 11, 0.1); border: 1px solid rgba(245, 158, 11, 0.3); border-radius: 12px; padding: 14px; margin-top: 20px; font-size: 12px; color: #fef3c7; line-height: 1.5; }
                .btn { display: block; text-align: center; background: linear-gradient(135deg, #4f46e5 0%%, #6366f1 100%%); color: #ffffff; padding: 14px 20px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 14px; margin-top: 20px; }
                .footer { padding: 18px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">🍱 FOOD ON TRACK • JOURNEY GASTRONOMY GUIDE</div>
                  <h1 class="title">Train %s • %s</h1>
                  <div class="subtitle">Curated Platform Specialties & Meal Schedule</div>
                </div>
                <div class="content">
                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0;">
                    Hello %s, here is your authentic route food guide and meal schedule for your trip on Train <strong>%s (%s)</strong>.
                  </p>

                  <div style="margin-top: 20px;">
                    %s
                  </div>

                  <div class="tips">
                    <strong>💡 Trackside Food Safety & Travel Tips:</strong>
                    <ul style="margin: 6px 0 0; padding-left: 18px;">
                      <li>Only step down to platform stalls if the scheduled halt is <strong>10 minutes or more</strong>. Keep an ear out for the conductor whistle.</li>
                      <li>Always ask vendors for the printed <strong>IRCTC authorized MRP</strong>.</li>
                      <li>For heavy meals, IRCTC e-Catering delivers directly to your coach berth at major junctions.</li>
                    </ul>
                  </div>

                  <a href="%s" class="btn">View Live Train GPS Tracking & Platform Halts</a>
                </div>
                <div class="footer">
                  Indian Railways Culinary Intelligence &bull; &copy; 2026 RailTrack Telemetry
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                trainNumber,
                effectiveTrainName,
                recipient,
                trainNumber,
                effectiveTrainName,
                stopsHtml.toString(),
                trackUrl
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }

    /**
     * Sends a Dynamic Departure Wake-Up Alarm email via Brevo.
     * Fires dynamically in advance of the scheduled/delayed departure at the passenger's boarding station.
     */
    public boolean sendDepartureWakeUpEmail(
            String toEmail,
            String username,
            String pnr,
            String trainNumber,
            String trainName,
            java.time.LocalDate travelDate,
            String boardingStation,
            String platform,
            String scheduledTime,
            String expectedTime,
            Integer delayMinutes,
            Integer advanceMinutes) {

        if (toEmail == null || toEmail.isBlank()) {
            return false;
        }

        String trainLabel = (trainName != null && !trainName.isBlank()) ? trainName : "Express";
        String stationLabel = (boardingStation != null && !boardingStation.isBlank()) ? boardingStation : "Boarding Station";
        String platformText = (platform != null && !platform.isBlank() && !platform.equalsIgnoreCase("TBA"))
                ? "Platform " + platform
                : "Check Live Station Displays";

        int advance = (advanceMinutes != null && advanceMinutes > 0) ? advanceMinutes : 150;
        String advanceHoursText = (advance >= 60)
                ? (advance / 60) + "h " + (advance % 60 > 0 ? (advance % 60) + "m" : "")
                : advance + " minutes";

        String subject = "🌅 WAKE-UP ALARM: Train " + trainNumber + " departing from " + stationLabel + " in ~" + advanceHoursText.trim() + "!";

        String baseUrl = resolvePublicFrontendUrl();
        String trackUrl = baseUrl + "/trains/" + trainNumber;
        String stationsUrl = baseUrl + "/stations";

        String delayBanner;
        if (delayMinutes != null && delayMinutes > 0) {
            int delayHours = delayMinutes / 60;
            int delayMins = delayMinutes % 60;
            String delayDuration = (delayHours > 0) ? delayHours + "h " + delayMins + "m" : delayMinutes + " mins";
            delayBanner = """
                <div style="background: rgba(245, 158, 11, 0.15); border: 1px solid rgba(245, 158, 11, 0.4); border-radius: 12px; padding: 14px 18px; margin-bottom: 22px; text-align: center;">
                  <strong style="color: #fbbf24; font-size: 15px;">⚠️ Dynamic Delay Shift: Train is running %s late</strong><br/>
                  <span style="font-size: 13px; color: #fde68a;">Scheduled: %s &bull; Updated Departure: <strong style="color: #38bdf8;">%s</strong></span><br/>
                  <span style="font-size: 11px; color: #cbd5e1; margin-top: 4px; display: inline-block;">✅ Your wake-up alarm dynamically moved forward so you enjoyed extra sleep!</span>
                </div>
                """.formatted(delayDuration, scheduledTime != null ? scheduledTime : "As per schedule", expectedTime != null ? expectedTime : "Delayed");
        } else {
            delayBanner = """
                <div style="background: rgba(16, 185, 129, 0.15); border: 1px solid rgba(16, 185, 129, 0.4); border-radius: 12px; padding: 14px 18px; margin-bottom: 22px; text-align: center;">
                  <strong style="color: #34d399; font-size: 15px;">✅ Running On Time</strong><br/>
                  <span style="font-size: 13px; color: #a7f3d0;">Scheduled Departure: <strong>%s</strong> from %s</span>
                </div>
                """.formatted(scheduledTime != null ? scheduledTime : "On Schedule", stationLabel);
        }

        String htmlContent = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <style>
                body { font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; background-color: #0b0f19; color: #f1f5f9; margin: 0; padding: 24px; }
                .container { max-width: 620px; margin: 0 auto; background: #0f172a; border-radius: 18px; border: 2px solid #f59e0b; overflow: hidden; box-shadow: 0 25px 50px -12px rgba(245, 158, 11, 0.35); }
                .header { background: linear-gradient(135deg, #b45309 0%%, #d97706 50%%, #ea580c 100%%); padding: 28px 24px; text-align: center; }
                .badge { display: inline-block; padding: 6px 14px; border-radius: 9999px; font-size: 11px; font-weight: 800; text-transform: uppercase; letter-spacing: 0.1em; background: rgba(0, 0, 0, 0.4); color: #fef08a; border: 1px solid rgba(254, 240, 138, 0.4); margin-bottom: 10px; }
                .title { margin: 0; font-size: 24px; font-weight: 900; color: #ffffff; letter-spacing: -0.02em; }
                .content { padding: 28px 24px; }
                .card { background: #1e293b; border-radius: 14px; padding: 18px 20px; margin: 18px 0; border: 1px solid #334155; }
                .table-row { display: flex; justify-content: space-between; padding: 9px 0; border-bottom: 1px solid #334155; font-size: 14px; }
                .table-label { color: #94a3b8; font-weight: 500; }
                .table-val { color: #ffffff; font-weight: 700; text-align: right; }
                .pnr-badge { background-color: #1e1b4b; border: 1px solid #6366f1; color: #a5b4fc; font-family: monospace; font-size: 13px; font-weight: 800; padding: 2px 8px; border-radius: 6px; }
                .btn-group { display: flex; gap: 12px; margin: 24px 0 10px 0; }
                .btn-primary { flex: 1; display: block; text-align: center; background: linear-gradient(135deg, #f59e0b 0%%, #d97706 100%%); color: #ffffff !important; padding: 14px 18px; border-radius: 10px; font-weight: 800; text-decoration: none; font-size: 14px; }
                .btn-secondary { flex: 1; display: block; text-align: center; background: #1e293b; color: #cbd5e1 !important; padding: 14px 18px; border-radius: 10px; font-weight: 700; text-decoration: none; font-size: 14px; border: 1px solid #475569; }
                .checklist { background: rgba(245, 158, 11, 0.08); border-radius: 12px; padding: 16px; border: 1px solid rgba(245, 158, 11, 0.3); font-size: 12px; color: #cbd5e1; line-height: 1.7; margin-top: 20px; }
                .footer { padding: 20px; text-align: center; font-size: 12px; color: #64748b; border-top: 1px solid #1e293b; background: #0b0f19; }
              </style>
            </head>
            <body>
              <div class="container">
                <div class="header">
                  <div class="badge">⏰ WAKE-UP ALARM &bull; DEPARTURE ADVANCE NOTICE</div>
                  <h1 class="title">🌅 Good Morning! Time to Get Ready</h1>
                </div>
                <div class="content">
                  %s

                  <p style="font-size: 14px; color: #cbd5e1; margin-top: 0; line-height: 1.6;">
                    Hello %s, your smart departure alarm has triggered! Train <strong>%s (%s)</strong> is scheduled to depart from <strong>%s</strong> in approximately <strong>%s</strong>.
                  </p>

                  <div class="card">
                    <div class="table-row">
                      <span class="table-label">PNR Number:</span>
                      <span class="pnr-badge">%s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Train Number:</span>
                      <span class="table-val">%s - %s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Boarding Station:</span>
                      <span class="table-val" style="color: #fbbf24;">%s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Expected Platform:</span>
                      <span class="table-val" style="color: #38bdf8;">%s</span>
                    </div>
                    <div class="table-row">
                      <span class="table-label">Departure Time:</span>
                      <span class="table-val">%s</span>
                    </div>
                    <div class="table-row" style="border-bottom: none;">
                      <span class="table-label">Journey Date:</span>
                      <span class="table-val">%s</span>
                    </div>
                  </div>

                  <div class="btn-group">
                    <a href="%s" class="btn-primary">Track Train Live GPS</a>
                    <a href="%s" class="btn-secondary">Station Platform Board</a>
                  </div>

                  <div class="checklist">
                    <strong style="color: #fbbf24; font-size: 13px;">✈️ Pre-Departure Reminder Checklist:</strong><br/>
                    &bull; Keep a valid original Government ID proof (Aadhaar, Voter ID, Passport, DL).<br/>
                    &bull; Ensure your luggage is packed and phone battery charged for travel.<br/>
                    &bull; Plan to reach %s at least 30-40 minutes before departure.<br/>
                    &bull; If running late, check the live map to verify the rake location on the track.
                  </div>
                </div>
                <div class="footer">
                  Have a comfortable and safe journey!<br/>
                  &copy; 2026 RailTrack India &bull; Smart Travel Telemetry & Departure Wake-Up Service
                </div>
              </div>
            </body>
            </html>
            """.formatted(
                delayBanner,
                username != null ? username : "Passenger",
                trainNumber,
                trainLabel,
                stationLabel,
                advanceHoursText,
                pnr != null ? pnr : "N/A",
                trainNumber,
                trainLabel,
                stationLabel,
                platformText,
                expectedTime != null ? expectedTime : (scheduledTime != null ? scheduledTime : "As Scheduled"),
                travelDate != null ? travelDate.toString() : "Today",
                trackUrl,
                stationsUrl,
                stationLabel
            );

        return sendEmail(toEmail, username, subject, htmlContent);
    }
}

