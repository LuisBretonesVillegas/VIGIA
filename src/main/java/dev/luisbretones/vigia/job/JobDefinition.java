package dev.luisbretones.vigia.job;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Trabajo declarado: su identificador, su horario, cuánto puede durar y cuánto
 * puede encoger su copia (null los que no se han puesto).
 */
public record JobDefinition(String id, JobSchedule schedule, Duration maxRuntime, SizeLimit size) {

	private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
	// como la tolerancia: un máximo enorme equivale a no vigilar
	private static final Duration MAX_RUNTIME = Duration.ofDays(7);

	public JobDefinition(String id, JobSchedule schedule) {
		this(id, schedule, null, null);
	}

	public JobDefinition(String id, JobSchedule schedule, Duration maxRuntime) {
		this(id, schedule, maxRuntime, null);
	}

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
		if (maxRuntime != null && (!maxRuntime.isPositive() || maxRuntime.compareTo(MAX_RUNTIME) > 0)) {
			throw new IllegalArgumentException("'max_runtime' debe ser mayor que 0 y de 7 días como mucho");
		}
	}
}
