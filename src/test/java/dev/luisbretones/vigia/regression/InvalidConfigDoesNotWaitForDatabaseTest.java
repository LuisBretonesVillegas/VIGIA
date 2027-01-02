package dev.luisbretones.vigia.regression;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;

import dev.luisbretones.vigia.VigiaApplication;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

/**
 * Un error de configuración no se arregla esperando a la base: Vigía debe
 * terminar y decirlo, no quedarse reintentando para siempre.
 */
@ExtendWith(OutputCaptureExtension.class)
class InvalidConfigDoesNotWaitForDatabaseTest {

	@TempDir
	Path tempDir;

	@Test
	void unNombreQuePostgresNoAdmiteNoDejaAVigiaEsperandoParaSiempre(CapturedOutput output) throws Exception {
		Path config = config("\"we\\0b\"", "http://127.0.0.1:1/");

		assertTerminaConError(config, TestPostgres.emptyDatabase().environment(), output);
	}

	@Test
	void unTargetInvalidoSeDescubreSinEsperarALaBase(CapturedOutput output) throws Exception {
		int freePort;
		try (ServerSocket socket = new ServerSocket(0)) {
			freePort = socket.getLocalPort();
		}
		Path config = config("web", "ftp://nas/");

		assertTerminaConError(config, TestPostgres.environment("jdbc:postgresql://127.0.0.1:" + freePort + "/vigia"),
				output);
	}

	private Path config(String name, String target) throws IOException {
		return Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: %s
				    type: http
				    target: %s
				    interval_seconds: 3600
				    failures_before_alert: 3
				""".formatted(name, target));
	}

	private static boolean waits(CapturedOutput output) {
		return output.getAll().contains("nuevo intento en");
	}

	private static void assertTerminaConError(Path config, Map<String, String> environment, CapturedOutput output)
			throws Exception {
		List<String> args = new ArrayList<>(
				List.of("--vigia.config=" + config, "--VIGIA_TG_TOKEN=", "--VIGIA_TG_CHAT="));
		environment.forEach((name, value) -> args.add("--" + name + "=" + value));
		ExecutorService starter = Executors.newSingleThreadExecutor();
		try {
			Future<ConfigurableApplicationContext> start = starter.submit(
					() -> new SpringApplicationBuilder(VigiaApplication.class).run(args.toArray(String[]::new)));
			// arrancar Spring no tiene tiempo máximo fiable; lo que delata el fallo es que
			// Vigía anuncie un nuevo intento, tarde lo que tarde
			await().atMost(Duration.ofMinutes(2)).until(() -> start.isDone() || waits(output));
			assertThat(waits(output)).as("Vigía se ha puesto a esperar a la base").isFalse();
			Throwable error = catchThrowable(() -> start.get().close());

			assertThat(error).as("y ha terminado con error").isNotNull();
		} finally {
			starter.shutdownNow();
			starter.awaitTermination(5, TimeUnit.SECONDS);
		}
	}
}
