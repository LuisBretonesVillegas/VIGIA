package dev.luisbretones.vigia.scheduler;

import java.util.Objects;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.Check;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;

/** Una ejecución periódica de un check. */
final class MonitorTask extends AlertingTask {

	private static final Logger log = LoggerFactory.getLogger(MonitorTask.class);
	private static final String VIGIA_PACKAGE = "dev.luisbretones.vigia.";

	private final CheckDefinition definition;
	private final Check check;
	private final ServiceStateMachine machine;
	private final StateStore store;
	// lo que debe haber en la base: solo UP o DOWN, nunca PENDING_DOWN
	private ServiceStatus stableStatus;

	MonitorTask(CheckDefinition definition, Check check, ServiceStateMachine machine, AlertNotifier notifier,
			StateStore store, String pendingAlert) {
		this(definition, check, machine, notifier, store, pendingAlert, new Semaphore(1));
	}

	MonitorTask(CheckDefinition definition, Check check, ServiceStateMachine machine, AlertNotifier notifier,
			StateStore store, String pendingAlert, Semaphore turns) {
		super(definition.name(), notifier, pendingAlert, turns);
		this.definition = definition;
		this.check = check;
		this.machine = machine;
		this.store = store;
		this.stableStatus = machine.status();
	}

	@Override
	void examine() {
		CheckResult result = runCheck();
		if (Thread.currentThread().isInterrupted()) {
			// Vigía se está parando: el resultado no dice nada del servicio
			logSafely(() -> log.info("check '{}' descartado: Vigía se está parando", definition.name()));
			return;
		}

		// el texto se prepara antes de cambiar el estado: si fallara después, la
		// máquina ya habría cambiado y la alerta se perdería
		String alert = alertText(result);
		String recovery = AlertText.singleLine(alert);
		String alertIfDown = pendingWith(alert);
		AlertEvent event = machine.onResult(result.success());
		if (event == AlertEvent.RECOVERED) {
			holdRecovery(recovery);
			stableStatus = machine.status();
		} else if (event == AlertEvent.WENT_DOWN) {
			changePending(alertIfDown);
			stableStatus = machine.status();
		}
		logSafely(() -> log.info("check '{}' -> {} ({} ms, {})", definition.name(), result.success() ? "OK" : "FALLO",
				result.latencyMillis(), AlertText.forLog(result.message())));

		saveAndSend();
	}

	@Override
	Health health() {
		return Health.of(machine.status());
	}

	@Override
	void store(String pendingAlert) {
		store.save(definition.name(), new SavedState(stableStatus, pendingAlert));
	}

	private CheckResult runCheck() {
		try {
			return Objects.requireNonNull(check.run());
		} catch (Throwable e) {
			logSafely(() -> log.error("el check '{}' lanzó {}{}", definition.name(), typeOf(e), placeOf(e)));
			String reason = e instanceof Error ? "fallo interno de Vigía: " : "excepción en el check: ";
			return CheckResult.failure(0, reason + typeOf(e));
		}
	}

	/** Un éxito solo puede avisar de una recuperación, y un fallo, de una caída. */
	private String alertText(CheckResult result) {
		if (result.success()) {
			return "🟢 " + definition.name() + " se ha recuperado (latencia " + result.latencyMillis() + " ms)";
		}
		return "🔴 " + definition.name() + " está DOWN tras " + definition.failuresBeforeAlert()
				+ " fallos consecutivos. Último error: " + result.message();
	}

	/**
	 * Dónde falló: el primer punto de la traza que sea código de Vigía o, si no
	 * hay, el primero. Vacío si no hay traza.
	 */
	private static String placeOf(Throwable error) {
		StackTraceElement[] trace = error.getStackTrace();
		if (trace.length == 0) {
			return "";
		}
		StackTraceElement point = trace[0];
		for (StackTraceElement candidate : trace) {
			if (candidate.getClassName().startsWith(VIGIA_PACKAGE)) {
				point = candidate;
				break;
			}
		}
		String place = " en " + point.getClassName() + "." + point.getMethodName();
		// Java usa números negativos cuando no sabe la línea
		return point.getLineNumber() > 0 ? place + ":" + point.getLineNumber() : place;
	}
}
