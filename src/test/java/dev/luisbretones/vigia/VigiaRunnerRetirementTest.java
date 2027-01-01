package dev.luisbretones.vigia;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

/** Sin Telegram configurado, los avisos salen por el log. */
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerRetirementTest {

	private static final String YAML = """
			checks:
			  - name: web
			    type: http
			    target: http://127.0.0.1:9/
			    interval_seconds: 3600
			    failures_before_alert: 3
			""";

	@TempDir
	Path tempDir;

	private final List<VigiaRunner> runners = new ArrayList<>();
	private TestPostgres database;

	@BeforeEach
	void migrar() {
		database = TestPostgres.migratedDatabase();
	}

	@AfterEach
	void parar() {
		runners.forEach(VigiaRunner::destroy);
	}

	private void watch(String... jobIds) {
		JdbcWatchStore store = new JdbcWatchStore(database.app());
		for (String jobId : jobIds) {
			store.watchedSince(jobId, Instant.parse("2001-06-10T00:20:00Z"));
		}
	}

	private VigiaRunner runner(String yaml, DataSource app) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), yaml);
		VigiaRunner runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.owner()).load(), app);
		runners.add(runner);
		return runner;
	}

	private void start(DataSource app) throws IOException {
		runner(YAML, app).run(new DefaultApplicationArguments());
	}

	private static List<String> notices(CapturedOutput output) {
		return output.getAll().lines().filter(l -> l.contains("ALERTA") && l.contains("dejado de vigilar")).toList();
	}

	private List<Boolean> retired() {
		return new JdbcTemplate(database.owner()).queryForList("SELECT retired FROM job_watch ORDER BY job_id",
				Boolean.class);
	}

	private int unreported() {
		return new JdbcTemplate(database.owner()).queryForObject(
				"SELECT count(*) FROM job_watch WHERE unreported_retirement IS NOT NULL", Integer.class);
	}

	@Test
	void sinSeccionDeTrabajosLosRetiraTodosYAvisaUnaSolaVezEntreDosArranques(CapturedOutput output) throws IOException {
		watch("dump-documentos", "rsync-fotos");

		start(database.app());

		assertThat(retired()).containsExactly(true, true);
		await().atMost(Duration.ofSeconds(10)).until(() -> notices(output).size() == 1 && unreported() == 0);
		assertThat(notices(output).getFirst()).contains("dump-documentos", "rsync-fotos");
		runners.getFirst().destroy();

		start(database.app());

		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> notices(output).size() == 1);
		assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD, TestPostgres.OWNER_PASSWORD);
	}

	@Test
	void sinTrabajosGuardadosNoAvisa(CapturedOutput output) throws IOException {
		start(database.app());

		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
				.until(() -> notices(output).isEmpty() && !output.getAll().contains("fallo interno"));
	}

	@Test
	void conElYamlInvalidoNoTocaLaBaseNiRetiraANadie() throws IOException {
		watch("dump");
		AtomicInteger connections = new AtomicInteger();
		VigiaRunner runner = runner(YAML + "jobs: esto no es una lista\n", new DelegatingDataSource(database.app()) {
			@Override
			public Connection getConnection() throws SQLException {
				connections.incrementAndGet();
				return super.getConnection();
			}
		});

		assertThatThrownBy(() -> runner.run(new DefaultApplicationArguments())).isInstanceOf(RuntimeException.class);

		assertThat(connections).hasValue(0);
		assertThat(retired()).containsExactly(false);
	}

	@Test
	void arrancaElVigilanteDeTrabajosDespuesDeRetirarYLoParaAlDestruir() throws IOException {
		watch("dump");
		List<List<Boolean>> retiredAtStart = new ArrayList<>();

		try (MockedConstruction<JobScheduler> schedulers = mockConstruction(JobScheduler.class,
				(mock, context) -> doAnswer(call -> retiredAtStart.add(retired())).when(mock).start(any()))) {
			start(database.app());
			runners.getFirst().destroy();

			assertThat(schedulers.constructed()).hasSize(1);
			verify(schedulers.constructed().getFirst()).stop();
		}
		assertThat(retiredAtStart).containsExactly(List.of(true));
	}

	/** Tarda unos 10 s reales: es la espera de producción entre intentos. */
	@Test
	void siFallaLaRetiradaEsperaYReintentaEnVezDeTerminar(CapturedOutput output) throws IOException {
		watch("dump");
		AtomicBoolean failed = new AtomicBoolean();
		DataSource flaky = new DelegatingDataSource(database.app()) {
			@Override
			public Connection getConnection() throws SQLException {
				return failingFirstRetirement(super.getConnection(), failed);
			}
		};

		start(flaky);

		assertThat(failed).as("la retirada llegó a fallar").isTrue();
		assertThat(retired()).containsExactly(true);
		await().atMost(Duration.ofSeconds(10)).until(() -> notices(output).size() == 1);
	}

	private static Connection failingFirstRetirement(Connection real, AtomicBoolean failed) {
		return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
				(proxy, method, args) -> {
					if (method.getName().startsWith("prepare") && args[0] instanceof String sql
							&& sql.contains("UPDATE job_watch") && failed.compareAndSet(false, true)) {
						throw new SQLException("consulta fallida (simulado)", "57014");
					}
					try {
						return method.invoke(real, args);
					} catch (InvocationTargetException e) {
						throw e.getCause();
					}
				});
	}
}
