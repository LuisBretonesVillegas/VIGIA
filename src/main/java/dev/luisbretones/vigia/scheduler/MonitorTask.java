package dev.luisbretones.vigia.scheduler;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.Check;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;

/**
 * Una ejecución periódica de un check. Nunca deja escapar excepciones: si lo
 * hiciera, el ScheduledExecutorService cancelaría el check para siempre.
 */
final class MonitorTask implements Runnable {

	private static final Logger log = LoggerFactory.getLogger(MonitorTask.class);

	private final CheckDefinition definition;
	private final Check check;
	private final ServiceStateMachine machine;
	private final AlertNotifier notifier;
	private final StateStore store;
	// lo que debe haber en la base: solo UP o DOWN, nunca PENDING_DOWN
	private ServiceStatus stableStatus;
	private String pendingAlert;
	private boolean unsaved;
	private boolean firstRun = true;

	MonitorTask(CheckDefinition definition, Check check, ServiceStateMachine machine, AlertNotifier notifier,
			StateStore store, String pendingAlert) {
		this.definition = definition;
		this.check = check;
		this.machine = machine;
		this.notifier = notifier;
		this.store = store;
		this.stableStatus = machine.status();
		this.pendingAlert = pendingAlert;
	}

	@Override
	public void run() {
		// un intento fallido por pasada como mucho: con Telegram colgado tarda 10 s
		boolean failedThisRun = false;
		if (firstRun) {
			firstRun = false;
			if (pendingAlert != null) {
				sendPending();
				failedThisRun = pendingAlert != null;
			}
		}

		CheckResult result;
		try {
			result = Objects.requireNonNull(check.run());
		} catch (Exception e) {
			log.error("el check '{}' lanzó una excepción no controlada", definition.name(), e);
			result = CheckResult.failure(0, "excepción en el check: " + e.getClass().getSimpleName());
		}

		if (Thread.currentThread().isInterrupted()) {
			// Vigía se está parando: el resultado no dice nada del servicio
			log.info("check '{}' descartado: Vigía se está parando", definition.name());
			return;
		}

		AlertEvent event = machine.onResult(result.success());
		log.info("check '{}' -> {} ({} ms, {})", definition.name(), result.success() ? "OK" : "FALLO",
				result.latencyMillis(), AlertText.forLog(result.message()));

		if (event == AlertEvent.NONE) {
			if (unsaved) {
				save();
			}
			if (pendingAlert != null && !failedThisRun) {
				sendPending();
			}
			return;
		}
		String text = switch (event) {
			case WENT_DOWN -> "🔴 " + definition.name() + " está DOWN tras " + definition.failuresBeforeAlert()
					+ " fallos consecutivos. Último error: " + result.message();
			case RECOVERED ->
				"🟢 " + definition.name() + " se ha recuperado (latencia " + result.latencyMillis() + " ms)";
			case NONE -> throw new IllegalStateException("inalcanzable");
		};
		stableStatus = machine.status();
		pendingAlert = AlertText.append(pendingAlert, AlertText.singleLine(text));
		// se guarda antes de enviar: si Vigía muere entre medias, la alerta no se
		// pierde
		save();
		if (!failedThisRun) {
			sendPending();
		}
	}

	private void sendPending() {
		try {
			notifier.send(pendingAlert);
		} catch (Exception e) {
			log.error("no se pudo enviar la alerta de '{}': {}", definition.name(), e.getMessage());
			return;
		}
		pendingAlert = null;
		save();
	}

	private void save() {
		try {
			store.save(definition.name(), new SavedState(stableStatus, pendingAlert));
			unsaved = false;
		} catch (Exception e) {
			unsaved = true;
			log.error("no se pudo guardar el estado de '{}': {}", definition.name(), DatabaseErrors.describe(e));
		}
	}
}
