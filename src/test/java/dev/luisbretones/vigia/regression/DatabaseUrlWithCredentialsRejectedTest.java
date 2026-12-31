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
 * Una URL con usuario:contraseña@servidor no conecta nunca: Vigía debe terminar
 * diciendo qué variable está mal, no quedarse esperando a la base.
 */
@ExtendWith(OutputCaptureExtension.class)
class DatabaseUrlWithCredentialsRejectedTest {

	private static final String SECRET = "contrasena-en-la-url";

	@Timeout(20)
	@ParameterizedTest
	@ValueSource(strings = {"vigia_app:" + SECRET + "@", "vigia_app:" + SECRET + "?resto@"})
	void unaUrlConUsuarioYContrasenaImpideArrancarSinEnsenarla(String credentials, CapturedOutput output) {
		Throwable error = catchThrowable(() -> new SpringApplicationBuilder(VigiaApplication.class).run(
				"--vigia.config=src/test/resources/checks-test.yml", "--VIGIA_TG_TOKEN=", "--VIGIA_TG_CHAT=",
				"--VIGIA_DB_URL=jdbc:postgresql://" + credentials + "localhost:1/vigia"));

		assertThat(error).hasStackTraceContaining("VIGIA_DB_URL no puede llevar usuario ni contraseña");
		assertThat(output.getAll()).contains("VIGIA_DB_URL no puede llevar usuario ni contraseña")
				.doesNotContain(SECRET);
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			assertThat(cause.toString()).doesNotContain(SECRET);
		}
	}
}
