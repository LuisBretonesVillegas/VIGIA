package dev.luisbretones.vigia.scheduler;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.Retirement;
import dev.luisbretones.vigia.job.RetirementStore;
import dev.luisbretones.vigia.persistence.DatabaseErrors;

/** Avisa de los trabajos que se han dejado de vigilar. */
final class RetirementTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(RetirementTask.class);
	private static final DateTimeFormatter MADRID = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
			.withZone(ZoneId.of("Europe/Madrid"));

	private final RetirementStore store;
	// las del aviso en curso: no se leen más hasta marcarlas
	private List<Retirement> inFlight = List.of();

	RetirementTask(RetirementStore store, AlertNotifier notifier) {
		super("trabajos retirados", notifier, null);
		this.store = store;
	}

	@Override
	void examine() {
		if (inFlight.isEmpty()) {
			List<Retirement> read;
			try {
				read = store.unreported();
			} catch (DataAccessException e) {
				logSafely(
						() -> log.error("no se pudieron leer los trabajos retirados: {}", DatabaseErrors.describe(e)));
				return;
			}
			if (read.isEmpty()) {
				return;
			}
			String alert = AlertText.append(null, AlertText.singleLine(message(read)));
			inFlight = read;
			queueIfNothingPending(alert);
		}
		saveAndSend();
	}

	/** Sin nada pendiente, el aviso ya se ha enviado: se puede marcar. */
	@Override
	void store(String pendingAlert) {
		if (pendingAlert == null && !inFlight.isEmpty()) {
			store.markReported(inFlight);
			inFlight = List.of();
		}
	}

	private static String message(List<Retirement> retirements) {
		List<String> jobs = retirements.stream().map(r -> r.jobId() + " (" + MADRID.format(r.at())
				+ (r.watchedAgain() ? ", ya se vigila otra vez" : "") + ")").toList();
		return "⚠️ Vigía ha dejado de vigilar " + retirements.size() + " trabajo(s) que ya no están en el checks.yml: "
				+ AlertText.list(jobs);
	}
}
