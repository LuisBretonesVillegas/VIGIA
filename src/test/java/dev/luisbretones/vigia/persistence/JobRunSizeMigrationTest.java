package dev.luisbretones.vigia.persistence;

import java.sql.SQLException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** V10: el tamaño de cada copia. */
class JobRunSizeMigrationTest {

	private static final String INSERT = "INSERT INTO job_run (job_id, run_id, outcome, received_at, bytes)"
			+ " VALUES ('dump', '00000000-0000-0000-0000-000000000001', 'SUCCESS', now(), ";

	private static String sqlState(TestPostgres database, String sql) {
		Throwable error = catchThrowable(() -> new JdbcTemplate(database.app()).execute(sql));
		assertThat(error).as(sql).isNotNull();
		return ((SQLException) error.getCause()).getSQLState();
	}

	@Test
	void unaBaseConV9ConservaSusEjecucionesSinTamano() {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("9").load().migrate();
		new JdbcTemplate(old.app()).update("INSERT INTO job_run (job_id, run_id, outcome, received_at)"
				+ " VALUES ('dump', '00000000-0000-0000-0000-000000000001', 'SUCCESS', now())");

		old.migrate();

		assertThat(new JdbcTemplate(old.app()).queryForMap("SELECT job_id, outcome, bytes FROM job_run"))
				.containsEntry("job_id", "dump").containsEntry("outcome", "SUCCESS").containsEntry("bytes", null);
	}

	@Test
	void unTamanoNegativoSeRechaza() {
		assertThat(sqlState(TestPostgres.migratedDatabase(), INSERT + "-1)")).isEqualTo("23514");
	}

	@ParameterizedTest
	@ValueSource(strings = {"UPDATE job_run SET bytes = 1", "DELETE FROM job_run"})
	void vigiaAppNoPuedeCambiarUnTamanoGuardado(String sql) {
		TestPostgres database = TestPostgres.migratedDatabase();
		new JdbcTemplate(database.app()).update(INSERT + "5)");

		assertThat(sqlState(database, sql)).isEqualTo("42501");
	}
}
