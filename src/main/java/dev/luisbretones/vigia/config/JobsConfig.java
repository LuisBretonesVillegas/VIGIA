package dev.luisbretones.vigia.config;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;

/** La sección 'jobs' del YAML. */
final class JobsConfig {

	private static final Set<String> KEYS = Set.of("id", "schedule", "grace");

	private JobsConfig() {
	}

	static List<JobDefinition> read(Map<?, ?> root) {
		if (!root.containsKey("jobs")) {
			return List.of();
		}
		Object node = root.get("jobs");
		if (node == null) {
			throw new ConfigException("'jobs' no tiene valor: borra la sección o escribe \"jobs: []\"");
		}
		if (!(node instanceof List<?> entries)) {
			throw new ConfigException("'jobs' debe ser una lista de trabajos");
		}
		List<JobDefinition> jobs = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (Object entry : entries) {
			String position = "trabajo " + (jobs.size() + 1);
			if (!(entry instanceof Map<?, ?> map)) {
				throw new ConfigException(position + ": debe ser un mapa con id, schedule y grace");
			}
			// un id no válido no sale en ningún mensaje
			String prefix = map.get("id") instanceof String id && JobDefinition.isValidId(id)
					? position + " (`" + id + "`): "
					: position + ": ";
			JobDefinition job = job(map, prefix);
			if (!ids.add(job.id())) {
				throw new ConfigException(prefix + "id repetido");
			}
			jobs.add(job);
		}
		return List.copyOf(jobs);
	}

	private static JobDefinition job(Map<?, ?> map, String prefix) {
		for (Object key : map.keySet()) {
			if (!(key instanceof String name && KEYS.contains(name))) {
				throw new ConfigException(prefix + "clave desconocida '" + ChecksConfigLoader.clean(key, 60)
						+ "' (válidas: id, schedule, grace)");
			}
		}
		String id = text(map, "id", prefix);
		String cron = text(map, "schedule", prefix);
		String grace = text(map, "grace", prefix);
		try {
			return new JobDefinition(id, JobSchedule.parse(cron, Duration.parse(grace)));
		} catch (DateTimeParseException e) {
			throw new ConfigException(prefix + "'grace' no es una duración ISO-8601, por ejemplo PT2H");
		} catch (IllegalArgumentException e) {
			throw new ConfigException(prefix + e.getMessage());
		}
	}

	private static String text(Map<?, ?> map, String key, String prefix) {
		Object value = map.get(key);
		if (value instanceof String text) {
			return text;
		}
		// YAML convierte 010 u on en número o booleano
		throw new ConfigException(prefix
				+ (value == null ? "falta '" + key + "'" : "'" + key + "' debe ser texto: escríbelo entre comillas"));
	}
}
