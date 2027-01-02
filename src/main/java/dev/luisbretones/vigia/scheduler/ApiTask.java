package dev.luisbretones.vigia.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;

/**
 * Abre la API y, si no puede, lo reintenta en cada pasada. No abrirla no puede
 * impedir que se vigile lo demás.
 */
final class ApiTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(ApiTask.class);
	private static final String DOWN_ALERT = "🔴 Vigía no puede abrir su API: los trabajos no pueden avisar."
			+ " Sigue reintentando.";
	private static final String RECOVERY_ALERT = "🟢 Vigía ha abierto su API: los trabajos ya pueden avisar.";

	private final Runnable open;
	private final ServiceStateMachine machine = new ServiceStateMachine(1);

	ApiTask(Runnable open, AlertNotifier notifier) {
		super("API", notifier, null);
		this.open = open;
	}

	@Override
	void examine() {
		// los textos se preparan antes de cambiar el estado, como en MonitorTask
		String alertIfDown = pendingWith(DOWN_ALERT);
		String alertIfRecovered = pendingWith(RECOVERY_ALERT);
		AlertEvent event = machine.onResult(opens());
		if (event == AlertEvent.WENT_DOWN) {
			changePending(alertIfDown);
		} else if (event == AlertEvent.RECOVERED) {
			changePending(alertIfRecovered);
		}
		saveAndSend();
	}

	@Override
	boolean healthy() {
		return machine.status() == ServiceStatus.UP;
	}

	@Override
	void store(String pendingAlert) {
		// vacío a propósito: tras un reinicio se vuelve a intentar desde cero
	}

	/** Con la API ya abierta, {@code open} no hace nada. */
	private boolean opens() {
		try {
			open.run();
			return true;
		} catch (Throwable e) {
			logSafely(() -> log.error("no se pudo abrir la API: {}", typeOf(e)));
			return false;
		}
	}
}
