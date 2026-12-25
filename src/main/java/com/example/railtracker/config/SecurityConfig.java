package com.example.railtracker.config;

import com.example.railtracker.security.ApiRateLimitFilter;
import com.example.railtracker.security.JwtAuthenticationFilter;
import com.example.railtracker.security.JwtTokenProvider;
import com.example.railtracker.security.UserDetailsServiceImpl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final UserDetailsServiceImpl userDetailsService;
    private final JwtTokenProvider tokenProvider;

    @Value("${app.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    @Value("${app.public-frontend-url:https://railway-tracking-frontend.vercel.app}")
    private String publicFrontendUrl;

    public SecurityConfig(UserDetailsServiceImpl userDetailsService, JwtTokenProvider tokenProvider) {
        this.userDetailsService = userDetailsService;
        this.tokenProvider = tokenProvider;
    }

    @Bean
    public JwtAuthenticationFilter jwtAuthenticationFilter() {
        return new JwtAuthenticationFilter(tokenProvider, userDetailsService);
    }

    @Bean
    public ApiRateLimitFilter apiRateLimitFilter() {
        return new ApiRateLimitFilter();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration authenticationConfiguration) throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/v1/auth/**").permitAll()
                .requestMatchers("/api/v1/trains/seed").hasRole("ADMIN")
                .requestMatchers("/api/v1/trains/**").permitAll()
                .requestMatchers("/api/v1/live-updates/**").permitAll()
                .requestMatchers("/api/v1/stations/**").permitAll()
                .requestMatchers("/api/stations/**").permitAll()
                .requestMatchers("/api/v1/journey/**").permitAll()
                .requestMatchers("/api/v1/pnr/**").permitAll()
                .requestMatchers("/api/v1/alarm/**").permitAll()
                .requestMatchers("/api/v1/notifications/**").permitAll()
                .requestMatchers("/api/v1/disruptions/**").permitAll()
                .requestMatchers("/api/v1/blogs/**").permitAll()
                .requestMatchers("/api/v1/railai/**").permitAll()
                .requestMatchers("/health", "/health/**", "/api/v1/health", "/api/v1/health/**").permitAll()
                .requestMatchers("/swagger-ui/**", "/swagger-ui.html", "/v3/api-docs/**", "/api-docs/**").permitAll()
                .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers("/actuator/**").hasRole("ADMIN")
                .anyRequest().authenticated()
            );

        http.addFilterBefore(apiRateLimitFilter(), UsernamePasswordAuthenticationFilter.class);
        http.addFilterBefore(jwtAuthenticationFilter(), UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        List<String> origins = new ArrayList<>();
        if (frontendUrl != null && !frontendUrl.isBlank()) {
            for (String origin : frontendUrl.split(",")) {
                String trimmed = origin.trim();
                if (!trimmed.isEmpty() && !trimmed.contains("*")) {
                    origins.add(trimmed);
                }
            }
        }
        if (publicFrontendUrl != null && !publicFrontendUrl.isBlank()) {
            for (String origin : publicFrontendUrl.split(",")) {
                String trimmed = origin.trim();
                if (!trimmed.isEmpty() && !trimmed.contains("*") && !origins.contains(trimmed)) {
                    origins.add(trimmed);
                }
            }
        }
        for (String localOrigin : List.of(
                "http://localhost:5173",
                "http://127.0.0.1:5173",
                "https://localhost",
                "capacitor://localhost",
                "http://localhost"
        )) {
            if (!origins.contains(localOrigin)) {
                origins.add(localOrigin);
            }
        }
        configuration.setAllowedOrigins(origins);
        // Restrict wildcard origin patterns strictly to local dev / Capacitor WebView ports
        configuration.setAllowedOriginPatterns(List.of(
            "http://localhost:*",
            "https://localhost:*",
            "http://127.0.0.1:*"
        ));
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("Authorization", "Content-Type", "X-Requested-With", "Accept"));
        configuration.setExposedHeaders(List.of("Authorization"));
        configuration.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}


