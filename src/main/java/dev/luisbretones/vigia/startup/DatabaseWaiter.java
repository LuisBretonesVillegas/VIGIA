package dev.luisbretones.vigia.startup;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.persistence.DatabaseErrors;

/**
 * Espera a la base de datos al arrancar, sin terminar el proceso. Si tarda un
 * minuto o más avisa una sola vez de que Vigía no está vigilando, y otra cuando
 * se recupera.
 */
public final class DatabaseWaiter {

	private static final Logger log = LoggerFactory.getLogger(DatabaseWaiter.class);
	private static final Duration RETRY_INTERVAL = Duration.ofSeconds(10);
	private static final Duration ALERT_AFTER = Duration.ofMinutes(1);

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
		boolean alerted = false;
		while (!succeeds(attempt)) {
			Instant now = clock.instant();
			if (firstFailure == null) {
				firstFailure = now;
			}
			if (!alerted && Duration.between(firstFailure, now).compareTo(ALERT_AFTER) >= 0) {
				alerted = send("🔴 Vigía no está vigilando: no puede usar su base de datos. Sigue reintentando.");
			}
			pause();
		}
		if (alerted) {
			send("🟢 Vigía vuelve a vigilar: la base de datos ya responde.");
		}
	}

	private static boolean succeeds(Runnable attempt) {
		try {
			attempt.run();
			return true;
		} catch (RuntimeException e) {
			log.warn("base de datos no disponible, nuevo intento en {} s: {}", RETRY_INTERVAL.toSeconds(),
					DatabaseErrors.describe(e));
			return false;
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
