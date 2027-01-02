package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.Semaphore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.alert.RejectedTextException;
import dev.luisbretones.vigia.persistence.DatabaseErrors;

/**
 * Lo común a toda tarea que avisa: guardar antes de enviar, reintentar lo
 * pendiente y no dejar escapar nada, ni siquiera un Error. Si lo hiciera, el
 * ScheduledExecutorService cancelaría la tarea para siempre y sin avisar.
 */
abstract class AlertingTask implements Runnable {

	private static final String LOG_FAILED = "Vigía no pudo escribir una línea en el log";

	private final Logger log = LoggerFactory.getLogger(getClass());
	private final String name;
	private final AlertNotifier notifier;
	// guardar, enviar y borrar van en un solo turno: lo enviado y aún sin borrar se
	// repite si Vigía se reinicia
	private final Semaphore turns;
	private String pendingAlert;
	// una recuperación que aún no se puede enviar: si saliera sin estar guardada,
	// tras un reinicio seguiría DOWN y la caída siguiente no avisaría
	private String heldRecovery;
	private boolean unsaved;
	private boolean firstRun = true;
	// un intento fallido por pasada como mucho: con Telegram colgado tarda 10 s
	private boolean sendFailed;
	// red final, solo en memoria: si hay un incidente abierto y el tipo del fallo
	// que falta por avisar (null si no falta ninguno)
	private boolean incidentOpen;
	private Class<?> unsentFailure;
	// lo que mira el latido, desde otro hilo. Solo los cambia el hilo de la tarea
	private volatile long goodPasses;
	private volatile boolean lastPassGood;
	private volatile boolean undelivered;
	private volatile long lastGoodPassAt;
	// lo que miran las métricas y el espejo, también desde otro hilo
	private volatile Health lastHealth = Health.UNKNOWN;
	private volatile long lastHealthAt;

	AlertingTask(String name, AlertNotifier notifier, String pendingAlert) {
		this(name, notifier, pendingAlert, new Semaphore(1));
	}

	/** Las tareas con los mismos turnos avisan de una en una por cada turno. */
	AlertingTask(String name, AlertNotifier notifier, String pendingAlert, Semaphore turns) {
		this.name = name;
		this.notifier = notifier;
		this.pendingAlert = pendingAlert;
		this.turns = turns;
	}

	/** Mira lo vigilado y, si procede, acaba en {@link #saveAndSend()}. */
	abstract void examine();

	/** Guarda el estado actual junto con la alerta pendiente (null si no hay). */
	abstract void store(String pendingAlert);

	/** Si la pasada que acaba de terminar ha podido vigilar lo suyo. */
	boolean healthy() {
		return true;
	}

	/** Cómo está lo vigilado según esta pasada. Solo la llama su hilo. */
	Health health() {
		return Health.UNKNOWN;
	}

	/** La red final: envuelve la pasada entera. */
	@Override
	public final void run() {
		sendFailed = false;
		lastPassGood = false;
		try {
			try {
				runOnce();
				publishHealth();
				incidentOpen = false;
				if (healthy()) {
					lastPassGood = true;
					lastGoodPassAt = System.nanoTime();
					goodPasses = goodPasses + 1;
				}
			} catch (Throwable e) {
				noteIncident(e);
				lastHealth = Health.UNKNOWN;
				logSafely(() -> log.error("fallo interno en la pasada de '{}': {}", name, typeOf(e)));
				// la pasada pudo romperse antes de reintentar una alerta: va primero
				if (heldRecovery != null || somethingToSend()) {
					inTurn(() -> {
						if (heldRecovery != null) {
							save();
						}
						sendPending();
					});
				}
			}
			sendInternalFailure();
		} catch (Throwable e) {
			// ha fallado la propia red: queda apuntado y avisa la pasada siguiente
			noteIncident(e);
		} finally {
			undelivered = pendingAlert != null || heldRecovery != null || unsentFailure != null || sendFailed;
		}
	}

	final String name() {
		return name;
	}

	/** Cuántas pasadas han terminado bien desde el arranque. */
	final long goodPasses() {
		return goodPasses;
	}

	final boolean lastPassGood() {
		return lastPassGood;
	}

	/** Si al acabar la última pasada quedaba algún aviso sin entregar. */
	boolean undelivered() {
		return undelivered;
	}

	/** Desde la última pasada buena; vacío si no ha habido ninguna. */
	final OptionalLong secondsSinceGoodPass(long now) {
		return goodPasses == 0
				? OptionalLong.empty()
				: OptionalLong.of(Math.max(0, Duration.ofNanos(now - lastGoodPassAt).toSeconds()));
	}

	/** Lo último que se supo, o UNKNOWN si es de hace más de maxAge. */
	final Health lastHealth(long now, Duration maxAge) {
		// la hora primero: al revés, un estado viejo podría parecer recién visto
		long at = lastHealthAt;
		Health latest = lastHealth;
		return now - at > maxAge.toNanos() ? Health.UNKNOWN : latest;
	}

	/**
	 * Una recuperación sin guardar aún no cuenta, y lo visto mientras Vigía se para
	 * tampoco. Con una caída o una recuperación a medias solo asigna campos: no
	 * puede fallar antes de avisar.
	 */
	private void publishHealth() {
		lastHealth = heldRecovery != null || Thread.currentThread().isInterrupted() ? Health.UNKNOWN : health();
		lastHealthAt = System.nanoTime();
	}

	private void runOnce() {
		if (firstRun) {
			firstRun = false;
			if (somethingToSend()) {
				inTurn(this::sendPending);
			}
		}
		examine();
	}

	/** Lo pendiente con este aviso añadido. No cambia nada todavía. */
	final String pendingWith(String alert) {
		return AlertText.append(allPending(), AlertText.singleLine(alert));
	}

	/** Solo asigna campos, para que no pueda fallar con el estado ya cambiado. */
	final void changePending(String alerts) {
		pendingAlert = alerts;
		// ya va dentro de alerts, delante de la caída: no puede quedarse esperando
		heldRecovery = null;
		unsaved = true;
	}

	/**
	 * El aviso, ya en una línea, no se envía hasta que se guarde. Solo asigna
	 * campos.
	 */
	final void holdRecovery(String alert) {
		heldRecovery = alert;
		unsaved = true;
	}

	/** Para un cambio de estado que no trae aviso. */
	final void markUnsaved() {
		unsaved = true;
	}

	/**
	 * Se guarda antes de enviar: si Vigía muere entre medias, la alerta no se
	 * pierde.
	 */
	final void saveAndSend() {
		// ya, sin esperar a Telegram: una caída no puede seguir pareciendo "bien"
		publishHealth();
		// sin nada que hacer no espera turno: un check sano no se frena
		if (unsaved || somethingToSend()) {
			inTurn(() -> {
				if (unsaved) {
					save();
				}
				sendPending();
			});
		}
	}

	private boolean somethingToSend() {
		return pendingAlert != null && !sendFailed;
	}

	/** La espera no se corta al parar: lo cambiado aún se intenta guardar. */
	private void inTurn(Runnable action) {
		turns.acquireUninterruptibly();
		try {
			action.run();
		} finally {
			turns.release();
		}
	}

	private void sendPending() {
		if (pendingAlert != null && send(pendingAlert)) {
			pendingAlert = null;
			save();
		}
	}

	/**
	 * Para avisos que no dependen del estado. No adelantan la recuperación que
	 * espera a guardarse, y solo entran si no hay nada pendiente: si no, muchos
	 * seguidos expulsarían una caída al recortar el mensaje.
	 */
	final boolean queueIfNothingPending(String alerts) {
		if (pendingAlert != null) {
			return false;
		}
		pendingAlert = alerts;
		unsaved = true;
		return true;
	}

	/** Lo que se puede enviar seguido de lo que espera. */
	private String allPending() {
		return heldRecovery == null ? pendingAlert : AlertText.append(pendingAlert, heldRecovery);
	}

	/** Solo asigna campos, para que no pueda fallar ni sin memoria. */
	private void noteIncident(Throwable error) {
		if (!incidentOpen && unsentFailure == null) {
			unsentFailure = error.getClass();
		}
		incidentOpen = true;
	}

	private void sendInternalFailure() {
		if (unsentFailure == null || sendFailed) {
			return;
		}
		String text = "⚠️ " + name + ": fallo interno de Vigía (" + unsentFailure.getSimpleName() + ")";
		inTurn(() -> {
			if (send(AlertText.append(null, AlertText.singleLine(text)))) {
				unsentFailure = null;
			}
		});
	}

	/** Devuelve true solo si la alerta se entregó. */
	final boolean send(String text) {
		// con el hilo interrumpido Vigía se está parando: lo pendiente se conserva
		if (sendFailed || Thread.currentThread().isInterrupted()) {
			return false;
		}
		try {
			deliver(text);
			return true;
		} catch (Throwable e) {
			sendFailed = true;
			// solo el mensaje de AlertException es nuestro y sale sin secretos
			logSafely(() -> log.error("no se pudo enviar la alerta de '{}': {}", name,
					e instanceof AlertException ? e.getMessage() : typeOf(e)));
			return false;
		}
	}

	/**
	 * Un texto rechazado se repetiría sin fin y atascaría los avisos siguientes. Si
	 * también se rechaza el mínimo, el problema es el chat: se conserva el
	 * original.
	 */
	private void deliver(String text) {
		try {
			notifier.send(text);
		} catch (RejectedTextException e) {
			notifier.send(AlertText.minimal(name, text));
			// dentro de logSafely: ya está entregado, nada de esto puede hacer que se
			// repita
			logSafely(() -> {
				for (String line : text.split("\n")) {
					log.error("texto rechazado en la alerta de '{}': {}", AlertText.forLog(name),
							AlertText.singleLine(line));
				}
			});
		}
	}

	/** Si falla, queda sin guardar y se reintenta. */
	final void save() {
		unsaved = true;
		try {
			String all = allPending();
			store(all);
			pendingAlert = all;
			heldRecovery = null;
			unsaved = false;
		} catch (Throwable e) {
			logSafely(() -> log.error("no se pudo guardar el estado de '{}': {}", name, DatabaseErrors.describe(e)));
		}
	}

	/**
	 * Un fallo del log no puede cambiar lo que pasa con lo vigilado. Recibe la
	 * línea como lambda para que preparar sus datos también quede protegido.
	 */
	static void logSafely(Runnable line) {
		try {
			line.run();
		} catch (Throwable e) {
			System.err.println(LOG_FAILED);
		}
	}

	static String typeOf(Throwable error) {
		return error.getClass().getSimpleName();
	}
}
