package dev.luisbretones.vigia.persistence;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** Los límites de tiempo del application.properties real. */
class DatabaseTimeoutsTest {

	private final ApplicationContextRunner context = new ApplicationContextRunner()
			.withInitializer(new ConfigDataApplicationContextInitializer())
			.withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
			.withUserConfiguration(DatabaseConfiguration.class);

	@Test
	void elPoolTieneLosLimitesDeProduccion() {
		context.run(started -> {
			HikariDataSource pool = started.getBean(HikariDataSource.class);

			assertThat(pool.getConnectionTimeout()).isEqualTo(5000);
			assertThat(pool.getDataSourceProperties().getProperty("connectTimeout")).isEqualTo("10");
			assertThat(pool.getDataSourceProperties().getProperty("socketTimeout")).isEqualTo("10");
		});
	}

	@Test
	void flywayTieneLosLimitesDeProduccion() {
		context.run(started -> assertThat(started.getBean(Flyway.class).getConfiguration().getJdbcProperties())
				.containsEntry("connectTimeout", "10").containsEntry("socketTimeout", "10"));
	}

	/**
	 * Límites de 1 s para no esperar: comprueba que Flyway los aplica de verdad.
	 */
	@Test
	void unaBaseQueAceptaYNoContestaNoBloqueaAFlyway() throws IOException {
		try (ServerSocket hung = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
			context.withPropertyValues(
					"VIGIA_DB_URL=jdbc:postgresql://127.0.0.1:" + hung.getLocalPort() + "/vigia?sslmode=disable",
					"spring.flyway.jdbc-properties.connectTimeout=1", "spring.flyway.jdbc-properties.socketTimeout=1")
					.run(started -> assertTimeoutPreemptively(Duration.ofSeconds(6),
							() -> assertThat(catchThrowable(() -> started.getBean(Flyway.class).migrate()))
									.isNotNull()));
		}
	}
}
