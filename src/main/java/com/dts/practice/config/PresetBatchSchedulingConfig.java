package com.dts.practice.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration
class PresetBatchSchedulingConfig {
    @Bean("presetBatchScheduler")
    ThreadPoolTaskScheduler presetBatchScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("practice-preset-batch-");
        return scheduler;
    }
}
