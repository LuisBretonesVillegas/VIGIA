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
 * Variante de PasswordInMalformedUrlTest: un "?" dentro de la contraseña deja
 * la "@" en lo que parecen los parámetros de la URL.
 */
@ExtendWith(OutputCaptureExtension.class)
class PasswordWithQuestionMarkInUrlTest {

	private static final String SECRET = "contrasena-en-la-url";

	@Test
	void unaContrasenaConInterrogacionEnLaUrlTampocoSaleEnElLog(CapturedOutput output) throws Exception {
		ExecutorService starter = Executors.newSingleThreadExecutor();
		try {
			Future<?> start = starter.submit(() -> new SpringApplicationBuilder(VigiaApplication.class).run(
					"--vigia.config=src/test/resources/checks-test.yml", "--VIGIA_TG_TOKEN=", "--VIGIA_TG_CHAT=",
					"--VIGIA_DB_URL=jdbc:postgresql://vigia_app:" + SECRET + "?resto@localhost/vigia"));

			await().atMost(Duration.ofSeconds(20))
					.until(() -> start.isDone() || output.getAll().contains("base de datos no disponible"));
		} finally {
			starter.shutdownNow();
			starter.awaitTermination(5, TimeUnit.SECONDS);
		}

		assertThat(output.getAll()).doesNotContain(SECRET);
	}
}
