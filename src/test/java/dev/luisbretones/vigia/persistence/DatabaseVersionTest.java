package dev.luisbretones.vigia.persistence;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class DatabaseVersionTest {

	private static Flyway asApp(TestPostgres database) {
		return Flyway.configure().dataSource(database.app()).load();
	}

	private static TestPostgres migratedUpTo(String version) {
		TestPostgres database = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(database.owner()).target(version).load().migrate();
		return database;
	}

	private static int appliedRows(TestPostgres database) {
		return new JdbcTemplate(database.owner()).queryForObject("SELECT count(*) FROM flyway_schema_history",
				Integer.class);
	}

	private static void isOutdated(TestPostgres database) {
		assertThatThrownBy(() -> DatabaseVersion.check(asApp(database)))
				.isExactlyInstanceOf(OutdatedDatabaseException.class);
	}

	@Test
	void unaBaseEnSuVersionPasa() {
		TestPostgres database = TestPostgres.migratedDatabase();

		assertThatCode(() -> DatabaseVersion.check(asApp(database))).doesNotThrowAnyException();
	}

	@Test
	void unaBaseMasNuevaPasa() {
		TestPostgres database = TestPostgres.migratedDatabase();
		new JdbcTemplate(database.owner()).update("INSERT INTO flyway_schema_history (installed_rank, version,"
				+ " description, type, script, checksum, installed_by, execution_time, success)"
				+ " VALUES (99, '99', 'futura', 'SQL', 'V99__futura.sql', 1, 'vigia_owner', 1, true)");

		assertThatCode(() -> DatabaseVersion.check(asApp(database))).doesNotThrowAnyException();
	}

	@Test
	void unaBaseVaciaEstaAtrasadaYSigueVacia() {
		TestPostgres database = TestPostgres.emptyDatabase();

		isOutdated(database);

		assertThat(database.hasTable("flyway_schema_history")).isFalse();
		assertThat(database.hasTable("check_state")).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = {"1", "6"})
	void conMigracionesPendientesEstaAtrasadaYNoSeAplican(String version) {
		TestPostgres database = migratedUpTo(version);
		new JdbcTemplate(database.owner()).execute("GRANT SELECT ON flyway_schema_history TO " + TestPostgres.APP);
		int before = appliedRows(database);

		isOutdated(database);

		assertThat(appliedRows(database)).isEqualTo(before);
	}

	@Test
	void enV6SinPermisoParaLeerElHistorialEstaAtrasada() {
		TestPostgres database = migratedUpTo("6");
		// la premisa: vigia_app no puede leerlo hasta la V7
		assertThat(DatabaseErrors.describe(catchThrowable(
				() -> new JdbcTemplate(database.app()).queryForList("SELECT * FROM flyway_schema_history"))))
				.contains("42501");

		isOutdated(database);

		assertThat(appliedRows(database)).isEqualTo(6);
	}

	@Test
	void unChecksumDistintoCuentaComoAtrasadaYNoSeRepara() {
		TestPostgres database = TestPostgres.migratedDatabase();
		JdbcTemplate owner = new JdbcTemplate(database.owner());
		owner.update("UPDATE flyway_schema_history SET checksum = 12345 WHERE version = '1'");

		isOutdated(database);

		assertThat(
				owner.queryForObject("SELECT checksum FROM flyway_schema_history WHERE version = '1'", Integer.class))
				.isEqualTo(12345);
	}

	@Test
	void unaBaseQueNoRespondeNoSeConfundeConUnaAtrasada() throws IOException {
		int port;
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			port = socket.getLocalPort();
		}
		Flyway flyway = Flyway.configure().dataSource("jdbc:postgresql://127.0.0.1:" + port + "/vigia?sslmode=disable",
				TestPostgres.APP, TestPostgres.APP_PASSWORD).load();

		Throwable failure = catchThrowable(() -> DatabaseVersion.check(flyway));

		assertThat(failure).isNotNull().isNotInstanceOf(OutdatedDatabaseException.class);
		assertThat(DatabaseErrors.describe(failure)).contains("SQLState 08");
	}
}
