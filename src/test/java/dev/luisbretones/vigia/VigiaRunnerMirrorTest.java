package dev.luisbretones.vigia;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.HeartbeatTask;
import dev.luisbretones.vigia.scheduler.MirrorTask;
import dev.luisbretones.vigia.support.FakeAlertmanager;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/** El espejo va en su propio hilo, y apagado no existe. */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerMirrorTest {

	private static final String SECRET = "clave-secreta";

	@TempDir
	Path tempDir;

	private final AtomicInteger webRequests = new AtomicInteger();
	private final FakeAlertmanager alertmanager = new FakeAlertmanager(Clock.systemUTC());
	private final TestPostgres database = TestPostgres.migratedDatabase();
	private HttpServer web;
	private VigiaRunner runner;

	@BeforeEach
	void preparar() throws IOException {
		web = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		web.createContext("/", exchange -> {
			webRequests.incrementAndGet();
			exchange.sendResponseHeaders(500, -1);
			exchange.close();
		});
		web.start();
	}

	@AfterEach
	void parar() {
		if (runner != null) {
			runner.destroy();
		}
		web.stop(0);
		alertmanager.close();
	}

	private void run(Map<String, String> settings) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:%d/
				    interval_seconds: 1
				    failures_before_alert: 2
				""".formatted(web.getAddress().getPort()));
		MockEnvironment environment = new MockEnvironment().withProperty("vigia.config", config.toString());
		settings.forEach(environment::setProperty);
		runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(), database.app());
		runner.run(new DefaultApplicationArguments());
	}

	@Test
	void resuelveLoRetiradoConLosNombresQueGuardaLaBase() throws IOException {
		JdbcTemplate jdbc = new JdbcTemplate(database.owner());
		jdbc.update("INSERT INTO check_state (check_name, status, updated_at) VALUES ('viejo', 'DOWN', now())");
		jdbc.update("INSERT INTO check_state (check_name, status, updated_at) VALUES ('web', 'DOWN', now())");
		jdbc.update("INSERT INTO job_state (job_id, status, updated_at) VALUES ('copia-vieja', 'UP', now())");

		run(Map.of("VIGIA_ALERTMANAGER_URL", alertmanager.url()));

		await().untilAsserted(() -> assertThat(String.join("\n", alertmanager.bodies))
				.contains("\"VigiaCheck\",\"vigia_name\":\"viejo\"")
				.contains("\"VigiaJob\",\"vigia_name\":\"copia-vieja\""));
		// web está caída: puede salir como activa, pero nunca como resuelta
		assertThat(alertmanager.bodies).filteredOn(body -> body.contains("\"web\""))
				.allMatch(body -> !body.replaceAll(".*startsAt\":\"([^\"]*)\".*", "$1")
						.equals(body.replaceAll(".*endsAt\":\"([^\"]*)\".*", "$1")));
	}

	@Test
	void colgadoNoFrenaLosChecksNiLosAvisosNiElLatidoNiLaParada(CapturedOutput output) throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch stopped = new CountDownLatch(1);
		try (MockedConstruction<MirrorTask> mirrors = mockConstruction(MirrorTask.class,
				(mirror, context) -> doAnswer(call -> {
					try {
						release.await();
					} catch (InterruptedException e) {
						stopped.countDown();
					}
					return null;
				}).when(mirror).run());
				MockedConstruction<HeartbeatTask> beats = mockConstruction(HeartbeatTask.class)) {
			run(Map.of("VIGIA_ALERTMANAGER_URL", alertmanager.url(), "VIGIA_HEARTBEAT_URL",
					"https://latidos.invalid/x"));
			verify(mirrors.constructed().getFirst(), timeout(5000)).run();

			int before = webRequests.get();
			await().untilAsserted(() -> {
				assertThat(webRequests.get()).isGreaterThan(before + 2);
				assertThat(output.getAll()).contains("🔴 web está DOWN");
			});
			verify(beats.constructed().getFirst(), timeout(5000)).run();
			long start = System.nanoTime();
			runner.destroy();
			assertThat(System.nanoTime() - start).isLessThan(5_000_000_000L);
			assertThat(stopped.await(5, TimeUnit.SECONDS)).as("el espejo también se para").isTrue();
		} finally {
			release.countDown();
		}
	}

	@Test
	void sinConfigurarNoHayEspejo() throws IOException {
		try (MockedConstruction<MirrorTask> mirrors = mockConstruction(MirrorTask.class)) {
			run(Map.of("VIGIA_ALERTMANAGER_URL", ""));

			assertThat(mirrors.constructed()).isEmpty();
		}
	}

	/** El espejo es un añadido: nada suyo puede dejar los checks sin vigilar. */
	@ParameterizedTest
	@CsvSource({"VIGIA_ALERTMANAGER_URL,http://192.0.2.1/" + SECRET,
			"VIGIA_ALERTMANAGER_URL,https://x/" + SECRET + "${a}", "VIGIA_ALERTMANAGER_PASSWORD," + SECRET + "${a}",
			"VIGIA_ALERTMANAGER_PASSWORD," + SECRET, "VIGIA_ALERTMANAGER_CA,/no/existe/" + SECRET})
	void unaConfiguracionMalaLoApagaYSeSigueVigilando(String name, String value, CapturedOutput output)
			throws IOException {
		Map<String, String> settings = new HashMap<>(Map.of("VIGIA_ALERTMANAGER_URL", "https://127.0.0.1:1"));
		if (!name.endsWith("_CA")) {
			settings.clear();
		}
		settings.put(name, value);
		try (MockedConstruction<MirrorTask> mirrors = mockConstruction(MirrorTask.class)) {
			run(settings);

			assertThat(mirrors.constructed()).isEmpty();
			await().untilAsserted(() -> assertThat(webRequests.get()).isPositive());
		}
		assertThat(output.getAll()).containsPattern("ERROR.*espejo de Alertmanager apagado.*VIGIA_ALERTMANAGER_")
				.doesNotContain(SECRET);
	}
}
