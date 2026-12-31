package dev.luisbretones.vigia.startup;

import java.time.Duration;

/**
 * La espera entre intentos, sustituible en los tests.
 */
public interface Sleeper {

	void sleep(Duration duration) throws InterruptedException;
}
