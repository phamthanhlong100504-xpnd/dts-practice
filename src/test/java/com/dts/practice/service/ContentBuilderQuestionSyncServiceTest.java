package com.dts.practice.service;

import com.dts.practice.config.JwtValidationProperties;
import com.dts.practice.entity.ExamAnswer;
import com.dts.practice.entity.PresetExamSet;
import com.dts.practice.entity.Question;
import com.dts.practice.enums.PresetExamSetStatus;
import com.dts.practice.repository.PresetExamSetRepository;
import com.dts.practice.repository.QuestionRepository;
import com.dts.practice.service.ContentBuilderQuestionClient.RemoteBank;
import com.dts.practice.service.ContentBuilderQuestionClient.RemoteOption;
import com.dts.practice.service.ContentBuilderQuestionClient.RemoteQuestion;
import com.dts.practice.service.ContentBuilderQuestionSyncService.PresetReplacementResult;
import com.dts.practice.service.ContentBuilderQuestionSyncService.PresetWarning;
import com.dts.practice.service.ContentBuilderQuestionSyncService.SyncReport;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.security.access.AccessDeniedException;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ContentBuilderQuestionSyncServiceTest {

    private static final String CURRENT_BANK = CurrentQuestionBank.currentVersion();
    private static final String TEST_SECRET_B64 = Base64.getEncoder()
            .encodeToString("test-shared-jwt-secret-key-at-least-32-bytes-long!".getBytes(StandardCharsets.UTF_8));

    @Mock
    private ContentBuilderQuestionClient client;
    @Mock
    private QuestionRepository questionRepository;
    @Mock
    private PresetExamSetRepository presetExamSetRepository;
    @Mock
    private PresetExamSetValidator presetExamSetValidator;
    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private CacheManager cacheManager;

    private ObjectMapper objectMapper;
    private ContentBuilderQuestionSyncService syncService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        syncService = new ContentBuilderQuestionSyncService(
                client,
                questionRepository,
                presetExamSetRepository,
                presetExamSetValidator,
                jdbcTemplate,
                objectMapper,
                cacheManager
        );
    }

    @Test
    void syncCurrentBank_upsertsHardDeletesUnreferencedAndSoftDeactivatesReferencedWithWarnings() throws Exception {
        UUID existingUpdateCbId = UUID.randomUUID();
        UUID unreferencedRemovedCbId = UUID.randomUUID();
        UUID referencedRemovedCbId = UUID.randomUUID();
        UUID newInsertCbId = UUID.randomUUID();

        Question toUpdate = Question.builder()
                .id(101)
                .chapter(1)
                .questionText("Old text")
                .options("[{\"label\":\"A\",\"text\":\"Old\"}]")
                .correctAnswer("A")
                .isCritical(false)
                .explanation("Old exp")
                .bankVersion(CURRENT_BANK)
                .sourceQuestionId(1)
                .applicableLicenses(List.of("B"))
                .criticalLicenses(List.of())
                .contentBuilderQuestionId(existingUpdateCbId)
                .isActive(true)
                .build();

        Question unreferencedRemoved = Question.builder()
                .id(102)
                .chapter(1)
                .questionText("Unused deleted")
                .options("[]")
                .correctAnswer("A")
                .isCritical(false)
                .bankVersion(CURRENT_BANK)
                .sourceQuestionId(2)
                .applicableLicenses(List.of("B"))
                .criticalLicenses(List.of())
                .contentBuilderQuestionId(unreferencedRemovedCbId)
                .isActive(true)
                .build();

        Question referencedRemoved = Question.builder()
                .id(103)
                .chapter(2)
                .questionText("Used deleted")
                .options("[]")
                .correctAnswer("B")
                .isCritical(false)
                .bankVersion(CURRENT_BANK)
                .sourceQuestionId(3)
                .applicableLicenses(List.of("B"))
                .criticalLicenses(List.of())
                .contentBuilderQuestionId(referencedRemovedCbId)
                .isActive(true)
                .build();

        RemoteQuestion updatedRemote = new RemoteQuestion(
                existingUpdateCbId,
                1,
                1,
                "Updated text",
                List.of(new RemoteOption("A", "Updated option")),
                "A",
                false,
                List.of("B"),
                List.of(),
                "Updated exp",
                null
        );
        RemoteQuestion insertedRemote = new RemoteQuestion(
                newInsertCbId,
                601,
                3,
                "Brand new question",
                List.of(new RemoteOption("A", "Opt A"), new RemoteOption("B", "Opt B")),
                "B",
                true,
                List.of("B"),
                List.of("B"),
                "New exp",
                null
        );

        when(client.fetchCatalog(CURRENT_BANK))
                .thenReturn(new RemoteBank(CURRENT_BANK, List.of(updatedRemote, insertedRemote)));
        when(questionRepository.findByBankVersion(CURRENT_BANK))
                .thenReturn(List.of(toUpdate, unreferencedRemoved, referencedRemoved));
        when(questionRepository.save(any(Question.class)))
                .thenAnswer(inv -> {
                    Question q = inv.getArgument(0);
                    if (q.getId() == null) {
                        q.setId(601);
                    }
                    return q;
                });

        when(jdbcTemplate.queryForObject(
                anyString(),
                eq(Boolean.class),
                eq(102), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt()
        )).thenReturn(Boolean.FALSE);
        when(jdbcTemplate.queryForObject(
                anyString(),
                eq(Boolean.class),
                eq(103), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt()
        )).thenReturn(Boolean.TRUE);

        UUID presetId = UUID.randomUUID();
        doAnswer(inv -> {
            RowCallbackHandler handler = inv.getArgument(1);
            ResultSet rs = mock(ResultSet.class);
            when(rs.getObject("id", UUID.class)).thenReturn(presetId);
            when(rs.getString("code")).thenReturn("B-01");
            when(rs.getString("title")).thenReturn("De co dinh B - So 1");
            when(rs.getString("license_class")).thenReturn("B");
            when(rs.getInt("question_id")).thenReturn(103);
            handler.processRow(rs);
            return null;
        }).when(jdbcTemplate).query(anyString(), any(RowCallbackHandler.class), eq(CURRENT_BANK));

        Cache cache = mock(Cache.class);
        when(cacheManager.getCacheNames()).thenReturn(List.of("questionBank"));
        when(cacheManager.getCache("questionBank")).thenReturn(cache);

        SyncReport report = syncService.syncCurrentBank();

        assertThat(report.bankVersion()).isEqualTo(CURRENT_BANK);
        assertThat(report.totalFromSource()).isEqualTo(2);
        assertThat(report.inserted()).isEqualTo(1);
        assertThat(report.updated()).isEqualTo(1);
        assertThat(report.deleted()).isEqualTo(1);
        assertThat(report.deactivated()).isEqualTo(1);
        assertThat(report.replacementRequired()).isTrue();
        assertThat(report.affectedPresets())
                .containsExactly(new PresetWarning(presetId, "B-01", "De co dinh B - So 1", "B", 1, List.of(103)));
        assertThat(report.quotaWarnings()).isNotEmpty();

        assertThat(toUpdate.getQuestionText()).isEqualTo("Updated text");
        assertThat(toUpdate.getExplanation()).isEqualTo("Updated exp");
        assertThat(referencedRemoved.getIsActive()).isFalse();
        assertThat(referencedRemoved.getDeletedAt()).isNotNull();

        verify(questionRepository).delete(unreferencedRemoved);
        verify(questionRepository).flush();
        verify(cache).clear();
    }

    @Test
    void syncCurrentBank_rebindsSeededLegacyContentBuilderUuidBySourceQuestionIdWithoutDuplication() {
        UUID seededPlaceholderUuid = UUID.randomUUID();
        UUID actualContentBuilderUuid = UUID.randomUUID();

        Question seededQuestion = Question.builder()
                .id(601)
                .chapter(1)
                .questionText("Old seeded text")
                .options("[{\"label\":\"A\",\"text\":\"Old\"}]")
                .correctAnswer("A")
                .isCritical(false)
                .explanation("Old exp")
                .bankVersion(CURRENT_BANK)
                .sourceQuestionId(1)
                .applicableLicenses(List.of("B"))
                .criticalLicenses(List.of())
                .contentBuilderQuestionId(seededPlaceholderUuid)
                .isActive(true)
                .build();

        RemoteQuestion remoteItem = new RemoteQuestion(
                actualContentBuilderUuid,
                1,
                1,
                "Synced from CB",
                List.of(new RemoteOption("A", "Option A")),
                "A",
                false,
                List.of("B"),
                List.of(),
                "Synced exp",
                null
        );

        when(client.fetchCatalog(CURRENT_BANK))
                .thenReturn(new RemoteBank(CURRENT_BANK, List.of(remoteItem)));
        when(questionRepository.findByBankVersion(CURRENT_BANK))
                .thenReturn(List.of(seededQuestion));
        when(questionRepository.save(any(Question.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(cacheManager.getCacheNames()).thenReturn(List.of());

        SyncReport report = syncService.syncCurrentBank();

        assertThat(report.inserted()).isZero();
        assertThat(report.updated()).isEqualTo(1);
        assertThat(report.deleted()).isZero();
        assertThat(report.deactivated()).isZero();
        assertThat(seededQuestion.getContentBuilderQuestionId()).isEqualTo(actualContentBuilderUuid);
        assertThat(seededQuestion.getQuestionText()).isEqualTo("Synced from CB");
        assertThat(seededQuestion.getIsActive()).isTrue();
    }

    @Test
    void questionSnapshotHelper_preservesOriginalContentAfterLiveMutationAndDeactivation() {
        UUID mediaId = UUID.randomUUID();
        Question original = Question.builder()
                .id(55)
                .sourceQuestionId(55)
                .chapter(2)
                .questionText("Original frozen text")
                .options("[{\"label\":\"A\",\"text\":\"Original option A\"}]")
                .correctAnswer("A")
                .isCritical(true)
                .explanation("Original explanation")
                .bankVersion(CURRENT_BANK)
                .mediaFileId(mediaId)
                .isActive(true)
                .build();

        String snapshotJson = QuestionSnapshotHelper.encode(objectMapper, original);
        assertThat(snapshotJson).isNotBlank();

        ExamAnswer answer = ExamAnswer.builder()
                .questionId(55)
                .selectedAnswer("A")
                .isCorrect(true)
                .questionSnapshot(snapshotJson)
                .build();

        Question mutatedInactiveLive = Question.builder()
                .id(55)
                .sourceQuestionId(55)
                .chapter(2)
                .questionText("Mutated text")
                .options("[{\"label\":\"B\",\"text\":\"Mutated option B\"}]")
                .correctAnswer("B")
                .isCritical(false)
                .explanation("Mutated explanation")
                .bankVersion(CURRENT_BANK)
                .isActive(false)
                .build();

        Question resolved = QuestionSnapshotHelper.resolve(objectMapper, answer, mutatedInactiveLive);

        assertThat(resolved.getQuestionText()).isEqualTo("Original frozen text");
        assertThat(resolved.getOptions()).contains("Original option A");
        assertThat(resolved.getCorrectAnswer()).isEqualTo("A");
        assertThat(resolved.getIsCritical()).isTrue();
        assertThat(resolved.getExplanation()).isEqualTo("Original explanation");
        assertThat(resolved.getMediaFileId()).isEqualTo(mediaId);
        assertThat(resolved.getIsActive()).isFalse();
    }

    @Test
    void replacePresetQuestion_replacesInactiveQuestionAndValidatesPublishedPreset() {
        UUID presetId = UUID.randomUUID();
        PresetExamSet publishedPreset = PresetExamSet.builder()
                .id(presetId)
                .code("B-01")
                .title("De 1")
                .licenseClass("B")
                .bankVersion(CURRENT_BANK)
                .totalQuestions(30)
                .durationMinutes(20)
                .status(PresetExamSetStatus.PUBLISHED)
                .displayOrder(1)
                .hasMissingQuestions(true)
                .build();
        PresetExamSet clearedPreset = PresetExamSet.builder()
                .id(presetId)
                .code("B-01")
                .title("De 1")
                .licenseClass("B")
                .bankVersion(CURRENT_BANK)
                .totalQuestions(30)
                .durationMinutes(20)
                .status(PresetExamSetStatus.PUBLISHED)
                .displayOrder(1)
                .hasMissingQuestions(false)
                .build();

        Question inactiveOld = Question.builder()
                .id(103)
                .bankVersion(CURRENT_BANK)
                .isActive(false)
                .build();
        Question activeReplacement = Question.builder()
                .id(601)
                .bankVersion(CURRENT_BANK)
                .isActive(true)
                .build();

        when(presetExamSetRepository.findById(presetId))
                .thenReturn(Optional.of(publishedPreset))
                .thenReturn(Optional.of(clearedPreset));
        when(questionRepository.findById(103)).thenReturn(Optional.of(inactiveOld));
        when(questionRepository.findById(601)).thenReturn(Optional.of(activeReplacement));
        when(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM preset_exam_set_questions WHERE preset_exam_set_id = ? AND question_id = ?",
                Integer.class,
                presetId,
                103
        )).thenReturn(1);
        when(jdbcTemplate.queryForObject(
                "SELECT set_config('dts.allow_preset_question_replace', 'true', true)",
                String.class
        )).thenReturn("true");

        PresetReplacementResult result = syncService.replacePresetQuestion(presetId, 103, 601);

        assertThat(result.presetSetId()).isEqualTo(presetId);
        assertThat(result.code()).isEqualTo("B-01");
        assertThat(result.replacedQuestionId()).isEqualTo(103);
        assertThat(result.newQuestionId()).isEqualTo(601);
        assertThat(result.hasMissingQuestions()).isFalse();

        verify(jdbcTemplate).update(
                "UPDATE preset_exam_set_questions SET question_id = ? WHERE preset_exam_set_id = ? AND question_id = ?",
                601,
                presetId,
                103
        );
        verify(presetExamSetValidator).validate(publishedPreset);
    }

    @Test
    void clientRequireSyncAccess_acceptsValidContentBuilderJwtAndRejectsInvalidOrMissing() throws Exception {
        ContentBuilderQuestionClient tokenClient = new ContentBuilderQuestionClient(
                "http://content-builder:8082",
                new JwtValidationProperties(TEST_SECRET_B64, "dts-identity"),
                objectMapper
        );

        String validToken = mintSyncToken(TEST_SECRET_B64, "dts:practice:question-sync:v1", "dts-content-builder");
        tokenClient.requireSyncAccess(validToken);

        String wrongContextToken = mintSyncToken(TEST_SECRET_B64, "dts:other:context:v1", "dts-content-builder");
        String wrongIssuerToken = mintSyncToken(TEST_SECRET_B64, "dts:practice:question-sync:v1", "attacker");

        assertThatThrownBy(() -> tokenClient.requireSyncAccess(null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tokenClient.requireSyncAccess("  "))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tokenClient.requireSyncAccess(wrongContextToken))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> tokenClient.requireSyncAccess(wrongIssuerToken))
                .isInstanceOf(AccessDeniedException.class);
    }

    private static String mintSyncToken(String encodedSecret, String context, String issuer) throws Exception {
        byte[] rootKey = Base64.getDecoder().decode(encodedSecret);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(rootKey, "HmacSHA256"));
        SecretKey derived = new SecretKeySpec(mac.doFinal(context.getBytes(StandardCharsets.UTF_8)), "HmacSHA256");

        Instant now = Instant.now();
        return Jwts.builder()
                .header().type("dts-service+jwt").and()
                .issuer(issuer)
                .subject("content-builder-sync")
                .audience().add("dts-practice").and()
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(30)))
                .id(UUID.randomUUID().toString())
                .claim("purpose", "PRACTICE_QUESTION_SYNC")
                .signWith(derived, Jwts.SIG.HS256)
                .compact();
    }
}
