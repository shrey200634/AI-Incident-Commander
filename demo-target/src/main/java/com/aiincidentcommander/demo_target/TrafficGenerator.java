package com.aiincidentcommander.demo_target;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls /work a few times per second so the service always has traffic.
 * Without traffic there are no request metrics, and nothing for the agent to notice.
 */
@Component
public class TrafficGenerator {

    private final RestClient client;

    public TrafficGenerator(@Value("${server.port:8090}") int port) {
        this.client = RestClient.create("http://localhost:" + port);
    }

    @Scheduled(fixedRate = 250, initialDelay = 5000)
    public void callWork() {
        try {
            client.get().uri("/work").retrieve().toBodilessEntity();
        } catch (Exception ignored) {
            // Failures are expected while a fault is injected; the metrics record them.
        }
    }
}
