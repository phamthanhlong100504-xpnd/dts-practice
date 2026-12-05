package com.dts.practice.learning;

import com.dts.practice.config.JwtValidationProperties;
import com.dts.practice.config.SecurityConfig;
import com.dts.practice.security.JwtValidationFilter;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(properties={"practice.adaptive-theory.enabled=true","practice.learning-events.enabled=true"})
@ContextConfiguration(classes={SecurityConfig.class,JwtValidationFilter.class,AdaptiveTheorySessionController.class})
@Import(AdaptiveTheorySessionAuthorizationTest.Properties.class)
class AdaptiveTheorySessionAuthorizationTest {
    private static final String PATH = "/api/v1/internal/adaptive-theory-sessions";
    private static final String ISSUER = "fixture-identity";
    private static final javax.crypto.SecretKey KEY = Jwts.SIG.HS256.key().build();

    @Autowired MockMvc mvc;
    @MockBean AdaptiveTheorySessionService sessions;

    @TestConfiguration
    static class Properties {
        @Bean JwtValidationProperties jwtValidationProperties() {
            return new JwtValidationProperties(Base64.getEncoder().encodeToString(KEY.getEncoded()),ISSUER);
        }
    }

    @Test
    void startRequiresDedicatedWritePermission() throws Exception {
        var body="{\"durationMinutes\":2}";
        mvc.perform(post(PATH).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH).contentType("application/json").content(body)
                        .header("Authorization",token("learning-results:reconcile")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(sessions);
        when(sessions.start(org.mockito.ArgumentMatchers.any())).thenReturn(
                new AdaptiveTheorySessionService.Session(UUID.randomUUID(),UUID.randomUUID(),"fixture","B",
                        "IN_PROGRESS",List.of(2,1)));
        mvc.perform(post(PATH).contentType("application/json").content(body)
                        .header("Authorization",token("learning-executions:start")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.practiceIds[0]").value(2));
        verify(sessions).start(org.mockito.ArgumentMatchers.any());
        System.out.println("PASS Practice Adaptive HTTP: dedicated write permission");
    }

    @Test
    void capabilityOnlyDisclosesTheCurrentBankToTheAdaptiveService() throws Exception {
        mvc.perform(get(PATH+"/capability")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH+"/capability").header("Authorization",token("learning-results:reconcile")))
                .andExpect(status().isForbidden());
        mvc.perform(get(PATH+"/capability").header("Authorization",token("learning-executions:start")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.adaptiveTheory").value(true))
                .andExpect(jsonPath("$.bankVersion").value(com.dts.practice.service.CurrentQuestionBank.currentVersion()));
        verifyNoInteractions(sessions);
        System.out.println("PASS Practice Theory Capability: dedicated authority and current bank");
    }

    private static String token(String permission) {
        return "Bearer "+Jwts.builder().issuer(ISSUER).subject(UUID.randomUUID().toString())
                .issuedAt(Date.from(Instant.now())).expiration(Date.from(Instant.now().plusSeconds(60)))
                .claim("username","fixture-service").claim("permissions",List.of(permission))
                .signWith(KEY).compact();
    }
}
