package com.aiincidentcommander.demo_target;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** The "normal work" this service does. Its behaviour depends on the chaos settings. */
@RestController
public class WorkController {

    private final ChaosState chaos;

    public WorkController(ChaosState chaos) {
        this.chaos = chaos;
    }

    @GetMapping("/work")
    public Map<String, Object> work() throws InterruptedException {
        long delay = chaos.getLatencyMs();
        if (delay > 0) {
            Thread.sleep(delay);
        }
        if (ThreadLocalRandom.current().nextDouble() < chaos.getErrorRate()) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Injected failure");
        }
        return Map.of("status", "ok", "delayMs", delay);
    }
}
