package com.dts.practice.client;

import com.dts.practice.service.TheoryProgressDelivery;
import com.dts.practice.service.TheoryProgressEvent;
import com.dts.practice.service.CurrentQuestionBank;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.*;

@Service
@Slf4j
public class ProgressSyncClient {

    public static final String INTERNAL_KEY_PROPERTY =
            "${exam.progress-outbox.internal-key:${EXAM_PROGRESS_INTERNAL_KEY:dts-internal-secret-progress-2024}}";

    private final RestClient progressClient;
    private final TheoryProgressDelivery delivery;
    private final String internalKey;

    public ProgressSyncClient(
            RestClient.Builder builder, TheoryProgressDelivery delivery,
            @Value("${exam.progress-outbox.progress-url:${PROGRESS_SERVICE_URL:http://dts-progress:8083}}")
            String progressUrl,
            @Value(INTERNAL_KEY_PROPERTY)
            String internalKey
    ) {
        this.internalKey = internalKey;
        this.delivery = delivery;

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);

        this.progressClient = builder != null
                ? builder.baseUrl(progressUrl != null ? progressUrl : "http://dts-progress:8083")
                         .requestFactory(factory)
                         .build()
                : null;
    }

    public List<WrongQuestionSyncDto> getWrongQuestions(UUID userId, String licenseClass) {
        if (progressClient == null) return List.of();
        try {
            delivery.onStudyAccess(new TheoryProgressEvent.Scope(userId, licenseClass, CurrentQuestionBank.currentVersion()));
            ApiResponseDto<List<WrongQuestionSyncDto>> response = progressClient.get()
                    .uri("/internal/v1/practice/users/{userId}/wrong-questions?licenseClass={license}", userId, licenseClass)
                    .header("X-DTS-Internal-Key", internalKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<List<WrongQuestionSyncDto>>>() {});
            return response != null && response.data() != null ? response.data() : List.of();
        } catch (Exception ex) {
            log.warn("Could not fetch wrong questions from dts-progress for user {}: {}", userId, ex.getMessage());
            return List.of();
        }
    }

    public CriticalOverviewSyncDto getCriticalOverview(UUID userId, String licenseClass) {
        if (progressClient == null) return null;
        try {
            delivery.onStudyAccess(new TheoryProgressEvent.Scope(userId, licenseClass, CurrentQuestionBank.currentVersion()));
            ApiResponseDto<CriticalOverviewSyncDto> response = progressClient.get()
                    .uri("/internal/v1/practice/users/{userId}/critical-overview?licenseClass={license}", userId, licenseClass)
                    .header("X-DTS-Internal-Key", internalKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<CriticalOverviewSyncDto>>() {});
            return response != null ? response.data() : null;
        } catch (Exception ex) {
            log.warn("Could not fetch critical overview from dts-progress for user {}: {}", userId, ex.getMessage());
            return null;
        }
    }

    public Set<Integer> getBookmarks(UUID userId, String licenseClass) {
        if (progressClient == null) return Set.of();
        try {
            ApiResponseDto<List<Integer>> response = progressClient.get()
                    .uri("/internal/v1/practice/users/{userId}/bookmarks?licenseClass={license}", userId, licenseClass)
                    .header("X-DTS-Internal-Key", internalKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<List<Integer>>>() {});
            return response != null && response.data() != null ? new HashSet<>(response.data()) : Set.of();
        } catch (Exception ex) {
            log.warn("Could not fetch bookmarks from dts-progress for user {}: {}", userId, ex.getMessage());
            return Set.of();
        }
    }

    public ChapterOverviewSyncDto getChapterOverview(UUID userId, String licenseClass) {
        if (progressClient == null) return null;
        try {
            ApiResponseDto<ChapterOverviewSyncDto> response = progressClient.get()
                    .uri("/internal/v1/practice/users/{userId}/chapters/overview?licenseClass={license}", userId, licenseClass)
                    .header("X-DTS-Internal-Key", internalKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<ChapterOverviewSyncDto>>() {});
            return response != null ? response.data() : null;
        } catch (Exception ex) {
            log.warn("Could not fetch chapter overview from dts-progress for user {}: {}", userId, ex.getMessage());
            return null;
        }
    }

    public void syncQuestionProgress(
            UUID userId, String licenseClass, String bankVersion,
            Integer questionId, Integer chapterId, Boolean critical,
            String dimension, Boolean learned, Boolean needsReview, Instant studiedAt
    ) {
        syncQuestionProgress(
                userId, licenseClass, bankVersion, questionId, chapterId,
                critical, dimension, learned, needsReview, studiedAt, null, null
        );
    }

    public void syncQuestionProgress(
            UUID userId, String licenseClass, String bankVersion,
            Integer questionId, Integer chapterId, Boolean critical,
            String dimension, Boolean learned, Boolean needsReview, Instant studiedAt,
            String selectedAnswer, Boolean isCorrect
    ) {
        var scope = new TheoryProgressEvent.Scope(userId, licenseClass, bankVersion);
        delivery.enqueue(TheoryProgressEvent.study(scope, questionId, chapterId == null ? 1 : chapterId,
                Boolean.TRUE.equals(critical), dimension, learned, needsReview,
                studiedAt != null ? studiedAt : Instant.now(), selectedAnswer, isCorrect));
    }

    private static final String MP4_PATH = "/internal/v1/practice/simulation-progress/mp4-v2";

    public boolean pushMp4Snapshot(Map<String, Object> snapshot) {
        if (progressClient == null) return false;
        try {
            ApiResponseDto<Map<String, Boolean>> response = progressClient.post()
                    .uri(MP4_PATH).contentType(MediaType.APPLICATION_JSON)
                    .header("X-DTS-Internal-Key", internalKey).body(snapshot)
                    .retrieve().body(new ParameterizedTypeReference<>() {});
            return response != null && Boolean.TRUE.equals(response.success()) && response.data() != null
                    && Boolean.TRUE.equals(response.data().get("accepted"));
        } catch (Exception ex) {
            log.warn("MP4 v2 snapshot delivery failed ({})", ex.getClass().getSimpleName());
            return false;
        }
    }

    public List<UUID> mp4MarkedUsers(UUID after) {
        if (progressClient == null) throw new IllegalStateException("Progress not configured");
        ApiResponseDto<List<UUID>> response = progressClient.get()
                .uri(builder -> builder.path(MP4_PATH + "/marked-users")
                        .queryParamIfPresent("after", Optional.ofNullable(after)).build())
                .header("X-DTS-Internal-Key", internalKey)
                .retrieve().body(new ParameterizedTypeReference<>() {});
        if (response == null || !Boolean.TRUE.equals(response.success()) || response.data() == null) {
            throw new IllegalStateException("Missing MP4 bookmark scopes");
        }
        return response.data();
    }

    public Optional<List<SimulationProgressItemDto>> getSimulationProgress(UUID userId, String bankVersion) {
        if (progressClient == null || userId == null || bankVersion == null || bankVersion.isBlank()) {
            return Optional.empty();
        }
        try {
            ApiResponseDto<List<SimulationProgressItemDto>> response = progressClient.get()
                    .uri("/internal/v1/practice/users/{userId}/simulations/progress?bankVersion={bankVersion}",
                            userId, bankVersion.trim())
                    .header("X-DTS-Internal-Key", internalKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<ApiResponseDto<List<SimulationProgressItemDto>>>() {});
            if (response == null || !response.success() || response.data() == null) {
                return Optional.empty();
            }
            return Optional.of(response.data());
        } catch (Exception ex) {
            log.warn("Could not fetch simulation progress from dts-progress for user {} bank {}: {}",
                    userId, bankVersion, ex.getMessage());
            return Optional.empty();
        }
    }
}
