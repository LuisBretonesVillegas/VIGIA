package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;

/** El veredicto y el último éxito no descartado con el que se calculó. */
public record JobReading(JobVerdict verdict, Optional<Instant> lastSuccess) {
}
