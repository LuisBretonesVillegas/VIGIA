package dev.luisbretones.vigia.alert;

import java.util.concurrent.Semaphore;

/**
 * Dos envíos a la vez como mucho, por orden de llegada. Cada check tiene su
 * hilo: sin este límite, una caída general los mandaría todos de golpe y
 * Telegram rechaza a quien envía demasiados seguidos.
 */
public final class TwoAtATime implements AlertNotifier {

	private final AlertNotifier notifier;
	private final Semaphore turns = new Semaphore(2, true);

	public TwoAtATime(AlertNotifier notifier) {
		this.notifier = notifier;
	}

	@Override
	public void send(String message) {
		try {
			turns.acquire();
		} catch (InterruptedException e) {
			// Vigía se está parando: la alerta sigue guardada
			Thread.currentThread().interrupt();
			throw new AlertException("envío interrumpido mientras esperaba su turno");
		}
		try {
			notifier.send(message);
		} finally {
			turns.release();
		}
	}
}
