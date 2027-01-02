package dev.luisbretones.vigia.api;

import java.time.Instant;
import java.util.UUID;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;

/** Quien guarda los avisos. Al volver, el aviso ya está en la base. */
public interface CheckinReceiver {

	SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt);

	/**
	 * Con el tamaño de la copia en bytes; null si no se sabe. Quien no lo guarda,
	 * no lo necesita.
	 */
	default SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
		return receive(jobId, runId, outcome, finishedAt);
	}

	/** El trabajo ha empezado. Al volver, ya está en la base. */
	default void start(String jobId, UUID runId) {
		throw new UnsupportedOperationException();
	}
}
