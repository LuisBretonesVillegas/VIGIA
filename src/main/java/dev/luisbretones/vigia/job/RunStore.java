package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Ejecuciones recibidas de los trabajos. */
public interface RunStore {

	SaveResult save(String jobId, UUID runId, RunOutcome outcome);

	/** El éxito más reciente de los no descartados. No mira el reloj. */
	Optional<Instant> lastSuccess(String jobId);

	/** El FAIL más reciente de los no descartados. No mira el reloj. */
	Optional<Instant> lastFailure(String jobId);

	/**
	 * Descarta para siempre los éxitos recibidos más de 5 minutos después de now y
	 * devuelve cuántos se descartan ahora.
	 */
	int discardFutureSuccesses(String jobId, Instant now);

	/** Como discardFutureSuccesses(), pero solo con los FAIL. */
	int discardFutureFailures(String jobId, Instant now);
}
