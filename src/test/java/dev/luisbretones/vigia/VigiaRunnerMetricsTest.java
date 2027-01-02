package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;
import dev.luisbretones.vigia.support.TestPostgres;

import static dev.luisbretones.vigia.support.ApiClient.bearer;
import static dev.luisbretones.vigia.support.ApiClient.request;
import static dev.luisbretones.vigia.support.ApiClient.sha256;
import static dev.luisbretones.vigia.support.ApiClient.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

/** Las métricas se encienden con su hash, y un valor malo impide arrancar. */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerMetricsTest {

	private static final String TOKEN = "c3".repeat(32);
	private static final String JOB_TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	private final int port = ApiClient.freePort();
	private final ApiClient client = new ApiClient(port, TestCertificate.shared().trusting());
	private VigiaRunner runner;

	private MockEnvironment withApi() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		return new MockEnvironment().withProperty("vigia.api.address", "127.0.0.1")
				.withProperty("vigia.api.port", Integer.toString(port))
				.withProperty("vigia.api.cert", certificate.writeCert(tempDir).toString())
				.withProperty("vigia.api.key", certificate.writeKey(tempDir).toString());
	}

	private void run(MockEnvironment environment) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				""" + (environment.containsProperty("vigia.api.address") ? """
				jobs:
				  - id: dump
				    schedule: "0 2 * * *"
				    grace: PT2H
				    token_sha256: "%s"
				""".formatted(sha256(JOB_TOKEN)) : ""));
		TestPostgres database = TestPostgres.migratedDatabase();
		runner = new VigiaRunner(environment.withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
		runner.run(new DefaultApplicationArguments());
	}

	@AfterEach
	void parar() {
		if (runner != null) {
			runner.destroy();
		}
	}

	private String get() throws IOException {
		return client.raw(request("GET", "/metrics", bearer(TOKEN), ""));
	}

	@Test
	void conSuHashSeVeElEstadoDeVerdad() throws IOException {
		run(withApi().withProperty("vigia.metrics.token_sha256", sha256(TOKEN)));

		await().untilAsserted(() -> assertThat(get()).contains("vigia_job_state{vigia_job=\"dump\"} 1",
				"vigia_database_state 1", "vigia_task_seconds_since_good_pass{vigia_task=\"informe semanal\"}"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "  "})
	void sinHashNoExisten(String empty) throws IOException {
		run(withApi().withProperty("vigia.metrics.token_sha256", empty));

		assertThat(status(get())).isEqualTo(404);
	}

	@Test
	void sinApiNoArranca() {
		assertThat(catchThrowable(
				() -> run(new MockEnvironment().withProperty("vigia.metrics.token_sha256", sha256(TOKEN)))))
				.hasMessageContaining("vigia.metrics.token_sha256").hasMessageContaining("vigia.api.address");
	}

	@Test
	void elMismoTokenQueUnTrabajoNoArranca() {
		assertThat(catchThrowable(() -> run(withApi().withProperty("vigia.metrics.token_sha256", sha256(JOB_TOKEN)))))
				.hasMessageContaining("vigia.metrics.token_sha256").hasMessageNotContaining(sha256(JOB_TOKEN));
	}

	@ParameterizedTest
	@ValueSource(strings = {"clave-secreta", "clave-secreta${abc}", "C3c3clave-secreta"})
	void unValorMaloNoArrancaNiSeEnsena(String value, CapturedOutput output) {
		Throwable error = catchThrowable(() -> run(withApi().withProperty("vigia.metrics.token_sha256", value)));

		assertThat(error).hasMessageContaining("vigia.metrics.token_sha256");
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			assertThat(cause.toString()).doesNotContain("clave-secreta");
		}
		assertThat(output.getAll()).doesNotContain("clave-secreta");
	}
}
