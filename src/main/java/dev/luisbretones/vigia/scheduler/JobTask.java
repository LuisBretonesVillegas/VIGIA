package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobReading;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;

/** El vigilante de un trabajo. */
final class JobTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(JobTask.class);
	private static final DateTimeFormatter MADRID_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
			.withZone(ZoneId.of("Europe/Madrid"));

	private final JobDefinition job;
	private final JobDeadlineCheck check;
	// con umbral 1: el plazo ya lleva la tolerancia
	private final ServiceStateMachine machine;
	private final JobStateStore store;
	// el último éxito que se conocía al caer: solo uno posterior recupera
	private Instant successAtFall;

	JobTask(JobDefinition job, JobDeadlineCheck check, JobState saved, AlertNotifier notifier, JobStateStore store) {
		super(job.id(), notifier, saved.pendingAlert());
		this.job = job;
		this.check = check;
		this.machine = new ServiceStateMachine(1, saved.status());
		this.store = store;
		this.successAtFall = saved.lastSuccess();
	}

	@Override
	void examine() {
		JobReading reading;
		try {
			reading = check.read(job);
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

		Instant success = reading.lastSuccess().orElse(null);
		if (machine.status() == ServiceStatus.DOWN) {
			forgetDiscardedSuccess(success);
		}
		// el texto se prepara antes de cambiar el estado, como en MonitorTask
		String deadline = MADRID_TIME.format(reading.verdict().deadline());
		if (reading.verdict().overdue()) {
			String alertIfDown = pendingWith(
					"🔴 " + job.id() + ": no ha llegado el aviso de que terminó bien. Plazo: " + deadline);
			if (machine.onResult(false) == AlertEvent.WENT_DOWN) {
				changePending(alertIfDown);
				successAtFall = success;
			}
		} else if (machine.status() == ServiceStatus.UP || isNewSuccess(success)) {
			// estar en plazo no basta: un caído necesita además un éxito nuevo
			String recovery = AlertText.singleLine("🟢 " + job.id() + " se ha recuperado. Próximo plazo: " + deadline);
			if (machine.onResult(true) == AlertEvent.RECOVERED) {
				holdRecovery(recovery);
				successAtFall = null;
			}
		}
		logSafely(() -> log.info("trabajo '{}' -> {} (plazo {})", job.id(),
				reading.verdict().overdue() ? "VENCIDO" : "en plazo", deadline));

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
	void store(String pendingAlert) {
		store.save(job.id(), new JobState(machine.status(), pendingAlert, successAtFall));
	}
}
