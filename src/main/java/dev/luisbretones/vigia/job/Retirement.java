package dev.luisbretones.vigia.job;

import java.time.Instant;

/**
 * Una retirada aún sin avisar. watchedAgain: el trabajo ya se vigila otra vez.
 */
public record Retirement(String jobId, Instant at, boolean watchedAgain) {
}
