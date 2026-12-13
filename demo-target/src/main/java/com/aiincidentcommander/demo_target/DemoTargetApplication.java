package com.aiincidentcommander.demo_target;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * A deliberately simple service for the AI Incident Commander to watch.
 * It can be told to respond slowly or to fail, so there is a real fault to diagnose.
 */
@SpringBootApplication
@EnableScheduling
public class DemoTargetApplication {

    public static void main(String[] args) {
        SpringApplication.run(DemoTargetApplication.class, args);
    }
}
