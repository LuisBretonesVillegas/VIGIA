package dev.luisbretones.vigia.regression;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.VigiaApplication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * El driver de PostgreSQL escribe en el log la URL entera cuando no la
 * entiende, aunque no lleve ninguna "@".
 */
@ExtendWith(OutputCaptureExtension.class)
class PasswordInUrlRejectedByDriverTest {

	private static final String SECRET = "contrasena-en-la-url";

	@Test
	void unaBarraDeMasConLaContrasenaEnLosParametrosNoLaEscribeEnElLog(CapturedOutput output) throws Exception {
		ExecutorService starter = Executors.newSingleThreadExecutor();
		try {
			Future<?> start = starter.submit(() -> new SpringApplicationBuilder(VigiaApplication.class).run(
					"--vigia.config=src/test/resources/checks-test.yml", "--VIGIA_TG_TOKEN=", "--VIGIA_TG_CHAT=",
					"--VIGIA_DB_URL=jdbc:postgresql://localhost:1/vigia/?password=" + SECRET));

			await().atMost(Duration.ofSeconds(20))
					.until(() -> start.isDone() || output.getAll().contains("base de datos no disponible"));
		} finally {
			starter.shutdownNow();
			starter.awaitTermination(5, TimeUnit.SECONDS);
		}

		assertThat(output.getAll()).doesNotContain(SECRET);
	}
}
