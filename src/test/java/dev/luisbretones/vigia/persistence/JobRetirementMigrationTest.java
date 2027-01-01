package dev.luisbretones.vigia.persistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class JobRetirementMigrationTest {

	@TempDir
	Path tempDir;

	private static TestPostgres databaseAtV5() {
		TestPostgres database = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(database.owner()).target("5").load().migrate();
		JdbcTemplate app = new JdbcTemplate(database.app());
		app.update("INSERT INTO job_watch (job_id, watched_since, retired) VALUES ('dump', now(), false),"
				+ " ('viejo', now(), true)");
		app.update("INSERT INTO job_state (job_id, status, updated_at) VALUES ('dump', 'DOWN', now())");
		return database;
	}

	private static List<String> marks(TestPostgres database) {
		return new JdbcTemplate(database.app())
				.queryForList("SELECT job_id || ':' || retired || ':' || coalesce(unreported_retirement::text, 'nula')"
						+ " FROM job_watch ORDER BY job_id", String.class);
	}

	@Test
	void unaBaseConV5YDatosConservaLasFilasYDejaLaMarcaNula() {
		TestPostgres database = databaseAtV5();

		assertThat(database.migrate()).isEqualTo(3);

		assertThat(marks(database)).containsExactly("dump:false:nula", "viejo:true:nula");
		assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT status FROM job_state", String.class))
				.isEqualTo("DOWN");
	}

	@Test
	void conLaTablaOcupadaFallaEnPocosSegundosYElReintentoTermina() throws Exception {
		TestPostgres database = databaseAtV5();
		ExecutorService migrator = Executors.newSingleThreadExecutor();
		try {
			try (Connection reader = database.owner().getConnection(); Statement statement = reader.createStatement()) {
				reader.setAutoCommit(false);
				statement.execute("LOCK TABLE job_watch IN ACCESS SHARE MODE");

				Future<Integer> migration = migrator.submit(database::migrate);
				Throwable error = catchThrowable(() -> migration.get(20, TimeUnit.SECONDS));

				assertThat(error).as("debía rendirse con la tabla ocupada").isInstanceOf(ExecutionException.class);
				// 55P03: no se consiguió el bloqueo a tiempo
				assertThat(DatabaseErrors.describe(error)).contains("55P03");
				reader.rollback();
			}
			assertThat(migrator.submit(database::migrate).get(Duration.ofSeconds(20).toSeconds(), TimeUnit.SECONDS))
					.isEqualTo(3);
			assertThat(marks(database)).containsExactly("dump:false:nula", "viejo:true:nula");
		} finally {
			migrator.shutdownNow();
		}
	}

	@Test
	void elJarAnteriorArrancaYTrabajaSobreUnaBaseEnV6() throws IOException, SQLException {
		TestPostgres database = databaseAtV5();
		database.migrate();
		assertThat(marks(database)).hasSize(2);
		for (String name : List.of("V1__check_state", "V2__job_run", "V3__job_watch", "V4__job_state",
				"V5__database_probe")) {
			try (InputStream sql = getClass().getResourceAsStream("/db/migration/" + name + ".sql")) {
				Files.copy(sql, tempDir.resolve(name + ".sql"));
			}
		}

		assertThat(Flyway.configure().dataSource(database.owner()).locations("filesystem:" + tempDir).load()
				.migrate().migrationsExecuted).isZero();

		// las sentencias del jar anterior, tal cual
		JdbcTemplate app = new JdbcTemplate(database.app());
		app.update("""
				WITH newly_retired AS (
					UPDATE job_watch SET retired = true
					WHERE job_id <> ALL (?) AND NOT retired
					RETURNING job_id)
				UPDATE job_state SET status = 'UP', pending_alert = NULL, last_success = NULL, updated_at = now()
				FROM newly_retired WHERE job_state.job_id = newly_retired.job_id
				""",
				statement -> statement.setArray(1, statement.getConnection().createArrayOf("text", new Object[0])));
		for (String jobId : List.of("dump", "nuevo")) {
			app.update("""
					INSERT INTO job_watch (job_id, watched_since) VALUES (?, now())
					ON CONFLICT (job_id) DO UPDATE SET watched_since = excluded.watched_since, retired = false
					WHERE job_watch.retired OR job_watch.watched_since > excluded.watched_since
					""", jobId);
		}
		assertThat(app.queryForList(
				"SELECT job_id FROM job_watch WHERE NOT retired AND watched_since <= now() ORDER BY job_id",
				String.class)).containsExactly("dump", "nuevo");
		assertThat(app.queryForObject("SELECT status FROM job_state", String.class)).isEqualTo("UP");
	}
}
