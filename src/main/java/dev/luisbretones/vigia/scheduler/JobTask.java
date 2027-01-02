package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.SequencedSet;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobReading;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SizeReading;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;

/** El vigilante de un trabajo. */
final class JobTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(JobTask.class);
	private static final DateTimeFormatter MADRID_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
			.withZone(ZoneId.of("Europe/Madrid"));
	private static final int REMEMBERED_RUNS = 100;

	private final JobDefinition job;
	private final JobDeadlineCheck check;
	// con umbral 1: el plazo ya lleva la tolerancia
	private final ServiceStateMachine machine;
	private final JobStateStore store;
	// el último éxito que se conocía al caer: solo uno posterior recupera
	private Instant successAtFall;
	// los dos, bajo el cerrojo de la tarea: los toca también quien recibe
	private final SequencedSet<UUID> reportedRuns = new LinkedHashSet<>();
	private String contradictions;
	private boolean lastReadSucceeded;
	// null si en la última pasada no se pudo leer
	private JobReading lastReading;

	JobTask(JobDefinition job, JobDeadlineCheck check, JobState saved, AlertNotifier notifier, JobStateStore store) {
		super(job.id(), notifier, saved.pendingAlert());
		this.job = job;
		this.check = check;
		this.machine = new ServiceStateMachine(1, saved.status());
		this.store = store;
		this.successAtFall = saved.lastSuccess();
	}

	/** La llama otro hilo que el de la tarea. */
	synchronized void reportContradiction(UUID runId, RunOutcome repeated) {
		if (reportedRuns.contains(runId)) {
			return;
		}
		String results = repeated == RunOutcome.FAIL
				? "Vale el primero: terminó bien. El segundo: falló."
				: "Vale el primero: falló. El segundo: terminó bien.";
		contradictions = AlertText.append(contradictions, AlertText.singleLine(
				"⚠️ " + job.id() + ": la ejecución " + runId + " ha llegado con dos resultados. " + results));
		reportedRuns.add(runId);
		if (reportedRuns.size() > REMEMBERED_RUNS) {
			reportedRuns.removeFirst();
		}
	}

	private synchronized boolean collectContradictions() {
		if (contradictions == null || !queueIfNothingPending(contradictions)) {
			return false;
		}
		// se borra después: si lo anterior falla, sigue apuntado
		contradictions = null;
		return true;
	}

	/** Si en la última pasada se pudo leer el trabajo. */
	boolean lastReadSucceeded() {
		return lastReadSucceeded;
	}

	/** Solo vale si lastReadSucceeded(). */
	JobSummary summary() {
		return new JobSummary(machine.status(), lastReading.verdict().deadline(),
				lastReading.lastSuccess().orElse(null), job.size() != null, lastReading.size());
	}

	@Override
	void examine() {
		lastReadSucceeded = false;
		lastReading = null;
		// antes de leer: la lectura puede fallar o Vigía pararse a la mitad. Se guarda
		// fuera del cerrojo para no frenar a quien recibe
		if (collectContradictions()) {
			save();
		}
		JobReading reading;
		try {
			reading = check.read(job);
			lastReading = reading;
			lastReadSucceeded = reading.startsError() == null && reading.sizesError() == null;
		} catch (DataAccessException e) {
			// sin respuesta de la base no hay veredicto: nada cambia
			logSafely(
					() -> log.error("no se pudo comprobar el trabajo '{}': {}", job.id(), DatabaseErrors.describe(e)));
			saveAndSend();
			return;
		}
		if (Thread.currentThread().isInterrupted()) {
			logSafely(() -> log.info("trabajo '{}' descartado: Vigía se está parando", job.id()));
			return;
		}

		if (reading.startsError() != null) {
			logSafely(() -> log.error("no se sabe si el trabajo '{}' está atascado: {}", job.id(),
					DatabaseErrors.describe(reading.startsError())));
		}
		if (reading.sizesError() != null) {
			logSafely(() -> log.error("no se sabe si la copia del trabajo '{}' es demasiado pequeña: {}", job.id(),
					DatabaseErrors.describe(reading.sizesError())));
		}
		Instant success = reading.lastSuccess().orElse(null);
		if (machine.status() == ServiceStatus.DOWN) {
			forgetDiscardedSuccess(success);
		}
		// el texto se prepara antes de cambiar el estado, como en MonitorTask
		String deadline = MADRID_TIME.format(reading.verdict().deadline());
		Instant failure = reading.failure().orElse(null);
		boolean overdue = reading.verdict().overdue();
		Instant stuck = reading.stuckSince().orElse(null);
		SizeReading size = reading.size();
		boolean tooSmall = size != null && size.tooSmall();
		// un solo estado: fallo, plazo vencido, tamaño y atasco son el mismo incidente
		if (failure != null || overdue || tooSmall || stuck != null) {
			String reason;
			if (failure != null) {
				reason = "ha avisado de que falló (" + MADRID_TIME.format(failure) + ")";
			} else if (overdue) {
				reason = "no ha llegado el aviso de que terminó bien. Plazo: " + deadline;
			} else if (tooSmall) {
				reason = "la última copia ocupa demasiado poco. Recibido: " + AlertText.size(size.bytes())
						+ ". Referencia: " + AlertText.size(size.reference()) + ". Mínimo aceptado: "
						+ AlertText.size(size.minimum()) + ". Si el cambio es bueno, pon size_since en el YAML.";
			} else {
				reason = "ha empezado y no ha terminado a tiempo. Empezó: " + MADRID_TIME.format(stuck) + ". Límite: "
						+ MADRID_TIME.format(stuck.plus(job.maxRuntime()));
			}
			String alertIfDown = pendingWith("🔴 " + job.id() + ": " + reason);
			if (machine.onResult(false) == AlertEvent.WENT_DOWN) {
				changePending(alertIfDown);
				successAtFall = success;
			}
		} else if (reading.sizesError() == null && (machine.status() == ServiceStatus.UP || isNewSuccess(success))) {
			// estar en plazo no basta: un caído necesita además un éxito nuevo. Sin
			// saber su tamaño, ese éxito puede no ser bueno
			String recovery = AlertText.singleLine("🟢 " + job.id() + " se ha recuperado. Próximo plazo: " + deadline);
			if (machine.onResult(true) == AlertEvent.RECOVERED) {
				holdRecovery(recovery);
				successAtFall = null;
			}
		}
		logSafely(() -> log.info("trabajo '{}' -> {} (plazo {})", job.id(),
				failure != null
						? "FALLO"
						: overdue ? "VENCIDO" : tooSmall ? "PEQUEÑA" : stuck != null ? "ATASCADO" : "en plazo",
				deadline));

		saveAndSend();
	}

	/**
	 * Si el último éxito válido ha retrocedido, el apuntado al caer se descartó por
	 * futuro: dejarlo impediría recuperarse con los éxitos buenos.
	 */
	private void forgetDiscardedSuccess(Instant success) {
		if (successAtFall != null && (success == null || success.isBefore(successAtFall))) {
			successAtFall = success;
			markUnsaved();
		}
	}

	private boolean isNewSuccess(Instant success) {
		return success != null && (successAtFall == null || success.isAfter(successAtFall));
	}

	@Override
	boolean healthy() {
		return lastReadSucceeded;
	}

	/**
	 * Sin lectura no se sabe. Con una lectura a medias, caído sigue siendo caído,
	 * pero no se puede decir que está bien. Tampoco si no ha terminado bien desde
	 * que se vigila: nuevo, repuesto o con la base recién hecha, está en plazo sin
	 * ninguna copia que lo demuestre.
	 */
	@Override
	Health health() {
		if (lastReading == null) {
			return Health.UNKNOWN;
		}
		Health known = Health.of(machine.status());
		boolean proven = lastReadSucceeded && lastReading.successWhileWatched();
		return known == Health.GOOD && !proven ? Health.UNKNOWN : known;
	}

	@Override
	void store(String pendingAlert) {
		store.save(job.id(), new JobState(machine.status(), pendingAlert, successAtFall));
	}
}
