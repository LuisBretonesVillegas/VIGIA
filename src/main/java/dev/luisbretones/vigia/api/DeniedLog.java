package dev.luisbretones.vigia.api;

import java.time.Duration;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Una línea por minuto como mucho con cuántos 401 ha habido. */
final class DeniedLog {

	private static final Logger log = LoggerFactory.getLogger(DeniedLog.class);
	private static final long MINUTE = Duration.ofMinutes(1).toNanos();

	private final LongSupplier nanoTime;
	private long pending;
	private long lastLine;

	DeniedLog(LongSupplier nanoTime) {
		this.nanoTime = nanoTime;
		this.lastLine = nanoTime.getAsLong() - MINUTE;
	}

	synchronized void add() {
		pending++;
		writeIfDue();
	}

	/** Se llama en cada petición: así sale también el final de una ráfaga. */
	synchronized void writeIfDue() {
		long now = nanoTime.getAsLong();
		if (pending > 0 && now - lastLine >= MINUTE) {
			long count = pending;
			// antes de escribir: si el log falla, no se repite en cada petición
			pending = 0;
			lastLine = now;
			log.warn("la API ha rechazado {} petición(es) sin un token válido", count);
		}
	}
}
