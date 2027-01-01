package dev.luisbretones.vigia.api;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Peticiones por minuto de cada clave. Todas comparten el mismo minuto y al
 * acabar se olvidan. Con {@code maxKeys} claves apuntadas, una nueva se
 * rechaza: así la memoria tiene un tope.
 */
final class RateLimiter {

	private static final long WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

	private final int perMinute;
	private final int maxKeys;
	private final LongSupplier nanoTime;
	private final Map<String, Integer> counts = new HashMap<>();
	private long windowStart;

	RateLimiter(int perMinute, int maxKeys, LongSupplier nanoTime) {
		this.perMinute = perMinute;
		this.maxKeys = maxKeys;
		this.nanoTime = nanoTime;
		this.windowStart = nanoTime.getAsLong();
	}

	/** 0 si puede pasar; si no, los segundos que faltan para reintentar. */
	synchronized long secondsToWait(String key) {
		long now = nanoTime.getAsLong();
		// con resta: nanoTime puede dar la vuelta
		if (now - windowStart >= WINDOW_NANOS) {
			counts.clear();
			windowStart = now;
		}
		int count = counts.getOrDefault(key, 0);
		if (count >= perMinute || count == 0 && counts.size() >= maxKeys) {
			return Duration.ofNanos(WINDOW_NANOS - (now - windowStart)).toSeconds() + 1;
		}
		counts.put(key, count + 1);
		return 0;
	}
}
