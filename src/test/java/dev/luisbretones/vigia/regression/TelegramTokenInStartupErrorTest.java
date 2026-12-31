package dev.luisbretones.vigia.regression;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.VigiaApplication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Un token mal copiado impide arrancar. El error debe decir qué variable está
 * mal sin enseñar el token: quien lo lea en el log controlaría el bot.
 */
@ExtendWith(OutputCaptureExtension.class)
class TelegramTokenInStartupErrorTest {

	private static final String SECRET = "AAtoken-secreto";

	@Timeout(20)
	@ParameterizedTest
	@ValueSource(strings = {"123456:" + SECRET + " x", "123456:" + SECRET + "${abc}", "123456:" + SECRET + "/../x"})
	void unTokenMalFormadoNoSaleEnElErrorNiEnElLog(String token, CapturedOutput output) {
		// debe fallar antes de esperar a la base, que aquí no existe
		Throwable error = catchThrowable(() -> new SpringApplicationBuilder(VigiaApplication.class).run(
				"--vigia.config=src/test/resources/checks-test.yml", "--VIGIA_TG_TOKEN=" + token, "--VIGIA_TG_CHAT=42",
				"--VIGIA_DB_URL=jdbc:postgresql://localhost:1/vigia"));

		assertThat(error).hasStackTraceContaining("VIGIA_TG_TOKEN");
		assertThat(output.getAll()).contains("VIGIA_TG_TOKEN").doesNotContain(SECRET);
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			assertThat(cause.toString()).doesNotContain(SECRET);
		}
	}
}
