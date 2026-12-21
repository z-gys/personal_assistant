package ru.zgys.personalassistant;

import java.time.InstantSource;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@SpringBootApplication
@EnableScheduling
public class PersonalAssistantApplication {
    public static void main(String[] args) {
        SpringApplication application = new SpringApplication(PersonalAssistantApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.run(args);
    }

    @Bean
    InstantSource taskTime() {
        return InstantSource.system();
    }

    @Bean
    ThreadPoolTaskScheduler taskReminderScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("task-reminder-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler morningBriefScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("morning-brief-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler morningBriefRecoveryScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("brief-recovery-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler indexScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("obsidian-index-");
        return scheduler;
    }

    @Bean
    ThreadPoolTaskScheduler meetingImportScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("meeting-import-");
        return scheduler;
    }
}
