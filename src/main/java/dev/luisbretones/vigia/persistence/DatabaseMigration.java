package dev.luisbretones.vigia.persistence;

import java.io.PrintStream;
import java.util.Map;

import org.flywaydb.core.Flyway;

/** Migra la base como vigia_owner y termina: la orden --vigia.migrate. */
public final class DatabaseMigration {

	private static final String FAILURE = "No se pudo migrar: ";

	private DatabaseMigration() {
	}

	/** Devuelve 0 si la base queda migrada y 1 ante cualquier fallo. */
	public static int run(Map<String, String> environment, PrintStream out, PrintStream err) {
		String url = environment.getOrDefault("VIGIA_DB_URL", "jdbc:postgresql://localhost:5432/vigia");
		String user = environment.getOrDefault("VIGIA_DB_MIGRATION_USER", "vigia_owner");
		String password = environment.get("VIGIA_DB_MIGRATION_PASSWORD");
		if (password == null || password.isBlank()) {
			err.println(FAILURE + "falta la variable VIGIA_DB_MIGRATION_PASSWORD");
			return 1;
		}
		// el driver no entiende usuario:clave@ y acabaría en mensajes y logs
		if (url.contains("@")) {
			err.println(FAILURE + "la variable VIGIA_DB_URL no puede llevar usuario ni clave con @");
			return 1;
		}
		// con una URL enorme, la expresión regular con la que Flyway la oculta al
		// fallar no termina
		if (url.length() > 2_000) {
			err.println(FAILURE + "la variable VIGIA_DB_URL es demasiado larga");
			return 1;
		}
		// con un puerto que no es un número, el driver lo copia en su log
		if (!url.matches("jdbc:postgresql://(\\[[0-9a-fA-F:.]+]|[\\w.-]+)(:[0-9]+)?/.*")) {
			err.println(FAILURE + "la variable VIGIA_DB_URL necesita servidor, puerto numérico y base");
			return 1;
		}
		try {
			int applied = Flyway.configure().dataSource(url, user, password)
					.jdbcProperties(Map.of("connectTimeout", "10", "socketTimeout", "10")).load()
					.migrate().migrationsExecuted;
			out.println("Base migrada: " + applied + " migraciones aplicadas");
			return 0;
		} catch (RuntimeException | Error e) {
			err.println(FAILURE + DatabaseErrors.describe(e));
			return 1;
		}
	}
}
