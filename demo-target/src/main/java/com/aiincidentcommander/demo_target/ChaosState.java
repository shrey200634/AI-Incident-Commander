package com.aiincidentcommander.demo_target;

import org.springframework.stereotype.Component;

/**
 * Holds the current fault settings in memory.
 * Because nothing is saved to disk, restarting the service clears the fault.
 */
@Component
public class ChaosState {

    private volatile double errorRate = 0.0; // 0.0 = never fail, 1.0 = always fail
    private volatile long latencyMs = 0;     // extra delay added to every request

    public double getErrorRate() {
        return errorRate;
    }

    public void setErrorRate(double errorRate) {
        this.errorRate = Math.max(0.0, Math.min(1.0, errorRate));
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(long latencyMs) {
        this.latencyMs = Math.max(0, Math.min(5000, latencyMs));
    }

    public void reset() {
        this.errorRate = 0.0;
        this.latencyMs = 0;
    }
}
