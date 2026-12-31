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

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class DatabaseProbeMigrationTest {

	private static final String INSERT = "INSERT INTO database_probe (only_row, checked_at) VALUES ";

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

	private static int rows(TestPostgres target) {
		return new JdbcTemplate(target.owner()).queryForObject("SELECT count(*) FROM database_probe", Integer.class);
	}

	private boolean granted(String sql) {
		return new JdbcTemplate(database.owner()).queryForObject("SELECT " + sql, Boolean.class);
	}

	@Test
	void unaBaseConV4SeActualizaYQuedaConSuFila() {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("4").load().migrate();

		assertThat(old.migrate()).isEqualTo(1);

		assertThat(rows(old)).isEqualTo(1);
		assertThat(new JdbcTemplate(old.owner())
				.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'database_probe'", String.class))
				.isEqualTo(TestPostgres.OWNER);
	}

	@Test
	void naceConUnaSolaFila() {
		assertThat(new JdbcTemplate(database.owner()).queryForObject(
				"SELECT count(*) FROM database_probe WHERE only_row AND checked_at IS NOT NULL", Integer.class))
				.isEqualTo(1);
		assertThat(rows(database)).isEqualTo(1);
	}

	// 23505: clave repetida; 23514: viola un CHECK; 23502: nulo donde no se admite
	@ParameterizedTest
	@CsvSource(delimiter = ';', value = {"(true, now());23505", "(DEFAULT, now());23505", "(false, now());23514",
			"(NULL, now());23502"})
	void niElDuenoPuedeMeterUnaSegundaFila(String values, String sqlState) {
		assertThat(sqlStateDe(database.owner(), INSERT + values)).isEqualTo(sqlState);
		assertThat(rows(database)).isEqualTo(1);
	}

	@Test
	void laHoraNoPuedeSerNula() {
		assertThat(sqlStateDe(database.owner(), "UPDATE database_probe SET checked_at = NULL")).isEqualTo("23502");
	}

	@Test
	void vigiaAppPuedeActualizarLaHora() throws SQLException {
		try (Connection connection = database.app().getConnection();
				Statement statement = connection.createStatement()) {
			assertThat(statement.executeUpdate("UPDATE database_probe SET checked_at = now()")).isEqualTo(1);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"INSERT INTO database_probe (checked_at) VALUES (now())", "DELETE FROM database_probe",
			"TRUNCATE database_probe", "SELECT * FROM database_probe", "SELECT checked_at FROM database_probe",
			"SELECT count(*) FROM database_probe", "UPDATE database_probe SET only_row = true",
			"UPDATE database_probe SET checked_at = now() WHERE only_row",
			"UPDATE database_probe SET checked_at = now() RETURNING checked_at",
			"ALTER TABLE database_probe ADD COLUMN extra text", "DROP TABLE database_probe"})
	void vigiaAppNoPuedeHacerNadaMas(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo("42501");
		assertThat(rows(database)).isEqualTo(1);
	}

	@ParameterizedTest
	@ValueSource(strings = {"SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER"})
	void elCatalogoNoDaNingunPermisoDeTabla(String privilege) {
		assertThat(granted("has_table_privilege('vigia_app', 'database_probe', '" + privilege + "')")).isFalse();
	}

	@Test
	void elCatalogoSoloDaActualizarLaColumnaDeLaHora() {
		assertThat(granted("has_column_privilege('vigia_app', 'database_probe', 'checked_at', 'UPDATE')")).isTrue();
		assertThat(granted(
				"has_column_privilege('vigia_app', 'database_probe', 'checked_at', 'UPDATE WITH GRANT OPTION')"))
				.isFalse();
		assertThat(granted("has_column_privilege('vigia_app', 'database_probe', 'only_row', 'UPDATE')")).isFalse();
		assertThat(granted("has_any_column_privilege('vigia_app', 'database_probe', 'SELECT, INSERT, REFERENCES')"))
				.isFalse();
	}
}
