package dev.luisbretones.vigia;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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
	void migraComoOwnerYTrabajaComoApp() {
		TestPostgres database = TestPostgres.emptyDatabase();

		try (ConfigurableApplicationContext context = arrancar(database.environment())) {
			JdbcTemplate sql = new JdbcTemplate(context.getBean(DataSource.class));

			assertThat(sql.queryForObject("SELECT current_user", String.class)).isEqualTo(TestPostgres.APP);
			assertThat(sql.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'check_state'",
					String.class)).isEqualTo(TestPostgres.OWNER);
		}
	}

	@Test
	void reiniciarLaAplicacionNoRepiteLaCaidaYAvisaDeLaRecuperacion(CapturedOutput output) {
		TestPostgres database = TestPostgres.emptyDatabase();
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
		TestPostgres database = TestPostgres.emptyDatabase();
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
