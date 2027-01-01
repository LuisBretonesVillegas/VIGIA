package dev.luisbretones.vigia.startup;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.persistence.OutdatedDatabaseException;

/**
 * Espera a la base de datos al arrancar, sin terminar el proceso. Si tarda un
 * minuto o más avisa de que Vigía no está vigilando, una sola vez por causa
 * (base caída o atrasada), y otra cuando se recupera.
 */
public final class DatabaseWaiter {

	private static final Logger log = LoggerFactory.getLogger(DatabaseWaiter.class);
	private static final Duration RETRY_INTERVAL = Duration.ofSeconds(10);
	private static final Duration ALERT_AFTER = Duration.ofMinutes(1);
	private static final String UNAVAILABLE_ALERT = "🔴 Vigía no está vigilando: no puede usar su base de datos."
			+ " Sigue reintentando.";
	private static final String OUTDATED_ALERT = "🔴 Vigía no está vigilando: su base de datos no está en la versión"
			+ " que necesita. Ejecuta: systemctl start vigia-migrate";

	private final AlertNotifier notifier;
	private final Clock clock;
	private final Sleeper sleeper;

	public DatabaseWaiter(AlertNotifier notifier, Clock clock, Sleeper sleeper) {
		this.notifier = notifier;
		this.clock = clock;
		this.sleeper = sleeper;
	}

	public void await(Runnable attempt) {
		Instant firstFailure = null;
		Set<String> alerted = new HashSet<>();
		String alert;
		while ((alert = failureAlert(attempt)) != null) {
			Instant now = clock.instant();
			if (firstFailure == null) {
				firstFailure = now;
			}
			if (!alerted.contains(alert) && Duration.between(firstFailure, now).compareTo(ALERT_AFTER) >= 0
					&& send(alert)) {
				alerted.add(alert);
			}
			pause();
		}
		if (!alerted.isEmpty()) {
			send("🟢 Vigía vuelve a vigilar: la base de datos ya responde.");
		}
	}

	/** El aviso que corresponde al fallo del intento, o null si ha ido bien. */
	private static String failureAlert(Runnable attempt) {
		try {
			attempt.run();
			return null;
		} catch (OutdatedDatabaseException e) {
			log.warn("la base de datos no está en la versión necesaria, nuevo intento en {} s. Ejecuta: systemctl"
					+ " start vigia-migrate", RETRY_INTERVAL.toSeconds());
			return OUTDATED_ALERT;
		} catch (RuntimeException e) {
			log.warn("base de datos no disponible, nuevo intento en {} s: {}", RETRY_INTERVAL.toSeconds(),
					DatabaseErrors.describe(e));
			return UNAVAILABLE_ALERT;
		}
	}

	private boolean send(String message) {
		try {
			notifier.send(message);
			return true;
		} catch (RuntimeException e) {
			log.error("no se pudo enviar el aviso sobre la base de datos: {}", e.getMessage());
			return false;
		}
	}

	private void pause() {
		try {
			sleeper.sleep(RETRY_INTERVAL);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("espera a la base de datos interrumpida");
		}
	}
}
