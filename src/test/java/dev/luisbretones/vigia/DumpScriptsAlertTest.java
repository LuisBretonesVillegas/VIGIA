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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.DumpHost;
import dev.luisbretones.vigia.support.TestCertificate;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * El cierre de la 2.1: un volcado roto a propósito da un 🔴 y el siguiente
 * bueno un 🟢, con Vigía entera, su API y una base de verdad.
 */
@ExtendWith(OutputCaptureExtension.class)
class DumpScriptsAlertTest {

	private static final String ID = "dump-documentos";
	private static final String TOKEN = "a1".repeat(32);

	@TempDir
	Path tempDir;

	private final List<VigiaRunner> runners = new ArrayList<>();
	private MockEnvironment environment;
	private TestPostgres database;
	private DumpHost host;

	@BeforeEach
	void preparar() throws IOException {
		database = TestPostgres.migratedDatabase();
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		host = new DumpHost(tempDir, ID, port, TOKEN, certificate.certPem());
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
				""".formatted(ID, ApiClient.sha256(TOKEN)));
		environment = new MockEnvironment().withProperty("vigia.config", config.toString())
				.withProperty("vigia.api.address", "127.0.0.1").withProperty("vigia.api.port", Integer.toString(port))
				.withProperty("vigia.api.cert", certificate.writeCert(tempDir).toString())
				.withProperty("vigia.api.key", certificate.writeKey(tempDir).toString());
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

	// la primera pasada tras arrancar lee la base: reiniciar evita esperar un
	// minuto
	@ParameterizedTest
	@ValueSource(strings = {"postgres", "mariadb"})
	void unVolcadoRotoDaUnaAlertaYElSiguienteBuenoLaRecupera(String kind, CapturedOutput output) throws IOException {
		VigiaRunner first = start();
		assertThat(host.mode("cortado").dump(kind, ID).exit()).isEqualTo(1);
		first.destroy();

		VigiaRunner second = start();
		awaitStatus(ServiceStatus.DOWN);
		assertThat(alerts(output)).singleElement().asString().contains("🔴 " + ID + ": ha avisado de que falló");
		// con la misma hora de fin mandaría el fallo
		await().pollDelay(Duration.ofMillis(1100)).until(() -> true);
		assertThat(host.mode("bueno").dump(kind, ID).exit()).isZero();
		second.destroy();

		start();
		awaitStatus(ServiceStatus.UP);
		assertThat(alerts(output)).hasSize(2).last().asString().contains("🟢 " + ID + " se ha recuperado");
		assertThat(host.files()).hasSize(1);
	}
}
