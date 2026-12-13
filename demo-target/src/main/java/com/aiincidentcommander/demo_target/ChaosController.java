package com.aiincidentcommander.demo_target;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Switches for breaking the service on purpose. */
@RestController
@RequestMapping("/chaos")
public class ChaosController {

    private final ChaosState chaos;

    public ChaosController(ChaosState chaos) {
        this.chaos = chaos;
    }

    @GetMapping
    public Map<String, Object> current() {
        return Map.of("errorRate", chaos.getErrorRate(), "latencyMs", chaos.getLatencyMs());
    }

    @PostMapping("/errors")
    public Map<String, Object> errors(@RequestParam("rate") double rate) {
        chaos.setErrorRate(rate);
        return current();
    }

    @PostMapping("/latency")
    public Map<String, Object> latency(@RequestParam("ms") long ms) {
        chaos.setLatencyMs(ms);
        return current();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        chaos.reset();
        return current();
    }
}
