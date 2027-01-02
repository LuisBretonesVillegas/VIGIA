package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JobStateMigrationTest {

	private static final String INSERT = "INSERT INTO job_state (job_id, status, updated_at) VALUES ";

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
	void unaBaseConV3YDatosSeActualizaSinPerderlos() throws SQLException {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("3").load().migrate();
		execute(old.app(), "INSERT INTO check_state (check_name, status, pending_alert, updated_at)"
				+ " VALUES ('web', 'DOWN', 'aviso', now())");
		execute(old.app(), "INSERT INTO job_watch (job_id, watched_since) VALUES ('dump', now())");

		assertThat(old.migrate()).isEqualTo(7);

		assertThat(old.hasTable("job_state")).isTrue();
		assertThat(old.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, "aviso"));
		assertThat(new JdbcTemplate(old.owner()).queryForObject("SELECT job_id FROM job_watch", String.class))
				.isEqualTo("dump");
		assertThat(new JdbcTemplate(old.owner())
				.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'job_state'", String.class))
				.isEqualTo(TestPostgres.OWNER);
	}

	@Test
	void vigiaAppPuedeLeerInsertarYActualizar() {
		assertThatNoException().isThrownBy(() -> {
			execute(database.app(), INSERT + "('dump', 'DOWN', now())");
			execute(database.app(), "UPDATE job_state SET status = 'UP', pending_alert = 'x', last_success = now()");
			execute(database.app(), "SELECT * FROM job_state");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"DELETE FROM job_state", "TRUNCATE job_state",
			"ALTER TABLE job_state ADD COLUMN extra text", "DROP TABLE job_state"})
	void vigiaAppNoPuedeBorrarNiAlterar(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo("42501");
	}

	// 23514: viola un CHECK; 23502: nulo donde no se admite
	@ParameterizedTest
	@CsvSource(delimiter = ';', value = {"('dump', 'PENDING_DOWN', now());23514", "('dump', 'up', now());23514",
			"('dump', '', now());23514", "('', 'UP', now());23514", "(NULL, 'UP', now());23502",
			"('dump', NULL, now());23502", "('dump', 'UP', NULL);23502"})
	void laTablaRechazaDatosNoValidos(String values, String sqlState) {
		assertThat(sqlStateDe(database.app(), INSERT + values)).isEqualTo(sqlState);
	}

	@Test
	void unTrabajoNoSeRepite() throws SQLException {
		execute(database.app(), INSERT + "('dump', 'UP', now())");

		assertThat(sqlStateDe(database.app(), INSERT + "('dump', 'DOWN', now())")).isEqualTo("23505");
	}
}
