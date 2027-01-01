package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;

/**
 * El veredicto, el último éxito no descartado con el que se calculó y el fallo
 * que manda.
 */
public record JobReading(JobVerdict verdict, Optional<Instant> lastSuccess, Optional<Instant> failure) {
}
