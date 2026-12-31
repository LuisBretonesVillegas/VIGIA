package dev.luisbretones.vigia.scheduler;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertException;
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
 * Una ejecución periódica de un check. Nunca deja escapar nada, ni siquiera un
 * Error: si lo hiciera, el ScheduledExecutorService cancelaría el check para
 * siempre y sin avisar.
 */
final class MonitorTask implements Runnable {

	private static final Logger log = LoggerFactory.getLogger(MonitorTask.class);
	private static final String VIGIA_PACKAGE = "dev.luisbretones.vigia.";
	private static final String LOG_FAILED = "Vigía no pudo escribir una línea en el log";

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
	// un intento fallido por pasada como mucho: con Telegram colgado tarda 10 s
	private boolean sendFailed;
	// red final, solo en memoria: si hay un incidente abierto y el tipo del fallo
	// que falta por avisar (null si no falta ninguno)
	private boolean incidentOpen;
	private Class<?> unsentFailure;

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

	/** La red final: envuelve la pasada entera. */
	@Override
	public void run() {
		sendFailed = false;
		try {
			try {
				runOnce();
				incidentOpen = false;
			} catch (Throwable e) {
				noteIncident(e);
				logSafely(() -> log.error("fallo interno en la pasada de '{}': {}", definition.name(), typeOf(e)));
				// la pasada pudo romperse antes de reintentar una alerta: va primero
				sendPending();
			}
			sendInternalFailure();
		} catch (Throwable e) {
			// ha fallado la propia red: queda apuntado y avisa la pasada siguiente
			noteIncident(e);
		}
	}

	private void runOnce() {
		if (firstRun) {
			firstRun = false;
			sendPending();
		}

		CheckResult result = runCheck();
		if (Thread.currentThread().isInterrupted()) {
			// Vigía se está parando: el resultado no dice nada del servicio
			logSafely(() -> log.info("check '{}' descartado: Vigía se está parando", definition.name()));
			return;
		}

		// el texto se prepara antes de cambiar el estado: si fallara después, la
		// máquina ya habría cambiado y la alerta se perdería
		String alertIfChanged = AlertText.append(pendingAlert, AlertText.singleLine(alertText(result)));
		if (machine.onResult(result.success()) != AlertEvent.NONE) {
			pendingAlert = alertIfChanged;
			unsaved = true;
			stableStatus = machine.status();
		}
		logSafely(() -> log.info("check '{}' -> {} ({} ms, {})", definition.name(), result.success() ? "OK" : "FALLO",
				result.latencyMillis(), AlertText.forLog(result.message())));

		// se guarda antes de enviar: si Vigía muere entre medias, la alerta no se
		// pierde
		if (unsaved) {
			save();
		}
		sendPending();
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

	private void sendPending() {
		if (pendingAlert != null && send(pendingAlert)) {
			pendingAlert = null;
			save();
		}
	}

	/** Solo asigna campos, para que no pueda fallar ni sin memoria. */
	private void noteIncident(Throwable error) {
		if (!incidentOpen && unsentFailure == null) {
			unsentFailure = error.getClass();
		}
		incidentOpen = true;
	}

	private void sendInternalFailure() {
		if (unsentFailure == null) {
			return;
		}
		String text = "⚠️ " + definition.name() + ": fallo interno de Vigía (" + unsentFailure.getSimpleName() + ")";
		if (send(AlertText.append(null, AlertText.singleLine(text)))) {
			unsentFailure = null;
		}
	}

	/** Devuelve true solo si la alerta se entregó. */
	private boolean send(String text) {
		// con el hilo interrumpido Vigía se está parando: lo pendiente se conserva
		if (sendFailed || Thread.currentThread().isInterrupted()) {
			return false;
		}
		try {
			notifier.send(text);
			return true;
		} catch (Throwable e) {
			sendFailed = true;
			// solo el mensaje de AlertException es nuestro y sale sin secretos
			logSafely(() -> log.error("no se pudo enviar la alerta de '{}': {}", definition.name(),
					e instanceof AlertException ? e.getMessage() : typeOf(e)));
			return false;
		}
	}

	private void save() {
		unsaved = true;
		try {
			store.save(definition.name(), new SavedState(stableStatus, pendingAlert));
			unsaved = false;
		} catch (Throwable e) {
			logSafely(() -> log.error("no se pudo guardar el estado de '{}': {}", definition.name(),
					DatabaseErrors.describe(e)));
		}
	}

	/**
	 * Un fallo del log no puede cambiar lo que pasa con el check. Recibe la línea
	 * como lambda para que preparar sus datos también quede protegido.
	 */
	private static void logSafely(Runnable line) {
		try {
			line.run();
		} catch (Throwable e) {
			System.err.println(LOG_FAILED);
		}
	}

	private static String typeOf(Throwable error) {
		return error.getClass().getSimpleName();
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
