package dev.luisbretones.vigia;

import java.io.IOException;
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
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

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

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockConstruction;

/** Sin Telegram configurado, los avisos salen por el log. */
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerJobsWithoutApiTest {

	private static final String OPTION = "vigia.jobs-without-api";
	private static final Instant OLD = Instant.parse("2001-06-10T00:20:00Z");
	private static final String CHECKS = """
			checks:
			  - name: web
			    type: http
			    target: http://127.0.0.1:9/
			    interval_seconds: 3600
			    failures_before_alert: 3
			""";
	private static final String JOBS = CHECKS + """
			jobs:
			  - id: declarado
			    schedule: "0 2 * * *"
			    grace: PT2H
			    token_sha256: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
			""";

	@TempDir
	Path tempDir;

	private final List<VigiaRunner> runners = new ArrayList<>();
	private final AtomicInteger connections = new AtomicInteger();
	private TestPostgres database;

	@BeforeEach
	void migrar() {
		database = TestPostgres.migratedDatabase();
	}

	@AfterEach
	void parar() {
		runners.forEach(VigiaRunner::destroy);
	}

	private VigiaRunner runner(String yaml, String option) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), yaml);
		MockEnvironment environment = new MockEnvironment().withProperty("vigia.config", config.toString());
		if (option != null) {
			environment.setProperty(OPTION, option);
		}
		DataSource app = new DelegatingDataSource(database.app()) {
			@Override
			public Connection getConnection() throws SQLException {
				connections.incrementAndGet();
				return super.getConnection();
			}
		};
		VigiaRunner runner = new VigiaRunner(environment, Flyway.configure().dataSource(database.app()).load(), app);
		runners.add(runner);
		return runner;
	}

	private VigiaRunner start(String yaml, String option) throws IOException {
		VigiaRunner runner = runner(yaml, option);
		runner.run(new DefaultApplicationArguments());
		return runner;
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

	private static List<String> optionWarnings(CapturedOutput output) {
		return output.getAll().lines().filter(l -> l.contains("WARN") && l.contains("jobs-without-api")).toList();
	}

	private Map<String, Object> watchRow(String id) {
		return new JdbcTemplate(database.owner()).queryForMap(
				"SELECT retired, watched_since = ? AS untouched FROM job_watch WHERE job_id = ?",
				OffsetDateTime.parse("2001-06-10T00:20:00Z"), id);
	}

	private boolean saved(String id) {
		JobState state = new JdbcJobStateStore(database.app()).loadAll().get(id);
		return state != null && state.status() == ServiceStatus.DOWN && state.pendingAlert() == null;
	}

	@Test
	void unTrabajoVencidoAvisaUnaVezYNoSeRepiteTrasOtroArranque(CapturedOutput output) throws IOException {
		watched("declarado");

		VigiaRunner first = start(JOBS, "true");
		await().atMost(Duration.ofSeconds(10)).until(() -> saved("declarado"));
		assertThat(alerts(output, "🔴 declarado: no ha llegado el aviso")).hasSize(1);
		first.destroy();
		start(JOBS, "true");

		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
				.until(() -> alerts(output, "🔴 declarado").size() == 1);
		assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD, TestPostgres.OWNER_PASSWORD,
				"fallo interno");
	}

	@Test
	void alArrancarSeRetiraElQueSeQuitoYNoElDeclarado(CapturedOutput output) throws IOException {
		watched("declarado", "quitado");

		start(JOBS, "true");

		await().atMost(Duration.ofSeconds(10)).until(
				() -> alerts(output, "dejado de vigilar").size() == 1 && alerts(output, "🔴 declarado").size() == 1);
		assertThat(alerts(output, "dejado de vigilar").getFirst()).contains("quitado").doesNotContain("declarado");
		assertThat(watchRow("declarado")).containsEntry("retired", false).containsEntry("untouched", true);
		assertThat(watchRow("quitado")).containsEntry("retired", true);
		assertThat(alerts(output, "🔴 quitado")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void conLaOpcionActivaCadaArranqueLoAvisaEnElLog(boolean withJobs, CapturedOutput output) throws IOException {
		String yaml = withJobs ? JOBS : CHECKS;

		start(yaml, "true").destroy();
		assertThat(optionWarnings(output)).hasSize(1);
		start(yaml, "true");

		assertThat(optionWarnings(output)).hasSize(2);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "false"})
	void sinLaOpcionActivaNoHayAvisoDeLaOpcion(String option, CapturedOutput output) throws IOException {
		start(CHECKS, option);

		assertThat(optionWarnings(output)).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"false", "", "   ", "FALSE"})
	void conLaOpcionApagadaSigueSinArrancarConTrabajosYNoTocaLaBase(String option) throws IOException {
		VigiaRunner runner = runner(JOBS, option);

		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("jobs");

		assertThat(connections).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"TRUE", "True", " true", "quizas", "2", "true,false", "truee"})
	void cualquierOtroValorNoArrancaNiTocaLaBase(String option) throws IOException {
		VigiaRunner runner = runner(JOBS, option);

		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments())).isInstanceOf(RuntimeException.class);

		assertThat(connections).hasValue(0);
	}

	@Test
	void vigilaLosTrabajosConElEstadoYaRetiradoYDestruirLosPara() throws IOException {
		watched("declarado", "quitado");
		JdbcJobStateStore states = new JdbcJobStateStore(database.app());
		states.save("declarado", new JobState(ServiceStatus.DOWN, null, null));
		states.save("quitado", new JobState(ServiceStatus.DOWN, "pendiente", null));

		try (MockedConstruction<JobScheduler> schedulers = mockConstruction(JobScheduler.class)) {
			start(JOBS, "true").destroy();

			assertThat(schedulers.constructed()).hasSize(1);
			JobScheduler scheduler = schedulers.constructed().getFirst();
			ArgumentCaptor<List<JobDefinition>> jobs = ArgumentCaptor.captor();
			ArgumentCaptor<Map<String, JobState>> saved = ArgumentCaptor.captor();
			InOrder order = inOrder(scheduler);
			order.verify(scheduler).start(any());
			order.verify(scheduler).watch(jobs.capture(), any(), any(), saved.capture());
			order.verify(scheduler).stop();
			assertThat(jobs.getValue()).extracting(JobDefinition::id).containsExactly("declarado");
			assertThat(saved.getValue()).containsEntry("declarado", new JobState(ServiceStatus.DOWN, null, null))
					.containsEntry("quitado", new JobState(ServiceStatus.UP, null, null));
		}
	}
}
