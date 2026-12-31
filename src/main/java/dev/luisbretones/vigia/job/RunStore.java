package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Ejecuciones recibidas de los trabajos. */
public interface RunStore {

	SaveResult save(String jobId, UUID runId, RunOutcome outcome);

	Optional<Instant> lastSuccess(String jobId);
}
