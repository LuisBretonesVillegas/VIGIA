package dev.luisbretones.vigia.alertmanager;

import java.io.IOException;
import java.time.Instant;

/** Quien recibe una copia del estado. Nunca es quien avisa. */
public interface Mirror {

	/**
	 * Envía una sola alerta y devuelve el código HTTP. IOException si no ha habido
	 * respuesta.
	 */
	int send(String alertname, String name, Instant startsAt, Instant endsAt) throws IOException, InterruptedException;
}
