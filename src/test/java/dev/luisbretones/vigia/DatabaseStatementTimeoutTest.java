package dev.luisbretones.vigia;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.persistence.DatabaseMigration;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * El límite por sentencia del application.properties real. Sin él, al vencer
 * socketTimeout el cliente cierra el socket, PostgreSQL sigue esperando el
 * bloqueo y cada pasada ocupa otra sesión.
 */
class DatabaseStatementTimeoutTest {

	private static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");

	private final ApplicationContextRunner context = new ApplicationContextRunner()
			.withInitializer(new ConfigDataApplicationContextInitializer())
			.withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class));

	/** La aplicación tal cual, con las conexiones apuntando a la base de prueba. */
	private ApplicationContextRunner connectedTo(TestPostgres database, String url) {
		return context.withPropertyValues(TestPostgres.environment(url).entrySet().stream()
				.map(entry -> entry.getKey() + "=" + entry.getValue()).toArray(String[]::new));
	}

	@Test
	void conLasTablasBloqueadasNoQuedaNingunaSesionEsperando() {
		TestPostgres database = TestPostgres.migratedDatabase();

		connectedTo(database, database.url()).run(started -> {
			DataSource pool = started.getBean(HikariDataSource.class);
			JdbcStateStore checks = new JdbcStateStore(pool);
			JdbcJobStateStore jobs = new JdbcJobStateStore(pool);
			JdbcWatchStore watches = new JdbcWatchStore(pool);
			SavedState check = new SavedState(ServiceStatus.DOWN, null);
			JobState job = new JobState(ServiceStatus.DOWN, null, null);
			// el pool se abre antes del bloqueo
			checks.loadAll();

			try (Connection lock = database.owner().getConnection();
					Statement sql = lock.createStatement();
					ExecutorService threads = Executors.newFixedThreadPool(3)) {
				lock.setAutoCommit(false);
				sql.execute("LOCK TABLE check_state, job_state, job_watch IN ACCESS EXCLUSIVE MODE");
				List<Callable<Throwable>> blocked = List.of(() -> catchThrowable(() -> checks.save("web", check)),
						() -> catchThrowable(() -> jobs.save("copia", job)),
						() -> catchThrowable(() -> watches.watchedSince("copia", NOW)));

				for (Future<Throwable> failure : threads.invokeAll(blocked, 20, TimeUnit.SECONDS)) {
					assertThat(failure.get()).isNotNull();
				}

				// como vigia_app: vigia_owner no ve las esperas de otro usuario
				assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT count(*) FROM pg_stat_activity"
						+ " WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class))
						.as("sesiones esperando el bloqueo").isZero();
				lock.rollback();
			}

			assertThatCode(() -> {
				checks.save("web", check);
				jobs.save("copia", job);
				watches.watchedSince("copia", NOW);
			}).doesNotThrowAnyException();
			assertThat(database.row("web")).isEqualTo(check);
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"-c%20work_mem=8MB", "-c%20statement_timeout=0"})
	void elLimiteSeMantieneSiLaUrlTraeOptions(String options) {
		TestPostgres database = TestPostgres.emptyDatabase();

		connectedTo(database, database.url() + "&options=" + options).run(started -> {
			HikariDataSource pool = started.getBean(HikariDataSource.class);

			assertThat(settingInEveryConnection(pool, "statement_timeout")).hasSize(pool.getMaximumPoolSize())
					.containsOnly("5s");
		});
	}

	/** Las pide todas a la vez para que no se repita ninguna. */
	private static List<String> settingInEveryConnection(HikariDataSource pool, String name) throws SQLException {
		List<Connection> connections = new ArrayList<>();
		List<String> values = new ArrayList<>();
		try {
			for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
				Connection connection = pool.getConnection();
				connections.add(connection);
				try (Statement sql = connection.createStatement(); ResultSet row = sql.executeQuery("SHOW " + name)) {
					row.next();
					values.add(row.getString(1));
				}
			}
		} finally {
			for (Connection connection : connections) {
				connection.close();
			}
		}
		return values;
	}

	@Test
	void unaConsultaDeTresSegundosNoSeCorta() {
		TestPostgres database = TestPostgres.emptyDatabase();

		connectedTo(database, database.url()).run(started -> {
			JdbcTemplate sql = new JdbcTemplate(started.getBean(HikariDataSource.class));

			assertThatCode(() -> sql.execute("SELECT pg_sleep(3)")).doesNotThrowAnyException();
		});
	}

	/** Seis segundos reales: más que el límite de las consultas de vigia_app. */
	@Test
	void unaMigracionQueEsperaMasQueElLimiteTerminaIgual() throws Exception {
		TestPostgres database = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(database.owner()).target("6").load().migrate();
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		Map<String, String> environment = Map.of("VIGIA_DB_URL", database.url(), "VIGIA_DB_MIGRATION_PASSWORD",
				TestPostgres.OWNER_PASSWORD);

		try (Connection lock = database.owner().getConnection();
				Statement sql = lock.createStatement();
				ExecutorService holder = Executors.newSingleThreadExecutor()) {
			lock.setAutoCommit(false);
			sql.execute("LOCK TABLE flyway_schema_history IN ACCESS EXCLUSIVE MODE");
			Future<?> released = holder.submit(() -> {
				sql.execute("SELECT pg_sleep(6)");
				lock.commit();
				return null;
			});

			int code = DatabaseMigration.run(environment, new PrintStream(out, true, StandardCharsets.UTF_8),
					new PrintStream(err, true, StandardCharsets.UTF_8));

			released.get(10, TimeUnit.SECONDS);
			assertThat(code).as(err.toString(StandardCharsets.UTF_8)).isZero();
			assertThat(out.toString(StandardCharsets.UTF_8)).contains("4 migraciones aplicadas");
		}
	}
}
