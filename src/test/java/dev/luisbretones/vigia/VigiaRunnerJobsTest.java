package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sin la API configurada, ningún trabajo puede avisar. */
class VigiaRunnerJobsTest {

	@TempDir
	Path tempDir;

	private final AtomicInteger connections = new AtomicInteger();
	private TestPostgres database;
	private VigiaRunner runner;

	@AfterEach
	void parar() {
		runner.destroy();
	}

	private void prepare(TestPostgres base, String jobs) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:9/
				    interval_seconds: 3600
				    failures_before_alert: 3
				""" + jobs);
		database = base;
		runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), new DelegatingDataSource(database.app()) {
					@Override
					public Connection getConnection() throws SQLException {
						connections.incrementAndGet();
						return super.getConnection();
					}
				});
	}

	@Test
	void conUnTrabajoNoArrancaYNoTocaLaBase() throws IOException {
		prepare(TestPostgres.emptyDatabase(), """
				jobs:
				  - id: dump-documentos
				    schedule: "0 2 * * *"
				    grace: PT2H
				    token_sha256: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
				""");

		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments())).isInstanceOf(RuntimeException.class)
				.hasMessageContaining("vigia.api.address").hasMessageContaining("API").hasMessageContaining("avisar");

		assertThat(database.hasTable("flyway_schema_history")).as("migraciones").isFalse();
		assertThat(database.hasTable("check_state")).isFalse();
		assertThat(connections).hasValue(0);
	}

	@Test
	void conLaListaDeTrabajosVaciaArrancaNormal() throws IOException {
		prepare(TestPostgres.migratedDatabase(), "jobs: []\n");

		assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();

		assertThat(database.hasTable("check_state")).isTrue();
	}
}
