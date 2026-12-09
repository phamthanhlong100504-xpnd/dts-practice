package com.dts.practice.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ChapterOverviewSyncDto(
        String licenseClass,
        String bankVersion,
        Integer totalQuestions,
        Integer learnedQuestions,
        List<ChapterItemSyncDto> chapters
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChapterItemSyncDto(
            Integer chapterId,
            Integer totalQuestions,
            Integer learnedQuestions,
            String status
    ) {}
}
