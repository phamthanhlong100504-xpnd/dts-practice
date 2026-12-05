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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(properties="practice.learning-results.catalog-proof-enabled=true")
@ContextConfiguration(classes={SecurityConfig.class,JwtValidationFilter.class,PracticeTheoryCatalogController.class})
@Import(PracticeTheoryCatalogAuthorizationTest.Properties.class)
class PracticeTheoryCatalogAuthorizationTest {
    private static final String PATH = "/api/v1/internal/learning-catalog/theory";
    private static final String ISSUER = "fixture-identity";
    private static final javax.crypto.SecretKey KEY = Jwts.SIG.HS256.key().build();

    @Autowired MockMvc mvc;
    @MockBean PracticeTheoryCatalog catalog;

    @TestConfiguration
    static class Properties {
        @Bean JwtValidationProperties jwtValidationProperties() {
            return new JwtValidationProperties(Base64.getEncoder().encodeToString(KEY.getEncoded()),ISSUER);
        }
    }

    @Test
    void proofRequiresServicePermission() throws Exception {
        mvc.perform(get(PATH).param("licenseClass","B")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).param("licenseClass","B").header("Authorization",token("practice:read")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(catalog);
        when(catalog.current("B")).thenReturn(new PracticeTheoryCatalog.Proof(1,"fixture-bank","B",
                "PRACTICE_QUESTION_SNAPSHOT_V1",Instant.now().toString(),0,List.of()));
        mvc.perform(get(PATH).param("licenseClass","B")
                        .header("Authorization",token("learning-results:reconcile")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"))
                .andExpect(jsonPath("$.bankVersion").value("fixture-bank"))
                .andExpect(jsonPath("$.correctAnswer").doesNotExist());
        verify(catalog).current("B");
        System.out.println("PASS Practice catalog HTTP: dedicated permission");
    }

    private static String token(String permission) {
        return "Bearer "+Jwts.builder().issuer(ISSUER).subject(UUID.randomUUID().toString())
                .issuedAt(Date.from(Instant.now())).expiration(Date.from(Instant.now().plusSeconds(60)))
                .claim("username","fixture-service").claim("permissions",List.of(permission))
                .signWith(KEY).compact();
    }
}
