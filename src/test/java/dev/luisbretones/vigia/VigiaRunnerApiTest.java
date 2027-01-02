package dev.luisbretones.vigia;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.TestCertificate;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockConstruction;

/**
 * Los trabajos avisan por la API de verdad. Sin Telegram configurado, las
 * alertas salen por el log.
 */
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerApiTest {

	private static final Instant OLD = Instant.parse("2001-06-10T00:20:00Z");
	private static final String TOKEN = "a1".repeat(32);
	private static final String DECLARED = "/api/v1/checkins/declarado";

	@TempDir
	Path tempDir;

	private final List<VigiaRunner> runners = new ArrayList<>();
	private final AtomicInteger connections = new AtomicInteger();
	private final AtomicInteger webRequests = new AtomicInteger();
	private final int port = ApiClient.freePort();
	private volatile boolean databaseDown;
	private ApiClient client;
	private MockEnvironment environment;
	private HttpServer web;
	private String checks;
	private String jobs;
	private TestPostgres database;

	@BeforeEach
	void preparar() throws IOException {
		database = TestPostgres.migratedDatabase();
		TestCertificate certificate = TestCertificate.shared();
		client = new ApiClient(port, certificate.trusting());
		environment = new MockEnvironment().withProperty("vigia.api.address", "127.0.0.1")
				.withProperty("vigia.api.port", Integer.toString(port))
				.withProperty("vigia.api.cert", certificate.writeCert(tempDir).toString())
				.withProperty("vigia.api.key", certificate.writeKey(tempDir).toString());
		web = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		web.createContext("/", exchange -> {
			webRequests.incrementAndGet();
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
		});
		web.start();
		checks = """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:%d/
				    interval_seconds: 1
				    failures_before_alert: 3
				""".formatted(web.getAddress().getPort());
		jobs = checks + """
				jobs:
				  - id: declarado
				    schedule: "0 2 * * *"
				    grace: PT2H
				    token_sha256: "%s"
				""".formatted(ApiClient.sha256(TOKEN));
	}

	@AfterEach
	void parar() {
		runners.forEach(VigiaRunner::destroy);
		web.stop(0);
	}

	private void withoutApi() {
		String config = environment.getProperty("vigia.config", "");
		environment = new MockEnvironment().withProperty("vigia.config", config);
	}

	private VigiaRunner runner(String yaml) throws IOException {
		environment.setProperty("vigia.config", Files.writeString(tempDir.resolve("checks.yml"), yaml).toString());
		DataSource app = new DelegatingDataSource(database.app()) {
			@Override
			public Connection getConnection() throws SQLException {
				connections.incrementAndGet();
				if (databaseDown) {
					throw new SQLException("caída", "08006");
				}
				return super.getConnection();
			}
		};
		VigiaRunner runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(), app);
		runners.add(runner);
		return runner;
	}

	private VigiaRunner start(String yaml) throws IOException {
		VigiaRunner runner = runner(yaml);
		runner.run(new DefaultApplicationArguments());
		return runner;
	}

	private int post(String suffix) throws IOException {
		return client.post(DECLARED + suffix, TOKEN, ApiClient.body(UUID.randomUUID(), Instant.now()));
	}

	private void watched(String... ids) {
		JdbcWatchStore store = new JdbcWatchStore(database.app());
		for (String id : ids) {
			store.watchedSince(id, OLD);
		}
	}

	private static List<String> alerts(CapturedOutput output, String text) {
		return output.getAll().lines().filter(l -> l.contains("ALERTA") && l.contains(text)).toList();
	}

	private List<String> outcomes() {
		return new JdbcTemplate(database.owner()).queryForList("SELECT job_id || ' ' || outcome FROM job_run",
				String.class);
	}

	private Map<String, Object> watchRow(String id) {
		return new JdbcTemplate(database.owner()).queryForMap(
				"SELECT retired, watched_since = ? AS untouched FROM job_watch WHERE job_id = ?",
				OffsetDateTime.parse("2001-06-10T00:20:00Z"), id);
	}

	private JobState state() {
		return new JdbcJobStateStore(database.app()).loadAll().get("declarado");
	}

	private boolean savedAs(ServiceStatus status) {
		JobState state = state();
		return state != null && state.status() == status && state.pendingAlert() == null;
	}

	// --- arrancar ---

	@Test
	void conTrabajosYSinApiNoArrancaNiTocaLaBaseYDiceQueFalta() throws IOException {
		VigiaRunner runner = runner(jobs);
		withoutApi();
		// la opción antigua ya no quita el bloqueo
		environment.setProperty("vigia.jobs-without-api", "true");
		VigiaRunner without = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(),
				new DelegatingDataSource(database.app()) {
					@Override
					public Connection getConnection() throws SQLException {
						connections.incrementAndGet();
						return super.getConnection();
					}
				});
		runners.add(without);

		assertThatThrownBy(() -> without.run(new DefaultApplicationArguments()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContainingAll("jobs", "vigia.api.address", "vigia.api.cert", "vigia.api.key");

		assertThat(connections).hasValue(0);
		assertThat(runner).isNotNull();
	}

	@ParameterizedTest
	@ValueSource(strings = {"vigia.api.address", "vigia.api.cert", "vigia.api.key"})
	void conLaApiAMediasNoArrancaNiTocaLaBaseAunqueNoHayaTrabajos(String missing) throws IOException {
		VigiaRunner runner = runner(checks);
		environment.setProperty(missing, "");

		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining(missing);

		assertThat(connections).hasValue(0);
	}

	@Test
	void sinTrabajosYSinApiArrancaYNoAbreNingunPuerto(CapturedOutput output) throws IOException {
		VigiaRunner runner = runner(checks);
		withoutApi();
		environment.setProperty("vigia.config", tempDir.resolve("checks.yml").toString());
		runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(), database.app());
		runners.add(runner);

		runner.run(new DefaultApplicationArguments());

		assertThat(output.getAll()).contains("Vigía en marcha").doesNotContain("API abierta");
		assertThatThrownBy(() -> client.connectPlain()).isInstanceOf(IOException.class);
	}

	@Test
	void conApiYSinTrabajosEscuchaYNoAceptaANadie() throws IOException {
		start(checks);

		assertThat(post("")).isEqualTo(401);
	}

	// un fallo que llegase antes del inicio de vigilancia se perdería
	@Test
	void alAbrirLaApiElInicioDeVigilanciaYaEstaGuardadoSinEsperarALaPasada() throws IOException {
		Instant before = Instant.now();
		AtomicInteger watchedWhenOpened = new AtomicInteger();
		try (MockedConstruction<JobScheduler> jobSchedulers = mockConstruction(JobScheduler.class);
				MockedConstruction<CheckScheduler> checkSchedulers = mockConstruction(CheckScheduler.class);
				MockedConstruction<CheckinServer> servers = mockConstruction(CheckinServer.class,
						(mock, context) -> watchedWhenOpened.set(new JdbcTemplate(database.owner()).queryForObject(
								"SELECT count(*) FROM job_watch WHERE NOT retired AND watched_since >= ?",
								Integer.class, OffsetDateTime.ofInstant(before, java.time.ZoneOffset.UTC))))) {
			start(jobs);

			assertThat(servers.constructed()).hasSize(1);
			assertThat(watchedWhenOpened).hasValue(1);
		}
	}

	// --- avisar ---

	@Test
	void unFalloRecibidoPorLaApiAvisaYUnExitoPosteriorRecupera(CapturedOutput output) throws IOException {
		VigiaRunner first = start(jobs);
		assertThat(post("/fail")).isEqualTo(204);
		assertThat(outcomes()).containsExactly("declarado FAIL");
		first.destroy();

		// la primera pasada tras arrancar lo lee de la base
		VigiaRunner second = start(jobs);
		await().atMost(Duration.ofSeconds(10)).until(() -> savedAs(ServiceStatus.DOWN));
		assertThat(alerts(output, "🔴 declarado: ha avisado de que falló")).hasSize(1);
		// un segundo después: con la misma hora de fin mandaría el fallo
		await().pollDelay(Duration.ofMillis(1100)).until(() -> true);
		assertThat(post("")).isEqualTo(204);
		second.destroy();

		start(jobs);
		await().atMost(Duration.ofSeconds(10)).until(() -> savedAs(ServiceStatus.UP));
		assertThat(alerts(output, "🟢 declarado se ha recuperado")).hasSize(1);
		assertThat(alerts(output, "🔴 declarado")).hasSize(1);
	}

	@Test
	void unInicioPorLaApiSinFinalAvisaUnaVezAunqueVigiaSeReinicie(CapturedOutput output) throws IOException {
		String limited = jobs + "    max_runtime: PT1H\n";
		VigiaRunner first = start(limited);
		UUID run = UUID.randomUUID();
		assertThat(client.post(DECLARED + "/start", TOKEN, "run_id=" + run)).isEqualTo(204);
		assertThat(client.post(DECLARED + "/start", TOKEN, "run_id=" + run)).isEqualTo(204);
		first.destroy();
		JdbcTemplate owner = new JdbcTemplate(database.owner());
		assertThat(owner.queryForList("SELECT run_id FROM job_start WHERE job_id = 'declarado'", UUID.class))
				.containsExactly(run);
		// como si hubiera empezado hace 80 minutos
		owner.update("UPDATE job_watch SET watched_since = now() - interval '90 minutes'");
		owner.update("UPDATE job_start SET received_at = now() - interval '80 minutes'");

		VigiaRunner second = start(limited);
		await().atMost(Duration.ofSeconds(10)).until(() -> savedAs(ServiceStatus.DOWN));
		second.destroy();
		start(limited);
		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5)).until(() -> savedAs(ServiceStatus.DOWN));

		assertThat(alerts(output, "🔴 declarado")).singleElement().asString().contains("ha empezado y no ha terminado");
	}

	@Test
	void niElTokenNiSuHashNiLasClavesSalenEnElLog(CapturedOutput output) throws IOException {
		start(jobs);
		post("");
		client.post(DECLARED, "b2".repeat(32), "marcado");

		assertThat(output.getAll()).contains("API abierta en 127.0.0.1:" + port).doesNotContain(TOKEN,
				ApiClient.sha256(TOKEN), "b2b2b2", "marcado", "PRIVATE KEY", TestPostgres.APP_PASSWORD,
				"fallo interno");
	}

	@Test
	void conLaBaseCaidaDa503YLosChecksSiguen() throws IOException {
		start(jobs);
		assertThat(post("")).isEqualTo(204);

		databaseDown = true;
		assertThat(post("")).isEqualTo(503);
		int seen = webRequests.get();
		await().atMost(Duration.ofSeconds(10)).until(() -> webRequests.get() > seen + 1);

		databaseDown = false;
		assertThat(post("")).isEqualTo(204);
		assertThat(outcomes()).hasSize(2);
	}

	// si no arrancase, el puerto ocupado dejaría también los checks sin vigilar
	@Test
	void conElPuertoOcupadoVigilaIgualYAvisa(CapturedOutput output) throws IOException {
		try (ServerSocket taken = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
			assertThat(taken.isBound()).isTrue();

			start(jobs);

			await().atMost(Duration.ofSeconds(10)).until(() -> webRequests.get() >= 2);
			assertThat(alerts(output, "🔴 Vigía no puede abrir su API")).hasSize(1);
		}
	}

	// --- vigilar y parar ---

	@Test
	void unTrabajoVencidoAvisaUnaVezYNoSeRepiteTrasOtroArranque(CapturedOutput output) throws IOException {
		watched("declarado");

		VigiaRunner first = start(jobs);
		await().atMost(Duration.ofSeconds(10)).until(() -> savedAs(ServiceStatus.DOWN));
		assertThat(alerts(output, "🔴 declarado: no ha llegado el aviso")).hasSize(1);
		first.destroy();
		start(jobs);

		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
				.until(() -> alerts(output, "🔴 declarado").size() == 1);
		assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD, TestPostgres.OWNER_PASSWORD,
				"fallo interno");
	}

	@Test
	void alArrancarSeRetiraElQueSeQuitoYNoElDeclarado(CapturedOutput output) throws IOException {
		watched("declarado", "quitado");

		start(jobs);

		await().atMost(Duration.ofSeconds(10)).until(
				() -> alerts(output, "dejado de vigilar").size() == 1 && alerts(output, "🔴 declarado").size() == 1);
		assertThat(alerts(output, "dejado de vigilar").getFirst()).contains("quitado").doesNotContain("declarado");
		assertThat(watchRow("declarado")).containsEntry("retired", false).containsEntry("untouched", true);
		assertThat(watchRow("quitado")).containsEntry("retired", true);
		assertThat(alerts(output, "🔴 quitado")).isEmpty();
	}

	@Test
	void vigilaLosTrabajosConElEstadoYaRetiradoYAlPararCierraAntesLaApi() throws IOException {
		watched("declarado", "quitado");
		JdbcJobStateStore states = new JdbcJobStateStore(database.app());
		states.save("declarado", new JobState(ServiceStatus.DOWN, null, null));
		states.save("quitado", new JobState(ServiceStatus.DOWN, "pendiente", null));

		try (MockedConstruction<JobScheduler> schedulers = mockConstruction(JobScheduler.class);
				MockedConstruction<CheckScheduler> checkSchedulers = mockConstruction(CheckScheduler.class);
				MockedConstruction<CheckinServer> servers = mockConstruction(CheckinServer.class)) {
			start(jobs).destroy();

			assertThat(schedulers.constructed()).hasSize(1);
			JobScheduler scheduler = schedulers.constructed().getFirst();
			CheckinServer server = servers.constructed().getFirst();
			ArgumentCaptor<List<JobDefinition>> watched = ArgumentCaptor.captor();
			ArgumentCaptor<Map<String, JobState>> saved = ArgumentCaptor.captor();
			InOrder order = inOrder(scheduler, server, checkSchedulers.constructed().getFirst());
			order.verify(scheduler).start(any());
			order.verify(scheduler).watch(watched.capture(), any(), any(), saved.capture());
			order.verify(scheduler).keepOpen(any());
			order.verify(server).stop();
			order.verify(checkSchedulers.constructed().getFirst()).stop();
			order.verify(scheduler).stop();
			assertThat(watched.getValue()).extracting(JobDefinition::id).containsExactly("declarado");
			assertThat(saved.getValue()).containsEntry("declarado", new JobState(ServiceStatus.DOWN, null, null))
					.containsEntry("quitado", new JobState(ServiceStatus.UP, null, null));
		}
	}

	@Test
	void alPararSeCierraElPuerto() throws IOException {
		VigiaRunner runner = start(jobs);
		assertThat(post("")).isEqualTo(204);

		runner.destroy();

		assertThatThrownBy(() -> client.connectPlain()).isInstanceOf(IOException.class);
	}
}
