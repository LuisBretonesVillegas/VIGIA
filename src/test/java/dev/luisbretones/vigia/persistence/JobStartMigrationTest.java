package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JobStartMigrationTest {

	private static final String RUN = "'00000000-0000-0000-0000-000000000001'";
	private static final String FILA = "INSERT INTO job_start (job_id, run_id, received_at) VALUES ('dump', " + RUN
			+ ", now())";

	private TestPostgres database;

	@BeforeEach
	void migrar() {
		database = TestPostgres.migratedDatabase();
	}

	private static void execute(DataSource dataSource, String sql) throws SQLException {
		try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}

	private static String sqlStateDe(DataSource dataSource, String sql) {
		SQLException error = catchThrowableOfType(SQLException.class, () -> execute(dataSource, sql));
		assertThat((Throwable) error).as("la base debía rechazar: %s", sql).isNotNull();
		return error.getSQLState();
	}

	@Test
	void unaBaseConV8YDatosSeActualizaSinPerderlos() throws SQLException {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("8").load().migrate();
		execute(old.app(), "INSERT INTO job_run (job_id, run_id, outcome, received_at) VALUES ('dump', " + RUN
				+ ", 'SUCCESS', now())");

		assertThat(old.migrate()).isEqualTo(3);

		assertThat(old.hasTable("job_start")).isTrue();
		assertThat(new JdbcTemplate(old.owner()).queryForObject("SELECT count(*) FROM job_run", Integer.class))
				.isEqualTo(1);
	}

	@Test
	void vigiaAppPuedeInsertarYLeer() throws SQLException {
		execute(database.app(), FILA);
		execute(database.app(), "SELECT * FROM job_start");
	}

	@ParameterizedTest
	@ValueSource(strings = {"UPDATE job_start SET received_at = now()", "DELETE FROM job_start", "TRUNCATE job_start",
			"DROP TABLE job_start", "ALTER TABLE job_start ADD COLUMN extra text"})
	void vigiaAppNoPuedeTocarLoGuardado(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo("42501");
	}

	@ParameterizedTest
	@ValueSource(strings = {"(NULL, " + RUN + ", now())", "('dump', NULL, now())", "('dump', " + RUN + ", NULL)"})
	void laBaseRechazaNulos(String values) {
		assertThat(sqlStateDe(database.app(), "INSERT INTO job_start (job_id, run_id, received_at) VALUES " + values))
				.isEqualTo("23502");
	}

	@Test
	void laBaseRechazaUnJobIdVacioYUnaClaveRepetida() throws SQLException {
		assertThat(sqlStateDe(database.app(), FILA.replace("'dump'", "''"))).isEqualTo("23514");
		execute(database.app(), FILA);
		assertThat(sqlStateDe(database.app(), FILA)).isEqualTo("23505");
	}
}
