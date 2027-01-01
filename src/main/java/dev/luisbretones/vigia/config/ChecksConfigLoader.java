package dev.luisbretones.vigia.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.regex.Pattern;

import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.JobDefinition;

/**
 * Carga y valida el YAML de servicios y trabajos vigilados. Formato:
 *
 * <pre>
 * checks:
 *   - name: paperless
 *     type: http
 *     target: https://ejemplo.com
 *     interval_seconds: 60
 *     failures_before_alert: 3
 * jobs: # opcional
 *   - id: dump-documentos # minúsculas, números y guiones
 *     schedule: "0 2 * * *" # cron de 5 campos, en Europe/Madrid
 *     grace: PT2H # tolerancia ISO-8601, de 0 a 7 días
 *     token_sha256: "9f86d0..." # hash del token con el que avisa, 64 cifras
 * </pre>
 */
public final class ChecksConfigLoader {

	// un hash mal colocado acabaría en un mensaje como clave o valor desconocido
	private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{32,}");

	private ChecksConfigLoader() {
	}

	public static VigiaConfig load(Path file) {
		try {
			return read(file);
		} catch (ConfigException e) {
			// los mensajes copian texto del archivo y acaban en el log
			throw new ConfigException(clean(e.getMessage(), 500));
		}
	}

	private static VigiaConfig read(Path file) {
		if (!Files.isReadable(file)) {
			throw new ConfigException("no se puede leer el archivo de configuración: " + file);
		}
		Object root;
		try {
			root = StrictYaml.read(file);
		} catch (IOException e) {
			throw new ConfigException("error leyendo " + file + ": " + e.getMessage());
		}

		if (!(root instanceof Map<?, ?> rootMap)) {
			throw new ConfigException("el YAML debe tener una clave raíz 'checks': " + file);
		}
		for (Object key : rootMap.keySet()) {
			if (!"checks".equals(key) && !"jobs".equals(key)) {
				throw new ConfigException(
						"clave desconocida en la raíz: '" + clean(key, 60) + "' (válidas: checks, jobs)");
			}
		}
		Object checksNode = rootMap.get("checks");
		if (!(checksNode instanceof List<?> entries) || entries.isEmpty()) {
			throw new ConfigException("'checks' debe ser una lista con al menos un check: " + file);
		}

		List<CheckDefinition> definitions = new ArrayList<>();
		Set<String> names = new HashSet<>();
		for (Object entry : entries) {
			if (!(entry instanceof Map<?, ?> map)) {
				throw new ConfigException("cada check debe ser un mapa con name/type/target: " + text(entry));
			}
			CheckDefinition definition = new CheckDefinition(string(map, "name"), CheckType.from(string(map, "type")),
					string(map, "target"), integer(map, "interval_seconds"), integer(map, "failures_before_alert"));
			// PostgreSQL no admite el carácter nulo y el nombre sale en logs y alertas
			String printable = definition.name().replaceAll("\\p{Cc}", "?");
			if (!printable.equals(definition.name())) {
				throw new ConfigException("'name' del check '" + printable + "' tiene caracteres de control");
			}
			if (map.containsKey("jobs")) {
				throw new ConfigException("el check '" + clean(definition.name(), 60)
						+ "' tiene una clave 'jobs': revisa la sangría, 'jobs' va en la raíz");
			}
			if (!names.add(definition.name())) {
				throw new ConfigException("nombre de check duplicado: '" + definition.name() + "'");
			}
			definitions.add(definition);
		}
		SequencedMap<JobDefinition, TokenHash> jobs = JobsConfig.read(rootMap);
		Map<String, TokenHash> tokens = new HashMap<>();
		jobs.forEach((job, token) -> tokens.put(job.id(), token));
		return new VigiaConfig(List.copyOf(definitions), List.copyOf(jobs.keySet()), Map.copyOf(tokens));
	}

	/**
	 * Texto apto para un mensaje: sin hashes ni caracteres invisibles, y recortado.
	 */
	static String clean(Object value, int max) {
		// antes de recortar: un hash partido por el corte ya no se reconocería
		String text = HASH.matcher(text(value)).replaceAll("(hash oculto)").replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]",
				"?");
		return text.length() <= max ? text : text.substring(0, max) + "...";
	}

	// una lista puede contenerse a sí misma, y escribirla no acabaría nunca
	private static String text(Object value) {
		return value instanceof Collection<?> || value instanceof Map<?, ?> ? "(lista o mapa)" : String.valueOf(value);
	}

	private static String string(Map<?, ?> map, String key) {
		Object value = map.get(key);
		if (value instanceof Collection<?> || value instanceof Map<?, ?>) {
			throw new ConfigException("'" + key + "' debe ser un texto en todos los checks");
		}
		return value == null ? null : value.toString();
	}

	private static int integer(Map<?, ?> map, String key) {
		Object value = map.get(key);
		if (value instanceof Integer number) {
			return number;
		}
		throw new ConfigException("'" + key + "' falta o no es un entero en el check '" + text(map.get("name"))
				+ "', recibido: " + text(value));
	}
}
