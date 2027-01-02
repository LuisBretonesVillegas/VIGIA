package dev.luisbretones.vigia.api;

import java.time.Instant;
import java.util.UUID;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;

/** Quien guarda los avisos. Al volver, el aviso ya está en la base. */
public interface CheckinReceiver {

	SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt);

	/** El trabajo ha empezado. Al volver, ya está en la base. */
	default void start(String jobId, UUID runId) {
		throw new UnsupportedOperationException();
	}
}
