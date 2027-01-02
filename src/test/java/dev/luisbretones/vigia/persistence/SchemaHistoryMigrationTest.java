package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** V7: vigia_app puede leer el historial de Flyway, y nada más. */
class SchemaHistoryMigrationTest {

	private static final String LEER = "SELECT * FROM flyway_schema_history";

	private static void execute(DataSource dataSource, String sql) throws SQLException {
		try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"INSERT INTO flyway_schema_history (installed_rank, description, type, script, installed_by,"
					+ " execution_time, success) VALUES (999, 'x', 'SQL', 'x', 'x', 0, true)",
			"UPDATE flyway_schema_history SET success = false", "DELETE FROM flyway_schema_history",
			"TRUNCATE flyway_schema_history"})
	void vigiaAppPuedeLeerElHistorialPeroNoCambiarlo(String sql) {
		TestPostgres database = TestPostgres.migratedDatabase();

		assertThatNoException().isThrownBy(() -> execute(database.app(), LEER));
		SQLException error = catchThrowableOfType(SQLException.class, () -> execute(database.app(), sql));

		assertThat((Throwable) error).isNotNull();
		assertThat(error.getSQLState()).isEqualTo("42501");
	}

	@Test
	void unaBaseConV6RecibeElPermisoAlMigrar() {
		TestPostgres database = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(database.owner()).target("6").load().migrate();

		assertThat(database.migrate()).isEqualTo(5);

		assertThat(new JdbcTemplate(database.app())
				.queryForObject("SELECT max(version::int) FROM flyway_schema_history", Integer.class)).isEqualTo(11);
	}

	@Test
	void vigiaAppPuedeValidarUnaBaseMigrada() {
		TestPostgres database = TestPostgres.migratedDatabase();

		assertThatNoException().isThrownBy(() -> Flyway.configure().dataSource(database.app()).load().validate());
	}
}
