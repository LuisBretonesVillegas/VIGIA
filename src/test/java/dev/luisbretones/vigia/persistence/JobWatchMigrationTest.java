package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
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

class JobWatchMigrationTest {

	private static final String PERMISO_DENEGADO = "42501";
	private static final String VIOLA_CHECK = "23514";
	private static final String VIOLA_NOT_NULL = "23502";
	private static final String VIOLA_CLAVE_AJENA = "23503";
	private static final String CLAVE_REPETIDA = "23505";

	private static final String RUN = "'00000000-0000-0000-0000-000000000001'";
	private static final String RUN_ROW = "INSERT INTO job_run (job_id, run_id, outcome, received_at) VALUES ('dump', "
			+ RUN + ", 'SUCCESS', now())";
	private static final String WATCH = "INSERT INTO job_watch (job_id, watched_since) VALUES ";
	private static final String DISCARD = "INSERT INTO job_run_discarded (job_id, run_id, discarded_at) VALUES ";
	private static final String DISCARD_ROW = DISCARD + "('dump', " + RUN + ", now())";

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
	void unaBaseConV2YDatosSeActualizaSinPerderlos() throws SQLException {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("2").load().migrate();
		execute(old.app(), "INSERT INTO check_state (check_name, status, pending_alert, updated_at)"
				+ " VALUES ('web', 'DOWN', 'aviso', now())");
		execute(old.app(), "INSERT INTO job_run (job_id, run_id, outcome, received_at) VALUES ('dump', " + RUN
				+ ", 'SUCCESS', '2027-06-10T00:20:00Z')");

		assertThat(old.migrate()).isEqualTo(7);

		assertThat(old.hasTable("job_watch")).isTrue();
		assertThat(old.hasTable("job_run_discarded")).isTrue();
		assertThat(old.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, "aviso"));
		assertThat(new JdbcRunStore(old.app(), java.time.Clock.systemUTC()).lastSuccess("dump"))
				.contains(Instant.parse("2027-06-10T00:20:00Z"));
	}

	@Test
	void lasTablasNuevasSonDeVigiaOwner() {
		assertThat(new JdbcTemplate(database.owner()).queryForList(
				"SELECT tableowner FROM pg_tables WHERE tablename IN ('job_watch', 'job_run_discarded')", String.class))
				.containsExactly(TestPostgres.OWNER, TestPostgres.OWNER);
	}

	@Test
	void vigiaAppPuedeHacerLoQueNecesita() {
		assertThatNoException().isThrownBy(() -> {
			execute(database.app(), RUN_ROW);
			execute(database.app(), WATCH + "('dump', now())");
			execute(database.app(), "UPDATE job_watch SET retired = true, watched_since = now()");
			execute(database.app(), "SELECT * FROM job_watch");
			execute(database.app(), DISCARD_ROW);
			execute(database.app(), "SELECT * FROM job_run_discarded");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"DELETE FROM job_watch", "TRUNCATE job_watch",
			"ALTER TABLE job_watch ADD COLUMN extra text", "DROP TABLE job_watch", "DELETE FROM job_run_discarded",
			"TRUNCATE job_run_discarded", "UPDATE job_run_discarded SET discarded_at = now()",
			"ALTER TABLE job_run_discarded ADD COLUMN extra text", "ALTER TABLE job_run_discarded DISABLE TRIGGER ALL",
			"DROP TABLE job_run_discarded"})
	void vigiaAppNoPuedeBorrarCambiarDescartesNiAlterarLasTablas(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo(PERMISO_DENEGADO);
	}

	@Test
	void retiredEsFalsoPorDefectoYElTrabajoNoSeRepite() throws SQLException {
		execute(database.app(), WATCH + "('dump', now())");

		assertThat(new JdbcTemplate(database.owner()).queryForObject("SELECT retired FROM job_watch", Boolean.class))
				.isFalse();
		assertThat(sqlStateDe(database.app(), WATCH + "('dump', now())")).isEqualTo(CLAVE_REPETIDA);
	}

	@Test
	void jobWatchRechazaVacioYNulos() {
		assertThat(sqlStateDe(database.app(), WATCH + "('', now())")).isEqualTo(VIOLA_CHECK);
		assertThat(sqlStateDe(database.app(), WATCH + "(NULL, now())")).isEqualTo(VIOLA_NOT_NULL);
		assertThat(sqlStateDe(database.app(), WATCH + "('dump', NULL)")).isEqualTo(VIOLA_NOT_NULL);
		assertThat(sqlStateDe(database.app(),
				"INSERT INTO job_watch (job_id, watched_since, retired) VALUES ('dump', now(), NULL)"))
				.isEqualTo(VIOLA_NOT_NULL);
	}

	@Test
	void unDescarteNecesitaSuEjecucionNoSeRepiteYNoAdmiteNulos() throws SQLException {
		assertThat(sqlStateDe(database.app(), DISCARD_ROW)).isEqualTo(VIOLA_CLAVE_AJENA);
		execute(database.app(), RUN_ROW);
		assertThat(sqlStateDe(database.app(), DISCARD + "('otro', " + RUN + ", now())")).isEqualTo(VIOLA_CLAVE_AJENA);
		assertThat(sqlStateDe(database.app(), DISCARD + "('dump', " + RUN + ", NULL)")).isEqualTo(VIOLA_NOT_NULL);
		execute(database.app(), DISCARD_ROW);

		assertThat(sqlStateDe(database.app(), DISCARD_ROW)).isEqualTo(CLAVE_REPETIDA);
	}
}
