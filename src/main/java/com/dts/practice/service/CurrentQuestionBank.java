package com.dts.practice.service;

import java.util.concurrent.atomic.AtomicReference;

public final class CurrentQuestionBank {

    public static final String DEFAULT_VERSION = "dts-2026-600-v1";
    private static final AtomicReference<String> CURRENT_VERSION = new AtomicReference<>(DEFAULT_VERSION);

    private CurrentQuestionBank() {
    }

    public static String currentVersion() {
        return CURRENT_VERSION.get();
    }

    public static void setCurrentVersion(String bankVersion) {
        if (bankVersion == null) {
            return;
        }
        String trimmed = bankVersion.trim();
        if (!trimmed.isEmpty() && !"legacy-v1".equalsIgnoreCase(trimmed)) {
            CURRENT_VERSION.set(trimmed);
        }
    }
}