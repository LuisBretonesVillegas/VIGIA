package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.FakeAlertmanager;
import dev.luisbretones.vigia.support.TestCertificate;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Un trabajo declarado y caído no puede salir como retirado. */
class VigiaRunnerMirrorDeclaredJobTest {

	@TempDir
	Path tempDir;

	@Test
	void unTrabajoDeclaradoYCaidoNoSeResuelveAlArrancar() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		TestPostgres database = TestPostgres.migratedDatabase();
		JdbcTemplate jdbc = new JdbcTemplate(database.owner());
		jdbc.update("INSERT INTO job_state (job_id, status, updated_at) VALUES ('dump', 'DOWN', now())");
		jdbc.update("INSERT INTO job_state (job_id, status, updated_at) VALUES ('viejo', 'UP', now())");
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				jobs:
				  - id: dump
				    schedule: "0 2 * * *"
				    grace: PT2H
				    token_sha256: "%s"
				""".formatted("ab".repeat(32)));
		try (FakeAlertmanager alertmanager = new FakeAlertmanager(Clock.systemUTC())) {
			MockEnvironment environment = new MockEnvironment().withProperty("vigia.config", config.toString())
					.withProperty("vigia.api.address", "127.0.0.1")
					.withProperty("vigia.api.port", Integer.toString(ApiClient.freePort()))
					.withProperty("vigia.api.cert", certificate.writeCert(tempDir).toString())
					.withProperty("vigia.api.key", certificate.writeKey(tempDir).toString())
					.withProperty("VIGIA_ALERTMANAGER_URL", alertmanager.url());
			VigiaRunner runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(),
					database.app());
			try {
				runner.run(new DefaultApplicationArguments());
				await().during(java.time.Duration.ofSeconds(2))
						.untilAsserted(() -> assertThat(String.join("\n", alertmanager.bodies)).contains("\"viejo\""));
				assertThat(alertmanager.bodies).filteredOn(body -> body.contains("\"dump\""))
						.allMatch(body -> !body.replaceAll(".*startsAt\":\"([^\"]*)\".*", "$1")
								.equals(body.replaceAll(".*endsAt\":\"([^\"]*)\".*", "$1")));
			} finally {
				runner.destroy();
			}
		}
	}
}
