package com.example.railtracker.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight bounded per-IP fixed-window rate limiter protecting expensive,
 * quota-consuming, OTP, and email-dispatch endpoints without blocking guest flows.
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(ApiRateLimitFilter.class);
    private static final long WINDOW_MS = 60_000L;
    private static final int MAX_BUCKETS = 5_000;
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final class WindowCounter {
        long windowStartMs;
        int count;

        WindowCounter(long windowStartMs, int count) {
            this.windowStartMs = windowStartMs;
            this.count = count;
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String method = request.getMethod();
        if ("OPTIONS".equalsIgnoreCase(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        String uri = request.getRequestURI();
        String bucket = resolveBucket(method, uri, request.getParameter("refresh"));
        if (bucket == null) {
            filterChain.doFilter(request, response);
            return;
        }

        int maxPerMinute = resolveLimitPerMinute(bucket);
        String clientIp = extractClientIp(request);
        String key = bucket + ":" + clientIp;
        long now = System.currentTimeMillis();

        if (counters.size() > MAX_BUCKETS) {
            counters.entrySet().removeIf(e -> (now - e.getValue().windowStartMs) >= WINDOW_MS);
            if (counters.size() > MAX_BUCKETS) {
                counters.clear();
            }
        }

        boolean allowed;
        WindowCounter counter = counters.compute(key, (k, existing) -> {
            if (existing == null || (now - existing.windowStartMs) >= WINDOW_MS) {
                return new WindowCounter(now, 1);
            }
            existing.count += 1;
            return existing;
        });
        allowed = counter.count <= maxPerMinute;

        if (!allowed) {
            logger.warn("Rate limit exceeded for bucket={} ip={} uri={}", bucket, clientIp, uri);
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setHeader("Retry-After", "60");
            String body = objectMapper.writeValueAsString(Map.of(
                    "success", false,
                    "message", "Too many requests. Please wait a minute and try again.",
                    "timestamp", LocalDateTime.now(IST_ZONE).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            ));
            response.getWriter().write(body);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String resolveBucket(String method, String uri, String refreshParam) {
        if (uri == null) return null;
        if ("POST".equalsIgnoreCase(method)) {
            if (uri.equals("/api/v1/auth/forgot-password") || uri.equals("/api/v1/auth/reset-password")) {
                return "auth-otp";
            }
            if (uri.equals("/api/v1/alarm/approaching")
                    || uri.equals("/api/v1/pnr/reminder/test")
                    || uri.equals("/api/v1/pnr/chart-alert/test")
                    || uri.equals("/api/v1/disruptions/alert/test")
                    || uri.endsWith("/food-guide/email")
                    || uri.endsWith("/live/email")) {
                return "email-send";
            }
            if (uri.equals("/api/v1/railai/chat")) {
                return "railai-chat";
            }
        }
        if ("GET".equalsIgnoreCase(method) && "true".equalsIgnoreCase(refreshParam)) {
            return "force-refresh";
        }
        return null;
    }

    private int resolveLimitPerMinute(String bucket) {
        return switch (bucket) {
            case "auth-otp" -> 10;
            case "email-send" -> 10;
            case "railai-chat" -> 20;
            case "force-refresh" -> 15;
            default -> 30;
        };
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }
}
