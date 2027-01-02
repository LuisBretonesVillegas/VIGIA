package dev.luisbretones.vigia.config;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.SizeLimit;

/** La sección 'jobs' del YAML. */
final class JobsConfig {

	private static final Set<String> KEYS = Set.of("id", "schedule", "grace", "max_runtime", "anomaly", "size_since",
			"token_sha256");
	// dos decimales como mucho: es un tanto por ciento
	private static final Pattern DROP = Pattern.compile("0\\.([0-9]{1,2})");

	private JobsConfig() {
	}

	/** Cada trabajo con el hash de su token, en el orden del archivo. */
	static SequencedMap<JobDefinition, TokenHash> read(Map<?, ?> root) {
		if (!root.containsKey("jobs")) {
			return new LinkedHashMap<>();
		}
		Object node = root.get("jobs");
		if (node == null) {
			throw new ConfigException("'jobs' no tiene valor: borra la sección o escribe \"jobs: []\"");
		}
		if (!(node instanceof List<?> entries)) {
			throw new ConfigException("'jobs' debe ser una lista de trabajos");
		}
		SequencedMap<JobDefinition, TokenHash> jobs = new LinkedHashMap<>();
		Set<String> ids = new HashSet<>();
		for (Object entry : entries) {
			String position = "trabajo " + (jobs.size() + 1);
			if (!(entry instanceof Map<?, ?> map)) {
				throw new ConfigException(position + ": debe ser un mapa con id, schedule, grace y token_sha256");
			}
			// un id no válido no sale en ningún mensaje
			String prefix = map.get("id") instanceof String id && JobDefinition.isValidId(id)
					? position + " (`" + id + "`): "
					: position + ": ";
			JobDefinition job = job(map, prefix);
			if (!ids.add(job.id())) {
				throw new ConfigException(prefix + "id repetido");
			}
			TokenHash token = token(map, prefix);
			if (jobs.containsValue(token)) {
				throw new ConfigException(prefix + "'token_sha256' repetido: cada trabajo necesita su propio token");
			}
			jobs.put(job, token);
		}
		return jobs;
	}

	private static JobDefinition job(Map<?, ?> map, String prefix) {
		for (Object key : map.keySet()) {
			if (!(key instanceof String name && KEYS.contains(name))) {
				throw new ConfigException(prefix + "clave desconocida '" + ChecksConfigLoader.clean(key, 60)
						+ "' (válidas: id, schedule, grace, max_runtime, anomaly, size_since, token_sha256)");
			}
		}
		String id = text(map, "id", prefix);
		String cron = text(map, "schedule", prefix);
		Duration grace = duration(map, "grace", "PT2H", prefix);
		// es opcional, pero sin valor es un error: se creería vigilado
		Duration maxRuntime = map.containsKey("max_runtime") ? duration(map, "max_runtime", "PT4H", prefix) : null;
		try {
			return new JobDefinition(id, JobSchedule.parse(cron, grace), maxRuntime, size(map, prefix));
		} catch (IllegalArgumentException e) {
			throw new ConfigException(prefix + e.getMessage());
		}
	}

	/** Null si no se vigila el tamaño. */
	private static SizeLimit size(Map<?, ?> map, String prefix) {
		if (!map.containsKey("anomaly")) {
			if (map.containsKey("size_since")) {
				throw new ConfigException(prefix + "'size_since' necesita 'anomaly'");
			}
			return null;
		}
		Matcher drop = DROP.matcher(text(map, "anomaly", prefix));
		int percent = drop.matches() ? Integer.parseInt((drop.group(1) + "0").substring(0, 2)) : 0;
		if (percent == 0) {
			throw new ConfigException(prefix + "'anomaly' debe estar entre \"0.01\" y \"0.99\", por ejemplo \"0.5\"");
		}
		if (!map.containsKey("size_since")) {
			return new SizeLimit(percent, null);
		}
		String since = text(map, "size_since", prefix);
		try {
			return new SizeLimit(percent, LocalDate.parse(since));
		} catch (DateTimeParseException e) {
			throw new ConfigException(prefix + "'size_since' no es un día, por ejemplo \"2027-01-10\"");
		}
	}

	private static Duration duration(Map<?, ?> map, String key, String example, String prefix) {
		String text = text(map, key, prefix);
		try {
			return Duration.parse(text);
		} catch (DateTimeParseException e) {
			throw new ConfigException(prefix + "'" + key + "' no es una duración ISO-8601, por ejemplo " + example);
		}
	}

	private static TokenHash token(Map<?, ?> map, String prefix) {
		String hex = text(map, "token_sha256", prefix);
		try {
			return new TokenHash(hex);
		} catch (IllegalArgumentException e) {
			throw new ConfigException(prefix + "'token_sha256' no es válido. " + e.getMessage());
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
