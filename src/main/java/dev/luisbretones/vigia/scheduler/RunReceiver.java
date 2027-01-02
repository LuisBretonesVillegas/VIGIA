package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;

/** Recibe las ejecuciones que declara un trabajo. */
final class RunReceiver {

	private static final Logger log = LoggerFactory.getLogger(RunReceiver.class);

	private final JobDefinition job;
	private final RunStore store;
	private final JobTask watcher;

	RunReceiver(JobDefinition job, RunStore store, JobTask watcher) {
		this.job = job;
		this.store = store;
		this.watcher = watcher;
	}

	SaveResult receive(UUID runId, RunOutcome outcome, Instant finishedAt) {
		return receive(runId, outcome, finishedAt, null);
	}

	SaveResult receive(UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
		if (job.size() != null && outcome == RunOutcome.SUCCESS && bytes == null) {
			AlertingTask.logSafely(
					() -> log.warn("trabajo '{}': un éxito sin tamaño no se admite con 'anomaly'", job.id()));
			return SaveResult.SIZE_MISSING;
		}
		SaveResult result = store.save(job.id(), runId, outcome, finishedAt, bytes);
		if (result == SaveResult.REPEATED_DIFFERENT) {
			// primero el aviso: un fallo del log no puede perderlo
			watcher.reportContradiction(runId, outcome);
			AlertingTask.logSafely(
					() -> log.warn("trabajo '{}': la ejecución {} ha llegado con dos resultados", job.id(), runId));
		}
		return result;
	}
}
