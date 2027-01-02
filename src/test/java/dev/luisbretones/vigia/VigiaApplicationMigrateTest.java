package dev.luisbretones.vigia;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * --vigia.migrate lanzado como en producción: otra JVM, porque termina el
 * proceso y hay que ver todo lo que escribe, incluidos Flyway y el driver.
 */
class VigiaApplicationMigrateTest {

	private static final String SECRET = "clave-secreta-de-migracion";
	private static final String URL_SECRET = "clave-metida-en-la-url";
	private static final String TOKEN = "token-de-telegram-de-prueba";

	@TempDir
	Path tempDir;

	private record Result(int code, String out, String err) {
		String all() {
			return out + err;
		}
	}

	private Result lanzar(String url, String... args) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>(
				List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
						System.getProperty("java.class.path"), VigiaApplication.class.getName()));
		command.addAll(List.of(args));
		Path out = tempDir.resolve("stdout.txt");
		Path err = tempDir.resolve("stderr.txt");
		ProcessBuilder vigia = new ProcessBuilder(command).directory(tempDir.toFile()).redirectOutput(out.toFile())
				.redirectError(err.toFile());
		Map<String, String> environment = vigia.environment();
		environment.keySet().removeIf(name -> name.startsWith("VIGIA_") || name.startsWith("SPRING_"));
		environment.putAll(TestPostgres.environment(url));
		environment.put("VIGIA_DB_MIGRATION_PASSWORD", SECRET);

		Process process = vigia.start();
		try {
			assertThat(process.waitFor(40, TimeUnit.SECONDS))
					.as("el proceso debía terminar solo; salida: %s", Files.readString(out)).isTrue();
		} finally {
			process.destroyForcibly();
			process.waitFor(10, TimeUnit.SECONDS);
		}
		return new Result(process.exitValue(), Files.readString(out), Files.readString(err));
	}

	@Test
	void migraSinLeerElYamlNiArrancarSpringYTerminaConCero() throws Exception {
		TestPostgres database = TestPostgres.emptyDatabase();

		Result result = lanzar(database.url(), "--vigia.config=" + tempDir.resolve("no-existe.yml"), "--vigia.migrate");

		assertThat(result.code()).as(result.all()).isZero();
		assertThat(result.out().lines()).contains("Base migrada: 10 migraciones aplicadas");
		assertThat(result.all()).doesNotContain(SECRET, database.url(), "jdbc:", "Spring Boot", "Vigía en marcha");
		assertThat(database.hasTable("job_watch")).isTrue();
	}

	@Test
	void conLaBaseSinResponderTerminaMalSinSecretos() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			port = socket.getLocalPort();
		}
		String url = "jdbc:postgresql://127.0.0.1:" + port + "/vigia?password=" + URL_SECRET;

		Result result = lanzar(url, "--vigia.migrate");

		assertThat(result.err()).contains("No se pudo migrar: ");
		assertThat(result.code()).isNotZero();
		assertThat(result.all()).doesNotContain(SECRET, URL_SECRET, url, "jdbc:");
	}

	@Test
	void conUsuarioYClaveEnLaUrlTerminaMalSinEscribirlos() throws Exception {
		TestPostgres database = TestPostgres.emptyDatabase();
		String url = "jdbc:postgresql://vigia_owner:" + URL_SECRET + "@127.0.0.1:" + database.port() + "/vigia";

		Result result = lanzar(url, "--vigia.migrate");

		assertThat(result.err()).contains("No se pudo migrar: ");
		assertThat(result.code()).isNotZero();
		assertThat(result.all()).doesNotContain(SECRET, URL_SECRET, "vigia_owner:", url, "jdbc:");
		assertThat(database.hasTable("flyway_schema_history")).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = {"--vigia.migrate=true", "--vigia.migrate=false", "--vigia.migrated"})
	void unArgumentoParecidoTerminaMalSinVigilarNiMigrar(String argument) throws Exception {
		TestPostgres database = TestPostgres.emptyDatabase();
		// YAML bueno: sin el rechazo, Vigía arrancaría a vigilar
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:1/
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");

		Result result = lanzar(database.url(), "--vigia.config=" + config, argument);

		assertThat(result.code()).as(result.all()).isNotZero();
		assertThat(result.all()).contains("--vigia.migrate").doesNotContain(SECRET, "Vigía en marcha");
		assertThat(database.hasTable("flyway_schema_history")).isFalse();
	}
}
