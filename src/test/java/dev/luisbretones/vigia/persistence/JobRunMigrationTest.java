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

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JobRunMigrationTest {

	private static final String PERMISO_DENEGADO = "42501";
	private static final String VIOLA_CHECK = "23514";
	private static final String VIOLA_NOT_NULL = "23502";
	private static final String CLAVE_REPETIDA = "23505";

	private static final String RUN = "'00000000-0000-0000-0000-000000000001'";
	private static final String INSERT = "INSERT INTO job_run (job_id, run_id, outcome, received_at) VALUES ";
	private static final String FILA = INSERT + "('dump', " + RUN + ", 'SUCCESS', now())";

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
	void enUnaBaseVaciaSeCreaJobRunConSusColumnas() {
		assertThat(database.hasTable("job_run")).isTrue();
		assertThat(new JdbcTemplate(database.owner()).queryForList(
				"SELECT column_name || ' ' || data_type || ' ' || is_nullable FROM information_schema.columns"
						+ " WHERE table_name = 'job_run' ORDER BY column_name",
				String.class)).containsExactly("bytes bigint YES", "finished_at timestamp with time zone YES",
						"job_id text NO", "outcome text NO", "received_at timestamp with time zone NO",
						"run_id uuid NO");
	}

	@Test
	void unaBaseConV1YDatosSeActualizaSinPerderlos() throws SQLException {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("1").load().migrate();
		execute(old.app(), "INSERT INTO check_state (check_name, status, pending_alert, updated_at)"
				+ " VALUES ('web', 'DOWN', 'aviso', now())");

		assertThat(old.migrate()).isEqualTo(10);

		assertThat(old.hasTable("job_run")).isTrue();
		assertThat(old.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, "aviso"));
	}

	@Test
	void jobRunEsDeVigiaOwner() {
		assertThat(new JdbcTemplate(database.owner())
				.queryForList("SELECT tableowner FROM pg_tables WHERE tablename = 'job_run'", String.class))
				.containsExactly(TestPostgres.OWNER);
	}

	@Test
	void vigiaAppPuedeInsertarYLeer() {
		assertThatNoException().isThrownBy(() -> {
			execute(database.app(), FILA);
			execute(database.app(), "SELECT * FROM job_run");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = {"UPDATE job_run SET outcome = 'FAIL'", "UPDATE job_run SET received_at = now()",
			"DELETE FROM job_run", "TRUNCATE job_run", "ALTER TABLE job_run ADD COLUMN extra text",
			"ALTER TABLE job_run DISABLE TRIGGER ALL", "DROP TABLE job_run"})
	void vigiaAppNoPuedeTocarLoGuardado(String sql) {
		assertThat(sqlStateDe(database.app(), sql)).isEqualTo(PERMISO_DENEGADO);
	}

	@ParameterizedTest
	@ValueSource(strings = {"success", "fail", "OK", "INVENTADO", "", " SUCCESS"})
	void laBaseRechazaResultadosInventados(String outcome) {
		assertThat(sqlStateDe(database.app(), INSERT + "('dump', " + RUN + ", '" + outcome + "', now())"))
				.isEqualTo(VIOLA_CHECK);
	}

	@ParameterizedTest
	@ValueSource(strings = {"(NULL, " + RUN + ", 'SUCCESS', now())", "('dump', NULL, 'SUCCESS', now())",
			"('dump', " + RUN + ", NULL, now())", "('dump', " + RUN + ", 'SUCCESS', NULL)"})
	void laBaseRechazaNulos(String values) {
		assertThat(sqlStateDe(database.app(), INSERT + values)).isEqualTo(VIOLA_NOT_NULL);
	}

	@Test
	void laBaseRechazaUnJobIdVacio() {
		assertThat(sqlStateDe(database.app(), INSERT + "('', " + RUN + ", 'SUCCESS', now())")).isEqualTo(VIOLA_CHECK);
	}

	@Test
	void laClaveEsElTrabajoMasElRunId() throws SQLException {
		execute(database.app(), FILA);

		assertThat(sqlStateDe(database.app(), INSERT + "('dump', " + RUN + ", 'FAIL', now())"))
				.isEqualTo(CLAVE_REPETIDA);
		assertThatNoException()
				.isThrownBy(() -> execute(database.app(), INSERT + "('vzdump', " + RUN + ", 'SUCCESS', now())"));
	}
}
