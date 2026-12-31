package dev.luisbretones.vigia.job;

import java.time.Instant;

/** Si un trabajo está vencido y cuál es su plazo. */
public record JobVerdict(boolean overdue, Instant deadline) {
}
