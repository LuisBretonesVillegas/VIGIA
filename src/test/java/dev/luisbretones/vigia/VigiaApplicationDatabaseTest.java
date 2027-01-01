package dev.luisbretones.vigia;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.persistence.DatabaseErrors;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** La aplicación entera contra PostgreSQL embebido con los dos roles. */
@ExtendWith(OutputCaptureExtension.class)
class VigiaApplicationDatabaseTest {

	@TempDir
	Path tempDir;

	private HttpServer web;
	private volatile int webStatus = 200;
	private Path config;

	@BeforeEach
	void prepararServicioVigilado() throws IOException {
		web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		web.createContext("/", exchange -> {
			exchange.sendResponseHeaders(webStatus, -1);
			exchange.close();
		});
		web.start();
		// intervalo enorme: un solo check por arranque
		config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:%d/
				    interval_seconds: 3600
				    failures_before_alert: 1
				""".formatted(web.getAddress().getPort()));
	}

	@AfterEach
	void pararServicioVigilado() {
		web.stop(0);
	}

	private ConfigurableApplicationContext arrancar(Map<String, String> environment) {
		List<String> args = new ArrayList<>(
				List.of("--vigia.config=" + config, "--VIGIA_TG_TOKEN=", "--VIGIA_TG_CHAT="));
		environment.forEach((name, value) -> args.add("--" + name + "=" + value));
		return new SpringApplicationBuilder(VigiaApplication.class).run(args.toArray(String[]::new));
	}

	private static long lines(CapturedOutput output, String... fragments) {
		return output.getAll().lines().filter(line -> List.of(fragments).stream().allMatch(line::contains)).count();
	}

	@Test
	void trabajaComoAppTambienConFlyway() {
		TestPostgres database = TestPostgres.migratedDatabase();

		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			JdbcTemplate sql = new JdbcTemplate(context.getBean(DataSource.class));
			JdbcTemplate flyway = new JdbcTemplate(context.getBean(Flyway.class).getConfiguration().getDataSource());

			assertThat(sql.queryForObject("SELECT current_user", String.class)).isEqualTo(TestPostgres.APP);
			assertThat(flyway.queryForObject("SELECT current_user", String.class)).isEqualTo(TestPostgres.APP);
		}
	}

	/** Tarda unos 5 s reales: es el límite de producción. */
	@Test
	void conElHistorialBloqueadoLaValidacionSeCortaALosCincoSegundos() throws SQLException {
		TestPostgres database = TestPostgres.migratedDatabase();

		try (ConfigurableApplicationContext context = arrancar(database.environment());
				Connection lock = database.owner().getConnection();
				Statement sql = lock.createStatement()) {
			Flyway flyway = context.getBean(Flyway.class);
			lock.setAutoCommit(false);
			sql.execute("LOCK TABLE flyway_schema_history IN ACCESS EXCLUSIVE MODE");

			Throwable failure = assertTimeoutPreemptively(Duration.ofSeconds(25),
					() -> catchThrowable(flyway::validate));

			// 57014: la consulta la corta PostgreSQL, no el socket a los 10 s
			assertThat(failure).isNotNull();
			assertThat(DatabaseErrors.describe(failure)).contains("SQLState 57014");
			lock.rollback();
		}
	}

	/** Tarda unos 10 s reales: es el reintento de producción. */
	@Test
	void conLaBaseVaciaEsperaNoMigraYSigueSolaCuandoSeMigra(CapturedOutput output) throws Exception {
		TestPostgres database = TestPostgres.emptyDatabase();
		ExecutorService starter = Executors.newSingleThreadExecutor();
		try {
			Future<ConfigurableApplicationContext> start = starter.submit(() -> arrancar(database.environment()));

			await().atMost(Duration.ofSeconds(20))
					.until(() -> lines(output, "systemctl start vigia-migrate") >= 1 || start.isDone());
			if (start.isDone()) {
				start.get().close();
			}
			assertThat(start.isDone()).as("sigue esperando a que migren la base").isFalse();
			assertThat(database.hasTable("flyway_schema_history")).isFalse();
			assertThat(database.hasTable("check_state")).isFalse();

			database.migrate();

			await().atMost(Duration.ofSeconds(30)).until(start::isDone);
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> OK") == 1);
			start.get().close();
		} finally {
			starter.shutdownNow();
		}
	}

	@Test
	void conLaBaseMasNuevaArranca(CapturedOutput output) {
		TestPostgres database = TestPostgres.migratedDatabase();
		new JdbcTemplate(database.owner()).update("INSERT INTO flyway_schema_history (installed_rank, version,"
				+ " description, type, script, checksum, installed_by, execution_time, success)"
				+ " VALUES (99, '99', 'futura', 'SQL', 'V99__futura.sql', 1, 'vigia_owner', 1, true)");

		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> OK") == 1);
		}
	}

	/** El puerto no escucha: solo termina si falla antes de esperar a la base. */
	@ParameterizedTest
	@ValueSource(strings = {"clave-olvidada-de-migracion", "clave-olvidada-${no-existe}-de-migracion"})
	void conLaClaveDeMigracionEnElEntornoNoArrancaNiLaEnsena(String password, CapturedOutput output)
			throws IOException {
		Map<String, String> environment = new HashMap<>(TestPostgres.environment(urlSinServidor()));
		environment.put("VIGIA_DB_MIGRATION_PASSWORD", password);

		Throwable error = assertTimeoutPreemptively(Duration.ofSeconds(8),
				() -> catchThrowable(() -> arrancar(environment).close()));

		assertThat(error).isInstanceOf(IllegalStateException.class).hasMessageContaining("VIGIA_DB_MIGRATION_PASSWORD")
				.hasMessageContaining("/etc/vigia/env").hasMessageContaining("/etc/vigia/migrate.env");
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			assertThat(cause.toString()).doesNotContain("clave-olvidada");
		}
		assertThat(output.getAll()).doesNotContain("clave-olvidada");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "   "})
	void conLaClaveDeMigracionEnBlancoArranca(String password, CapturedOutput output) {
		Map<String, String> environment = new HashMap<>(TestPostgres.migratedDatabase().environment());
		environment.put("VIGIA_DB_MIGRATION_PASSWORD", password);

		try (ConfigurableApplicationContext context = arrancar(environment)) {
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> OK") == 1);
		}
	}

	private static String urlSinServidor() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return "jdbc:postgresql://127.0.0.1:" + socket.getLocalPort() + "/vigia?sslmode=disable";
		}
	}

	@Test
	void reiniciarLaAplicacionNoRepiteLaCaidaYAvisaDeLaRecuperacion(CapturedOutput output) {
		TestPostgres database = TestPostgres.migratedDatabase();
		SavedState down = new SavedState(ServiceStatus.DOWN, null);

		webStatus = 500;
		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			await().atMost(Duration.ofSeconds(10)).until(() -> down.equals(database.row("web")));
		}
		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> FALLO") == 2);
		}
		webStatus = 200;
		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			await().atMost(Duration.ofSeconds(10))
					.until(() -> new SavedState(ServiceStatus.UP, null).equals(database.row("web")));
		}

		assertThat(lines(output, "ALERTA", "DOWN")).isEqualTo(1);
		assertThat(lines(output, "ALERTA", "recuperado")).isEqualTo(1);
		assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD)
				.doesNotContain(TestPostgres.OWNER_PASSWORD);
	}

	@Test
	void unCheckRetiradoNoRompeElArranqueNiAvisa(CapturedOutput output) {
		TestPostgres database = TestPostgres.migratedDatabase();
		new JdbcTemplate(database.owner())
				.update("INSERT INTO check_state (check_name, status, pending_alert, updated_at)"
						+ " VALUES ('retirado', 'DOWN', 'aviso-viejo', now())");

		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> OK") == 1);
		}

		assertThat(database.row("retirado")).isEqualTo(new SavedState(ServiceStatus.UP, null));
		assertThat(output.getAll()).doesNotContain("aviso-viejo");
	}

	/** Tarda unos 10 s reales: es la espera de producción, sin reloj falso. */
	@Test
	void sinBaseAlArrancarNoTerminaYSigueCuandoVuelve(CapturedOutput output) throws Exception {
		TestPostgres database = TestPostgres.migratedDatabase();
		ExecutorService starter = Executors.newSingleThreadExecutor();
		try (DatabaseDoor door = new DatabaseDoor(database.port())) {
			String url = database.url().replace(":" + database.port() + "/", ":" + door.port() + "/");
			Future<ConfigurableApplicationContext> start = starter
					.submit(() -> arrancar(TestPostgres.environment(url)));

			await().atMost(Duration.ofSeconds(20)).until(() -> door.rejected.get() >= 1 || start.isDone());
			if (start.isDone()) {
				start.get(); // si la aplicación ha terminado, enseña por qué
			}
			assertThat(start.isDone()).as("sigue esperando a la base").isFalse();
			door.open = true;

			await().atMost(Duration.ofSeconds(60)).until(start::isDone);
			// cerrar con el check a medias ensuciaría la salida del test siguiente
			await().atMost(Duration.ofSeconds(10)).until(() -> lines(output, "check 'web' -> OK") == 1);
			start.get().close();
			assertThat(database.hasTable("check_state")).isTrue();
			assertThat(output.getAll()).doesNotContain(TestPostgres.APP_PASSWORD)
					.doesNotContain(TestPostgres.OWNER_PASSWORD);
		} finally {
			starter.shutdownNow();
		}
	}

	/** Puerto que corta las conexiones hasta que se abre; luego lleva a la base. */
	private static final class DatabaseDoor implements AutoCloseable {
		final AtomicInteger rejected = new AtomicInteger();
		volatile boolean open;
		private final int target;
		private final ServerSocket server;
		private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

		DatabaseDoor(int target) throws IOException {
			this.target = target;
			this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
			threads.submit(this::acceptConnections);
		}

		int port() {
			return server.getLocalPort();
		}

		private void acceptConnections() {
			while (!server.isClosed()) {
				try {
					Socket client = server.accept();
					if (open) {
						Socket postgres = new Socket("127.0.0.1", target);
						threads.submit(() -> copy(client, postgres));
						threads.submit(() -> copy(postgres, client));
					} else {
						client.close();
						rejected.incrementAndGet();
					}
				} catch (IOException e) {
					if (!server.isClosed()) {
						throw new UncheckedIOException(e);
					}
				}
			}
		}

		private static void copy(Socket from, Socket to) {
			try (from; to) {
				from.getInputStream().transferTo(to.getOutputStream());
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}

		@Override
		public void close() throws IOException {
			server.close();
			threads.shutdownNow();
		}
	}
}
