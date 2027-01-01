package dev.luisbretones.vigia.job;

import java.util.regex.Pattern;

/** Trabajo declarado: su identificador y su horario. */
public record JobDefinition(String id, JobSchedule schedule) {

	private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

	/** Solo un id válido puede copiarse a un mensaje. */
	public static boolean isValidId(String id) {
		return id != null && ID.matcher(id).matches();
	}

	public JobDefinition {
		// el id recibido no va en el mensaje: acabaría en el log sin limpiar
		if (!isValidId(id)) {
			throw new IllegalArgumentException(
					"El id del trabajo admite de 1 a 63 minúsculas, números y guiones, sin empezar por guion");
		}
		if (schedule == null) {
			throw new IllegalArgumentException("El horario del trabajo es obligatorio");
		}
	}
}
