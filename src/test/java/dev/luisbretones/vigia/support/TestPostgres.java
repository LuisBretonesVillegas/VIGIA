package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * Una base limpia dentro de un único PostgreSQL embebido, compartido por toda
 * la suite. Los dos roles los crea aquí el administrador, como en producción.
 * El servidor embebido no comprueba contraseñas (autenticación "trust").
 */
public final class TestPostgres {

	public static final String OWNER = "vigia_owner";
	public static final String OWNER_PASSWORD = "clave-owner-de-prueba";
	public static final String APP = "vigia_app";
	public static final String APP_PASSWORD = "clave-app-de-prueba";

	private static final AtomicInteger DATABASES = new AtomicInteger();
	private static EmbeddedPostgres server;

	private final String database;

	private TestPostgres(String database) {
		this.database = database;
	}

	/** Base recién creada, propiedad de vigia_owner y sin migrar. */
	public static TestPostgres emptyDatabase() {
		String name = "vigia_test_" + DATABASES.incrementAndGet();
		JdbcTemplate admin = new JdbcTemplate(server().getPostgresDatabase());
		admin.execute("CREATE DATABASE " + name + " OWNER " + OWNER);
		admin.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
		admin.execute("GRANT CONNECT ON DATABASE " + name + " TO " + APP);
		return new TestPostgres(name);
	}

	public static TestPostgres migratedDatabase() {
		TestPostgres created = emptyDatabase();
		created.migrate();
		return created;
	}

	/** Ejecuta Flyway como vigia_owner y devuelve cuántas migraciones aplicó. */
	public int migrate() {
		return Flyway.configure().dataSource(owner()).load().migrate().migrationsExecuted;
	}

	public String url() {
		return "jdbc:postgresql://127.0.0.1:" + port() + "/" + database + "?sslmode=disable";
	}

	public int port() {
		return server().getPort();
	}

	public DataSource owner() {
		return new DriverManagerDataSource(url(), OWNER, OWNER_PASSWORD);
	}

	public DataSource app() {
		return new DriverManagerDataSource(url(), APP, APP_PASSWORD);
	}

	public Map<String, String> environment() {
		return environment(url());
	}

	public static Map<String, String> environment(String url) {
		return Map.of("VIGIA_DB_URL", url, "VIGIA_DB_USER", APP, "VIGIA_DB_PASSWORD", APP_PASSWORD,
				"VIGIA_DB_MIGRATION_USER", OWNER, "VIGIA_DB_MIGRATION_PASSWORD", OWNER_PASSWORD);
	}

	public boolean hasTable(String table) {
		return Boolean.TRUE.equals(new JdbcTemplate(owner()).queryForObject("SELECT to_regclass(?) IS NOT NULL",
				Boolean.class, "public." + table));
	}

	/** Lee la fila sin pasar por JdbcStateStore. Null si no existe. */
	public SavedState row(String checkName) {
		List<SavedState> rows = new JdbcTemplate(owner()).query(
				"SELECT status, pending_alert FROM check_state WHERE check_name = ?",
				(rs, n) -> new SavedState(ServiceStatus.valueOf(rs.getString(1)), rs.getString(2)), checkName);
		return rows.isEmpty() ? null : rows.get(0);
	}

	private static synchronized EmbeddedPostgres server() {
		if (server == null) {
			try {
				server = EmbeddedPostgres.start();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			JdbcTemplate admin = new JdbcTemplate(server.getPostgresDatabase());
			admin.execute("CREATE ROLE " + OWNER + " LOGIN PASSWORD '" + OWNER_PASSWORD + "'");
			admin.execute("CREATE ROLE " + APP + " LOGIN PASSWORD '" + APP_PASSWORD + "'");
		}
		return server;
	}
}
