package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.DumpHost;
import dev.luisbretones.vigia.support.TestCertificate;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * El cierre de la 2.4: un volcado que se lee entero pero ha perdido datos da un
 * 🔴 y el siguiente bueno un 🟢, con Vigía entera y una base de verdad.
 */
@ExtendWith(OutputCaptureExtension.class)
class SizeAlertTest {

	private static final String ID = "dump-documentos";
	private static final String TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	private final List<VigiaRunner> runners = new ArrayList<>();
	private MockEnvironment environment;
	private TestPostgres database;
	private DumpHost host;
	private int port;

	@BeforeEach
	void preparar() throws IOException {
		database = TestPostgres.migratedDatabase();
		TestCertificate certificate = TestCertificate.shared();
		port = ApiClient.freePort();
		host = new DumpHost(tempDir, ID, port, TOKEN, certificate.certPem());
		environment = new MockEnvironment().withProperty("vigia.api.address", "127.0.0.1")
				.withProperty("vigia.api.port", Integer.toString(port))
				.withProperty("vigia.api.cert", certificate.writeCert(tempDir).toString())
				.withProperty("vigia.api.key", certificate.writeKey(tempDir).toString());
		config("    anomaly: \"0.5\"");
	}

	private void config(String lines) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				jobs:
				  - id: %s
				    schedule: "0 2 * * *"
				    grace: PT2H
				    token_sha256: "%s"
				%s
				""".formatted(ID, ApiClient.sha256(TOKEN), lines));
		environment.withProperty("vigia.config", config.toString());
	}

	@AfterEach
	void parar() {
		runners.forEach(VigiaRunner::destroy);
	}

	private VigiaRunner start() {
		VigiaRunner runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(),
				database.app());
		runners.add(runner);
		runner.run(new DefaultApplicationArguments());
		return runner;
	}

	private void awaitStatus(ServiceStatus status) {
		await().atMost(Duration.ofSeconds(10)).until(() -> {
			JobState state = new JdbcJobStateStore(database.app()).loadAll().get(ID);
			return state != null && state.status() == status && state.pendingAlert() == null;
		});
	}

	private static List<String> alerts(CapturedOutput output) {
		return output.getAll().lines().filter(line -> line.contains("ALERTA")).toList();
	}

	@ParameterizedTest
	@ValueSource(strings = {"postgres", "mariadb"})
	void unVolcadoQueHaPerdidoDatosDaUnRojoYElSiguienteBuenoUnVerde(String kind, CapturedOutput output)
			throws IOException {
		VigiaRunner first = start();
		for (int i = 0; i < 5; i++) {
			assertThat(host.mode("grande").dump(kind, ID).exit()).isZero();
		}
		// el script lo da por bueno: está completo y se lee
		assertThat(host.mode("bueno").dump(kind, ID).exit()).isZero();
		first.destroy();

		VigiaRunner second = start();
		awaitStatus(ServiceStatus.DOWN);
		assertThat(alerts(output)).singleElement().asString().contains("🔴 " + ID, "Recibido", "Referencia", "Mínimo");
		assertThat(host.mode("grande").dump(kind, ID).exit()).isZero();
		second.destroy();

		start();
		awaitStatus(ServiceStatus.UP);
		assertThat(alerts(output)).hasSize(2).last().asString().contains("🟢 " + ID + " se ha recuperado");
		assertThat(host.files()).as("no se borra ninguna").hasSize(7);
	}

	// un script de la 2.1 con anomaly: aceptarlo sería creer que se vigila
	@Test
	void unExitoSinTamanoDa422YNoSeGuarda() throws IOException {
		start();
		ApiClient client = new ApiClient(port, TestCertificate.shared().trusting());
		String path = "/api/v1/checkins/" + ID;
		String body = ApiClient.body(new java.util.UUID(1, 1), java.time.Instant.now());

		assertThat(client.post(path, TOKEN, body)).isEqualTo(422);
		assertThat(client.post(path, "b2".repeat(32), body)).as("sin token no se revela").isEqualTo(401);
		assertThat(new JdbcTemplate(database.owner()).queryForObject("SELECT count(*) FROM job_run", Integer.class))
				.isZero();

		// un fallo nunca lleva tamaño y tiene que entrar
		assertThat(client.post(path + "/fail", TOKEN, body)).isEqualTo(204);
	}

	@Test
	void unaFechaFuturaNoArrancaYDiceElTrabajo() throws IOException {
		config("    anomaly: \"0.5\"\n    size_since: \"2999-01-01\"");

		assertThatThrownBy(this::start).isInstanceOf(IllegalStateException.class).hasMessageContainingAll(ID,
				"size_since");
	}
}
