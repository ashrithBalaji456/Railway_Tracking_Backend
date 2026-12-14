package com.example.railtracker.service;

import com.example.railtracker.dto.BlogArticleDTO;
import com.example.railtracker.entity.NewsletterEdition;
import com.example.railtracker.repository.NewsletterEditionRepository;
import com.example.railtracker.service.impl.BlogServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeeklyNewsletterDigestTest {

    @Test
    void testDigestExtractsRealTravelerTipNeverQuickFact() {
        BlogServiceImpl blogService = new BlogServiceImpl();
        NewsletterEditionRepository editionRepo = mock(NewsletterEditionRepository.class);
        when(editionRepo.findTopByOrderByEditionNumberDesc()).thenReturn(Optional.empty());
        when(editionRepo.findTop15ByOrderBySentAtDesc()).thenReturn(List.of());

        BlogDigestRotatorService rotator = new BlogDigestRotatorService(blogService, editionRepo);
        BlogDigestRotatorService.WeeklyDigestBundle bundle = rotator.composeWeeklyDigest();

        assertNotNull(bundle);
        assertNotNull(bundle.spotlight());
        assertEquals(2, bundle.secondaries().size());
        assertNotNull(bundle.travelerTip());
        assertFalse(bundle.travelerTip().isBlank());
        assertFalse(bundle.travelerTip().contains("Ideal Duration"), "Quick facts must never be used as traveler tip");
        assertFalse(bundle.travelerTip().contains("**"), "Raw markdown asterisks must be stripped from email tip");

        // Ensure secondaries have distinct slugs from spotlight and each other
        assertNotEquals(bundle.spotlight().slug(), bundle.secondaries().get(0).slug());
        assertNotEquals(bundle.spotlight().slug(), bundle.secondaries().get(1).slug());
        assertNotEquals(bundle.secondaries().get(0).slug(), bundle.secondaries().get(1).slug());
    }

    @Test
    void testKinnaurArticleExtractsProTravelerTipFromSections() {
        BlogServiceImpl blogService = new BlogServiceImpl();
        NewsletterEditionRepository editionRepo = mock(NewsletterEditionRepository.class);
        when(editionRepo.findTopByOrderByEditionNumberDesc()).thenReturn(Optional.of(
                new NewsletterEdition(1, "other", null, null, null, 1)
        ));

        // Force kinnaur-kalpa-sangla-valley to be only zero-send candidate by filtering via mock BlogService
        BlogArticleDTO kinnaur = blogService.getArticleBySlug("kinnaur-kalpa-sangla-valley").orElseThrow();
        BlogService mockBlogService = mock(BlogService.class);
        when(mockBlogService.getAllArticles(null, null)).thenReturn(List.of(kinnaur));
        when(mockBlogService.getTipsForArticle("kinnaur-kalpa-sangla-valley")).thenReturn(List.of());

        BlogDigestRotatorService rotator = new BlogDigestRotatorService(mockBlogService, editionRepo);
        BlogDigestRotatorService.WeeklyDigestBundle bundle = rotator.composeWeeklyDigest();

        assertTrue(bundle.travelerTip().contains("Hindustan-Tibet Road"),
                "Expected Kinnaur pro traveler tip from sections, got: " + bundle.travelerTip());
        assertFalse(bundle.travelerTip().contains("Ideal Duration"));
    }

    @Test
    void testResolvePublicFrontendUrlSkipsLocalhostAndPlaceholderDomains() {
        BrevoEmailService service = new BrevoEmailService(new ObjectMapper());
        ReflectionTestUtils.setField(service, "publicFrontendUrl", "https://railway-tracking-frontend.vercel.app");

        ReflectionTestUtils.setField(service, "frontendUrl", "http://localhost:5173,https://railway-tracking-frontend.vercel.app/");
        assertEquals("https://railway-tracking-frontend.vercel.app", service.resolvePublicFrontendUrl());

        ReflectionTestUtils.setField(service, "frontendUrl", "http://localhost:5173");
        assertEquals("https://railway-tracking-frontend.vercel.app", service.resolvePublicFrontendUrl());

        ReflectionTestUtils.setField(service, "frontendUrl", "https://railtrack.in");
        assertEquals("https://railway-tracking-frontend.vercel.app", service.resolvePublicFrontendUrl());
    }

    @Test
    void testWeeklyDigestEmailHtmlRendersInlineTablesImagesLinksAndTip() {
        BlogServiceImpl blogService = new BlogServiceImpl();
        NewsletterEditionRepository editionRepo = mock(NewsletterEditionRepository.class);
        when(editionRepo.findTopByOrderByEditionNumberDesc()).thenReturn(Optional.empty());
        when(editionRepo.findTop15ByOrderBySentAtDesc()).thenReturn(List.of());

        BlogDigestRotatorService rotator = new BlogDigestRotatorService(blogService, editionRepo);
        BlogDigestRotatorService.WeeklyDigestBundle bundle = rotator.composeWeeklyDigest();

        List<String> capturedHtml = new ArrayList<>();
        BrevoEmailService service = new BrevoEmailService(new ObjectMapper()) {
            @Override
            public boolean sendEmail(String toEmail, String toName, String subject, String htmlContent) {
                capturedHtml.add(htmlContent);
                return true;
            }
        };
        ReflectionTestUtils.setField(service, "frontendUrl", "http://localhost:5173,https://railway-tracking-frontend.vercel.app/");
        ReflectionTestUtils.setField(service, "publicFrontendUrl", "https://railway-tracking-frontend.vercel.app");

        boolean sent = service.sendWeeklyBlogDigestEmail("user@example.com", "Ashrith", bundle);
        assertTrue(sent);
        assertEquals(1, capturedHtml.size());

        String html = capturedHtml.get(0);
        assertTrue(html.contains("<table role=\"presentation\""), "Must use email-safe table layout");
        assertFalse(html.contains("http://localhost:5173"), "Email redirect links must never leak localhost");
        assertTrue(html.contains("https://railway-tracking-frontend.vercel.app/blogs/" + bundle.spotlight().slug()));
        for (BlogArticleDTO sec : bundle.secondaries()) {
            assertTrue(html.contains("https://railway-tracking-frontend.vercel.app/blogs/" + sec.slug()));
        }
        if (bundle.spotlight().coverImage() != null) {
            assertTrue(html.contains("https://railway-tracking-frontend.vercel.app" + bundle.spotlight().coverImage()));
        }
        assertTrue(html.contains("Rail Traveler Tip of the Week"));
        assertFalse(html.contains("Ideal Duration"));
        assertFalse(html.contains("{{"));
    }
}
