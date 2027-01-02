package dev.luisbretones.vigia.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.ServiceStateMachine;

/** El vigilante de la base de datos. */
final class DatabaseTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(DatabaseTask.class);
	private static final String DOWN_ALERT = "🔴 Vigía no puede usar su base de datos. HTTP y ping se siguen vigilando."
			+ " Las recuperaciones esperan a que vuelva.";
	private static final String RECOVERY_ALERT = "🟢 Vigía vuelve a usar su base de datos.";

	private final Runnable probe;
	private final ServiceStateMachine machine = new ServiceStateMachine(3);
	private boolean answers;

	DatabaseTask(Runnable probe, AlertNotifier notifier) {
		super("base de datos", notifier, null);
		this.probe = probe;
	}

	@Override
	void examine() {
		answers = probeAnswers();
		if (Thread.currentThread().isInterrupted()) {
			logSafely(() -> log.info("comprobación de la base descartada: Vigía se está parando"));
			return;
		}

		// los textos se preparan antes de cambiar el estado, como en MonitorTask
		String alertIfDown = pendingWith(DOWN_ALERT);
		String alertIfRecovered = pendingWith(RECOVERY_ALERT);
		AlertEvent event = machine.onResult(answers);
		// la recuperación tampoco espera: aquí no hay nada que guardar antes
		if (event == AlertEvent.WENT_DOWN) {
			changePending(alertIfDown);
		} else if (event == AlertEvent.RECOVERED) {
			changePending(alertIfRecovered);
		}
		saveAndSend();
	}

	@Override
	boolean healthy() {
		return answers;
	}

	/** La última respuesta, sin esperar a las tres que hacen falta para avisar. */
	@Override
	Health health() {
		return answers ? Health.GOOD : Health.DOWN;
	}

	@Override
	void store(String pendingAlert) {
		// vacío a propósito: el estado de la base no se puede guardar en la base que
		// ha caído
	}

	private boolean probeAnswers() {
		try {
			probe.run();
			return true;
		} catch (Throwable e) {
			logSafely(() -> log.error("la base de datos no responde: {}", DatabaseErrors.describe(e)));
			return false;
		}
	}
}
