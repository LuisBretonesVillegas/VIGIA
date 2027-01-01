package dev.luisbretones.vigia.api;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimiterTest {

	// cerca del final: nanoTime puede dar la vuelta a mitad del test
	private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 1);

	private RateLimiter limiter(int perMinute, int maxKeys) {
		return new RateLimiter(perMinute, maxKeys, nanos::get);
	}

	private void advance(Duration time) {
		nanos.addAndGet(time.toNanos());
	}

	@Test
	void dejaPasarHastaElLimiteYDiceCuantoFalta() {
		RateLimiter limiter = limiter(3, 10);

		for (int i = 0; i < 3; i++) {
			assertThat(limiter.secondsToWait("a")).isZero();
		}
		assertThat(limiter.secondsToWait("a")).isBetween(60L, 61L);
		advance(Duration.ofSeconds(50));
		assertThat(limiter.secondsToWait("a")).isBetween(10L, 11L);
	}

	@Test
	void alPasarElMinutoVuelveAEmpezar() {
		RateLimiter limiter = limiter(1, 10);
		limiter.secondsToWait("a");

		advance(Duration.ofMinutes(1).minusNanos(1));
		assertThat(limiter.secondsToWait("a")).isPositive();
		advance(Duration.ofNanos(1));
		assertThat(limiter.secondsToWait("a")).isZero();
	}

	@Test
	void unaClaveNoGastaElLimiteDeOtra() {
		RateLimiter limiter = limiter(1, 10);
		limiter.secondsToWait("a");

		assertThat(limiter.secondsToWait("a")).isPositive();
		assertThat(limiter.secondsToWait("b")).isZero();
	}

	@Test
	void conElTopeDeClavesNoApuntaNingunaMasYLasApuntadasSiguen() {
		RateLimiter limiter = limiter(2, 2);
		limiter.secondsToWait("a");
		limiter.secondsToWait("b");

		for (int i = 0; i < 1000; i++) {
			assertThat(limiter.secondsToWait("nueva-" + i)).isPositive();
		}
		assertThat(limiter.secondsToWait("a")).isZero();
		advance(Duration.ofMinutes(1));
		assertThat(limiter.secondsToWait("nueva-1")).as("al minuto siguiente").isZero();
	}
}
