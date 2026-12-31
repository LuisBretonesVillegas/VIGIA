package dev.luisbretones.vigia.job;

import java.util.regex.Pattern;

/** Trabajo declarado: su identificador y su horario. */
public record JobDefinition(String id, JobSchedule schedule) {

	private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

	public JobDefinition {
		// el id recibido no va en el mensaje: acabaría en el log sin limpiar
		if (id == null || !ID.matcher(id).matches()) {
			throw new IllegalArgumentException(
					"El id del trabajo admite de 1 a 63 minúsculas, números y guiones, sin empezar por guion");
		}
		if (schedule == null) {
			throw new IllegalArgumentException("El horario del trabajo es obligatorio");
		}
	}
}
