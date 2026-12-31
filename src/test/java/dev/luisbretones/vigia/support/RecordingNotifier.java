package dev.luisbretones.vigia.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;

/** Notificador falso que apunta los envíos y puede fallar a voluntad. */
public final class RecordingNotifier implements AlertNotifier {

	public final List<String> delivered = new CopyOnWriteArrayList<>();
	/** Todos los envíos pedidos, también los fallidos. */
	public final List<String> attempts = new CopyOnWriteArrayList<>();
	public volatile boolean failing;

	@Override
	public void send(String message) {
		attempts.add(message);
		if (failing) {
			throw new AlertException("Telegram caído (simulado)");
		}
		delivered.add(message);
	}
}
