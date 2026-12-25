package com.example.railtracker.service;

import com.example.railtracker.entity.PasswordResetOtp;
import com.example.railtracker.entity.User;
import com.example.railtracker.exception.BadRequestException;
import com.example.railtracker.repository.PasswordResetOtpRepository;
import com.example.railtracker.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

@Service
public class PasswordResetService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetService.class);
    private static final SecureRandom secureRandom = new SecureRandom();
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final int MAX_OTP_ATTEMPTS = 5;
    private static final int OTP_COOLDOWN_SECONDS = 60;
    private static final int MAX_OTPS_PER_HOUR = 5;

    private final UserRepository userRepository;
    private final PasswordResetOtpRepository passwordResetOtpRepository;
    private final PasswordEncoder passwordEncoder;
    private final BrevoEmailService brevoEmailService;

    public PasswordResetService(
            UserRepository userRepository,
            PasswordResetOtpRepository passwordResetOtpRepository,
            PasswordEncoder passwordEncoder,
            BrevoEmailService brevoEmailService) {
        this.userRepository = userRepository;
        this.passwordResetOtpRepository = passwordResetOtpRepository;
        this.passwordEncoder = passwordEncoder;
        this.brevoEmailService = brevoEmailService;
    }

    @Transactional
    public void sendResetOtp(String email) {
        String cleanEmail = email.trim().toLowerCase();
        Optional<User> userOpt = userRepository.findByEmail(cleanEmail);
        // Uniform behavior prevents revealing whether an email address is registered
        if (userOpt.isEmpty()) {
            log.debug("[PasswordResetService] Reset requested for unregistered email (uniform response returned).");
            return;
        }
        User user = userOpt.get();

        LocalDateTime nowIst = LocalDateTime.now(IST_ZONE);
        long recentMinuteCount = passwordResetOtpRepository.countByEmailAndCreatedAtAfter(cleanEmail, nowIst.minusSeconds(OTP_COOLDOWN_SECONDS));
        if (recentMinuteCount > 0) {
            throw new BadRequestException("Please wait at least 60 seconds before requesting another verification code.");
        }
        long recentHourCount = passwordResetOtpRepository.countByEmailAndCreatedAtAfter(cleanEmail, nowIst.minusHours(1));
        if (recentHourCount >= MAX_OTPS_PER_HOUR) {
            throw new BadRequestException("Too many verification code requests. Please try again later.");
        }

        // Invalidate any previously issued unused OTP before issuing a new one
        passwordResetOtpRepository.findTopByEmailAndUsedFalseOrderByCreatedAtDesc(cleanEmail)
                .ifPresent(prev -> {
                    prev.setUsed(true);
                    passwordResetOtpRepository.save(prev);
                });

        // Generate 6-digit OTP
        int number = secureRandom.nextInt(900000) + 100000;
        String otp = String.valueOf(number);

        // Expire in 15 minutes (IST)
        LocalDateTime expiry = nowIst.plusMinutes(15);

        PasswordResetOtp otpEntity = new PasswordResetOtp(cleanEmail, otp, expiry);
        passwordResetOtpRepository.save(otpEntity);

        log.info("[PasswordResetService] Generated reset OTP for user: {}", user.getUsername());

        // Send email via Brevo
        boolean sent = brevoEmailService.sendPasswordResetOtpEmail(user.getEmail(), user.getUsername(), otp);
        if (!sent) {
            log.warn("[PasswordResetService] Email dispatch returned false for user: {}", user.getUsername());
        }
    }

    @Transactional(noRollbackFor = BadRequestException.class)
    public void resetPassword(String email, String otp, String newPassword) {
        String cleanEmail = email.trim().toLowerCase();
        User user = userRepository.findByEmail(cleanEmail)
                .orElseThrow(() -> new BadRequestException("Invalid email or verification code. Please request a new OTP."));

        PasswordResetOtp otpEntity = passwordResetOtpRepository
                .findTopByEmailAndUsedFalseOrderByCreatedAtDesc(cleanEmail)
                .orElseThrow(() -> new BadRequestException("No active password reset request found. Please request a new OTP."));

        LocalDateTime nowIst = LocalDateTime.now(IST_ZONE);
        if (otpEntity.getExpiryTime().isBefore(nowIst)) {
            otpEntity.setUsed(true);
            passwordResetOtpRepository.save(otpEntity);
            throw new BadRequestException("The OTP has expired. Please request a new OTP.");
        }

        if (otpEntity.getAttempts() >= MAX_OTP_ATTEMPTS) {
            otpEntity.setUsed(true);
            passwordResetOtpRepository.save(otpEntity);
            throw new BadRequestException("Too many incorrect attempts. This code has been locked. Please request a new OTP.");
        }

        byte[] storedBytes = otpEntity.getOtp().trim().getBytes(StandardCharsets.UTF_8);
        byte[] submittedBytes = (otp != null ? otp.trim() : "").getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(storedBytes, submittedBytes)) {
            int nextAttempts = otpEntity.getAttempts() + 1;
            otpEntity.setAttempts(nextAttempts);
            if (nextAttempts >= MAX_OTP_ATTEMPTS) {
                otpEntity.setUsed(true);
                passwordResetOtpRepository.save(otpEntity);
                throw new BadRequestException("Too many incorrect attempts. This code has been locked. Please request a new OTP.");
            }
            passwordResetOtpRepository.save(otpEntity);
            throw new BadRequestException("Invalid verification code. Please check the OTP sent to your email.");
        }

        // Update password
        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);

        // Mark OTP as used
        otpEntity.setUsed(true);
        passwordResetOtpRepository.save(otpEntity);

        log.info("[PasswordResetService] Password successfully reset for user: {}", user.getUsername());

        // Notify user of successful change
        try {
            brevoEmailService.sendPasswordResetSuccessEmail(user.getEmail(), user.getUsername());
        } catch (Exception e) {
            log.warn("[PasswordResetService] Could not send password reset success confirmation email: {}", e.getMessage());
        }
    }
}
