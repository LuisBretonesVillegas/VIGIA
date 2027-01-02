package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Ejecuciones recibidas de los trabajos. */
public interface RunStore {

	/**
	 * finishedAt es la hora de fin según el equipo del trabajo. Solo se compara con
	 * las de ese mismo trabajo: un éxito que terminó antes que un fallo ya
	 * guardado, o a la vez, se guarda sin que cuente, y un fallo que terminó antes
	 * que un éxito ya guardado, también. Null si no se sabe: entonces no se
	 * compara.
	 */
	SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt);

	/** Con el tamaño de la copia en bytes; null si no se sabe. */
	default SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
		if (bytes != null) {
			throw new UnsupportedOperationException();
		}
		return save(jobId, runId, outcome, finishedAt);
	}

	/** Una ejecución sin hora de fin conocida. */
	default SaveResult save(String jobId, UUID runId, RunOutcome outcome) {
		return save(jobId, runId, outcome, null);
	}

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

	/** El trabajo ha empezado. Repetir el run_id no cambia la primera hora. */
	default void saveStart(String jobId, UUID runId) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Cuándo empezó la ejecución que sigue abierta: el último inicio posterior a
	 * since, si no tiene final ni ha llegado después un éxito no descartado. Uno de
	 * más de 5 minutos después de now no cuenta.
	 */
	default Optional<Instant> openStart(String jobId, Instant since, Instant now) {
		throw new UnsupportedOperationException();
	}

	/**
	 * Lo que ocupan los éxitos no descartados recibidos de from a until, los dos
	 * incluidos y por orden de llegada. Null el que no lo dijo.
	 */
	default List<Long> sizes(String jobId, Instant from, Instant until) {
		throw new UnsupportedOperationException();
	}
}
