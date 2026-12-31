package dev.luisbretones.vigia.persistence;

import java.time.OffsetDateTime;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/** La sonda contra un PostgreSQL real, con el usuario de la aplicación. */
class JdbcDatabaseProbeTest {

	private TestPostgres database;
	private JdbcTemplate owner;

	@BeforeEach
	void migrar() {
		database = TestPostgres.migratedDatabase();
		owner = new JdbcTemplate(database.owner());
	}

	private void age() {
		owner.update("UPDATE database_probe SET checked_at = '2000-01-01T00:00:00Z'");
	}

	/** Se lee con otra conexión: solo ve lo confirmado. */
	private int yearWritten() {
		return owner.queryForObject("SELECT checked_at FROM database_probe", OffsetDateTime.class).getYear();
	}

	/** Con la base sana la sonda no falla: sin esto, fallar no demostraría nada. */
	private static JdbcDatabaseProbe healthyProbe(DataSource dataSource) {
		JdbcDatabaseProbe probe = new JdbcDatabaseProbe(dataSource);
		assertThatCode(probe::run).doesNotThrowAnyException();
		return probe;
	}

	private static String failureOf(JdbcDatabaseProbe probe) {
		Throwable error = catchThrowable(probe::run);
		assertThat(error).as("la sonda debía fallar").isNotNull();
		return DatabaseErrors.describe(error);
	}

	@Test
	void escribeLaHoraYQuedaConfirmada() {
		age();
		try (HikariDataSource pool = new HikariDataSource()) {
			pool.setJdbcUrl(database.url());
			pool.setUsername(TestPostgres.APP);
			pool.setPassword(TestPostgres.APP_PASSWORD);
			pool.setMaximumPoolSize(1);

			new JdbcDatabaseProbe(pool).run();

			assertThat(yearWritten()).isGreaterThan(2000);
		}
	}

	@Test
	void cienPasadasDejanUnaSolaFila() {
		JdbcDatabaseProbe probe = new JdbcDatabaseProbe(database.app());

		for (int i = 0; i < 100; i++) {
			probe.run();
		}

		assertThat(owner.queryForObject("SELECT count(*) FROM database_probe", Integer.class)).isEqualTo(1);
	}

	@Test
	void conCeroFilasFalla() {
		JdbcDatabaseProbe probe = healthyProbe(database.app());

		owner.update("DELETE FROM database_probe");

		failureOf(probe);
	}

	@Test
	void conDosFilasFalla() {
		JdbcDatabaseProbe probe = healthyProbe(database.app());

		owner.execute("DROP TABLE database_probe");
		owner.execute("CREATE TABLE database_probe (checked_at timestamptz NOT NULL)");
		owner.execute("GRANT UPDATE (checked_at) ON database_probe TO " + TestPostgres.APP);
		owner.execute("INSERT INTO database_probe VALUES (now()), (now())");

		failureOf(probe);
	}

	@Test
	void sinTablaFalla() {
		JdbcDatabaseProbe probe = healthyProbe(database.app());

		owner.execute("DROP TABLE database_probe");

		assertThat(failureOf(probe)).contains("SQLState 42P01");
	}

	@Test
	void sinPermisoParaEscribirFallaAunqueLaBaseResponda() {
		JdbcDatabaseProbe probe = healthyProbe(database.app());

		owner.execute("REVOKE UPDATE (checked_at) ON database_probe FROM " + TestPostgres.APP);

		assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
		assertThat(failureOf(probe)).contains("SQLState 42501");
	}

	@Test
	void conLaBaseEnSoloLecturaFallaAunqueResponda() {
		JdbcDatabaseProbe probe = healthyProbe(database.app());

		String name = owner.queryForObject("SELECT current_database()", String.class);
		owner.execute("ALTER DATABASE " + name + " SET default_transaction_read_only = on");

		// las conexiones nuevas ya nacen en solo lectura
		assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
		assertThat(failureOf(probe)).contains("SQLState 25006");
	}

	/**
	 * El límite de la sonda no puede ser tan corto que dé por caída una base lenta.
	 */
	@Test
	void unaBaseLentaPeroVivaNoFalla() {
		owner.execute("CREATE FUNCTION slow() RETURNS trigger LANGUAGE plpgsql AS"
				+ " 'BEGIN PERFORM pg_sleep(3); RETURN NEW; END'");
		owner.execute("CREATE TRIGGER slow BEFORE UPDATE ON database_probe FOR EACH ROW EXECUTE FUNCTION slow()");

		assertThatCode(new JdbcDatabaseProbe(database.app())::run).doesNotThrowAnyException();
	}
}
