package com.recommendosu.backend.osu;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;

/**
 * Shared token-bucket rate limiter for outbound osu! API v2 traffic (60 req/min, burst 4).
 * Foreground callers reserve a slot under the lock and sleep outside it; background workers
 * only consume a slot when the bucket is full and no foreground request ran for {@code backgroundIdleSeconds}.
 */
public final class RateLimiter {
    public static final int REQUESTS_PER_MINUTE = 60;
    public static final int REQUEST_BURST = 4;

    // Steady-state refill rate leaves headroom for REQUEST_BURST within each 60-second window.
    public static final RateLimiter SHARED = new RateLimiter(
            REQUEST_BURST, 60.0 / (REQUESTS_PER_MINUTE - REQUEST_BURST), 2.0
    );

    private final int burst;
    private final double intervalSeconds, backgroundIdleSeconds;
    private final DoubleSupplier clock;
    private final DoubleConsumer sleeper;
    private double tokens, updatedSec, lastForegroundSec = Double.NEGATIVE_INFINITY;

    /**
     * Creates a rate limiter backed by {@link System#nanoTime()} and {@link Thread#sleep(long)}.
     *
     * @param burst maximum concurrent burst capacity
     * @param intervalSeconds steady-state seconds required to refill one token
     * @param backgroundIdleSeconds foreground idle window required before background callers may take a token
     */
    public RateLimiter(int burst, double intervalSeconds, double backgroundIdleSeconds) {
        this(burst, intervalSeconds, backgroundIdleSeconds, () -> System.nanoTime() / 1e9, RateLimiter::sleepSeconds);
    }

    /**
     * Creates a rate limiter with injectable monotonic clock and sleep callback (used by tests).
     *
     * @param burst maximum burst capacity
     * @param intervalSeconds seconds per refilled token
     * @param backgroundIdleSeconds minimum foreground idle window for background acquisition
     * @param clock monotonic clock supplier returning seconds
     * @param sleeper sleep callback accepting wait duration in seconds
     */
    public RateLimiter(
            int burst, double intervalSeconds, double backgroundIdleSeconds,
            DoubleSupplier clock, DoubleConsumer sleeper
    ) {
        this.burst = burst;
        this.intervalSeconds = intervalSeconds;
        this.backgroundIdleSeconds = backgroundIdleSeconds;
        this.clock = clock;
        this.sleeper = sleeper;
        this.tokens = burst;
        this.updatedSec = clock.getAsDouble();
    }

    /** @return maximum burst token capacity */
    public int burst() { return burst; }

    /** @return steady-state refill interval in seconds per token */
    public double intervalSeconds() { return intervalSeconds; }

    private void refill(double now) {
        tokens = intervalSeconds > 0.0 ? Math.min(burst, tokens + (now - updatedSec) / intervalSeconds) : burst;
        updatedSec = now;
    }

    /**
     * Acquires one foreground token, sleeping outside the monitor if the bucket is currently in deficit.
     *
     * @throws IllegalStateException if the calling thread is interrupted while sleeping
     */
    public void acquire() {
        double waitSeconds;
        synchronized (this) {
            double now = clock.getAsDouble();
            refill(now);
            lastForegroundSec = now;
            tokens -= 1.0;
            waitSeconds = tokens < 0.0 ? -tokens * intervalSeconds : 0.0;
        }
        if (waitSeconds > 0.0) {
            sleeper.accept(waitSeconds);
        }
    }

    /**
     * Acquires one background token only once the bucket is completely full and foreground traffic
     * has been idle for at least {@code backgroundIdleSeconds}.
     *
     * @throws IllegalStateException if the calling thread is interrupted while waiting
     */
    public void acquireBackground() {
        double sleepStep = Math.max(intervalSeconds, 0.25);
        while (true) {
            synchronized (this) {
                double now = clock.getAsDouble();
                refill(now);
                if (tokens >= burst && (now - lastForegroundSec) >= backgroundIdleSeconds) {
                    tokens -= 1.0;
                    return;
                }
            }
            sleeper.accept(sleepStep);
        }
    }

    private static void sleepSeconds(double seconds) {
        if (seconds <= 0.0) {
            return;
        }
        try {
            Thread.sleep((long) Math.ceil(seconds * 1000.0));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for osu! API rate limit", e);
        }
    }
}
