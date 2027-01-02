package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class MigrationTest {

	private static final String PERMISO_DENEGADO = "42501";
	private static final String VIOLA_CHECK = "23514";
	private static final String VIOLA_NOT_NULL = "23502";
	private static final String CLAVE_REPETIDA = "23505";

	private TestPostgres database;

	@BeforeEach
	void migrar() {
		database = TestPostgres.emptyDatabase();
		int executed = database.migrate();

		assertThat(executed).as("migraciones aplicadas en una base vacía").isEqualTo(10);
		assertThat(database.hasTable("check_state")).isTrue();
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
	void migrarPorSegundaVezNoHaceNadaYConservaLosDatos() throws SQLException {
		execute(database.app(), "INSERT INTO check_state (check_name, status, pending_alert, updated_at)"
				+ " VALUES ('web', 'DOWN', 'aviso', now())");

		assertThat(database.migrate()).isZero();

		assertThat(database.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, "aviso"));
	}

	@Test
	void laTablaEsDeVigiaOwner() {
		String tableOwner = new JdbcTemplate(database.owner())
				.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'check_state'", String.class);

		assertThat(tableOwner).isEqualTo(TestPostgres.OWNER);
	}

	@Test
	void vigiaAppPuedeLeerInsertarYActualizar() {
		assertThatNoException().isThrownBy(() -> {
			execute(database.app(),
					"INSERT INTO check_state (check_name, status, updated_at) VALUES ('web', 'UP', now())");
			execute(database.app(), "UPDATE check_state SET status = 'DOWN' WHERE check_name = 'web'");
			execute(database.app(), "SELECT * FROM check_state");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"CREATE TABLE intrusa (id int)", "CREATE TEMP TABLE intrusa (id int)",
			"ALTER TABLE check_state ADD COLUMN extra text", "DROP TABLE check_state", "TRUNCATE check_state",
			"DELETE FROM check_state", "DELETE FROM flyway_schema_history", "DROP TABLE flyway_schema_history"})
	void vigiaAppNoPuedeCambiarTablasNiBorrar(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo(PERMISO_DENEGADO);
	}

	@ParameterizedTest
	@ValueSource(strings = {"PENDING_DOWN", "down", "INVENTADO", "", " UP"})
	void laBaseRechazaEstadosInventados(String status) {
		assertThat(sqlStateDe(database.app(),
				"INSERT INTO check_state (check_name, status, updated_at) VALUES ('web', '" + status + "', now())"))
				.isEqualTo(VIOLA_CHECK);
	}

	@Test
	void laBaseRechazaUnEstadoNulo() {
		assertThat(sqlStateDe(database.app(),
				"INSERT INTO check_state (check_name, status, updated_at) VALUES ('web', NULL, now())"))
				.isIn(VIOLA_NOT_NULL, VIOLA_CHECK);
	}

	@Test
	void laBaseRechazaDosFilasDelMismoCheck() throws SQLException {
		String insert = "INSERT INTO check_state (check_name, status, updated_at) VALUES ('web', 'UP', now())";
		execute(database.app(), insert);

		assertThat(sqlStateDe(database.app(), insert)).isEqualTo(CLAVE_REPETIDA);
	}
}
