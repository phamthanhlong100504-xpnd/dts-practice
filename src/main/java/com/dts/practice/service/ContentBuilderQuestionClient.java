package com.dts.practice.service;

import com.dts.practice.config.JwtValidationProperties;
import com.dts.practice.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Authenticated HTTP client for pulling published theory questions from dts-content-builder
 * and verifying inbound sync notifications sent by dts-content-builder.
 */
@Component
public class ContentBuilderQuestionClient {

    public static final String PRACTICE_SOURCE_HEADER = "X-DTS-Practice-Source-Token";
    public static final String INBOUND_SYNC_HEADER = "X-DTS-Practice-Sync-Token";

    private static final String OUTBOUND_CONTEXT = "dts:content-builder:practice-source:v1";
    private static final String INBOUND_CONTEXT = "dts:practice:question-sync:v1";

    private final URI contentOrigin;
    private final String encodedSecret;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final JwtParser inboundParser;

    public ContentBuilderQuestionClient(
            @Value("${simulation.content-origin:http://content-builder:8082}") String contentOrigin,
            JwtValidationProperties jwtProperties,
            ObjectMapper objectMapper
    ) {
        String normalized = contentOrigin.endsWith("/")
                ? contentOrigin.substring(0, contentOrigin.length() - 1)
                : contentOrigin;
        this.contentOrigin = URI.create(normalized);
        this.encodedSecret = jwtProperties.accessSecret();
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
        this.inboundParser = buildInboundParser(encodedSecret);
    }

    public RemoteBank fetchCatalog(String bankVersion) {
        try {
            String token = mintOutboundToken();
            HttpRequest request = HttpRequest.newBuilder(
                            contentOrigin.resolve("/api/v1/content-builder/internal/questions/sync-catalog?bankVersion=" + bankVersion))
                    .timeout(Duration.ofSeconds(15))
                    .header(PRACTICE_SOURCE_HEADER, token)
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw BusinessException.of(
                        "CONTENT_BUILDER_UNAVAILABLE",
                        "Content Builder returned HTTP " + response.statusCode() + " during question sync",
                        HttpStatus.BAD_GATEWAY
                );
            }
            return objectMapper.readValue(response.body(), RemoteBank.class);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BusinessException.of(
                    "CONTENT_BUILDER_UNAVAILABLE",
                    "Cannot reach Content Builder for question sync: " + ex.getMessage(),
                    HttpStatus.BAD_GATEWAY
            );
        }
    }

    public void requireSyncAccess(String token) {
        if (inboundParser == null || token == null || token.isBlank() || token.length() > 4096) {
            throw new AccessDeniedException("Missing or invalid Content Builder sync token");
        }
        try {
            Jws<Claims> signed = inboundParser.parseSignedClaims(token);
            if (!"HS256".equals(signed.getHeader().getAlgorithm())
                    || !"dts-service+jwt".equals(signed.getHeader().get("typ"))) {
                throw new AccessDeniedException("Invalid sync token header");
            }
            Claims claims = signed.getPayload();
            Set<String> audience = claims.getAudience();
            Instant now = Instant.now();
            if (audience == null || !audience.contains("dts-practice")
                    || claims.getIssuedAt() == null || claims.getExpiration() == null
                    || claims.getId() == null || claims.getId().isBlank()
                    || claims.getIssuedAt().toInstant().isAfter(now.plusSeconds(15))
                    || claims.getExpiration().toInstant().isBefore(now.minusSeconds(15))) {
                throw new AccessDeniedException("Expired or invalid sync token claims");
            }
        } catch (JwtException | IllegalArgumentException ex) {
            throw new AccessDeniedException("Sync token verification failed");
        }
    }

    private String mintOutboundToken() {
        SecretKey key = deriveKey(encodedSecret, OUTBOUND_CONTEXT);
        Instant now = Instant.now();
        return Jwts.builder()
                .header().type("dts-service+jwt").and()
                .issuer("dts-practice")
                .subject("practice-question-reader")
                .audience().add("dts-content-builder").and()
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(45)))
                .id(UUID.randomUUID().toString())
                .claim("purpose", "PRACTICE_QUESTION_READ")
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    private static JwtParser buildInboundParser(String secret) {
        if (secret == null || secret.isBlank()) {
            return null;
        }
        return Jwts.parser()
                .verifyWith(deriveKey(secret, INBOUND_CONTEXT))
                .requireIssuer("dts-content-builder")
                .requireSubject("content-builder-sync")
                .require("purpose", "PRACTICE_QUESTION_SYNC")
                .clockSkewSeconds(15)
                .build();
    }

    private static SecretKey deriveKey(String encodedSecret, String context) {
        if (encodedSecret == null || encodedSecret.isBlank()) {
            throw new IllegalStateException("JWT secret must not be empty");
        }
        byte[] rootKey;
        try {
            rootKey = Decoders.BASE64.decode(encodedSecret);
        } catch (Exception ignored) {
            rootKey = encodedSecret.getBytes(StandardCharsets.UTF_8);
        }
        try {
            if (rootKey.length < 32) {
                rootKey = MessageDigest.getInstance("SHA-256").digest(rootKey);
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(rootKey, "HmacSHA256"));
            return new SecretKeySpec(mac.doFinal(context.getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot derive internal service key", ex);
        }
    }

    public record RemoteBank(String bankVersion, List<RemoteQuestion> questions) {
    }

    public record RemoteQuestion(
            UUID contentBuilderQuestionId,
            Integer sourceQuestionId,
            int chapter,
            String questionText,
            List<RemoteOption> options,
            String correctAnswer,
            boolean isCritical,
            List<String> applicableLicenses,
            List<String> criticalLicenses,
            String explanation,
            UUID mediaFileId
    ) {
    }

    public record RemoteOption(String label, String text) {
    }
}
