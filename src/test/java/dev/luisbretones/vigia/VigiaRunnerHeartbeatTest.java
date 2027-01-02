package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.HeartbeatTask;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/** El latido está apagado si no se configura, y su dirección es un secreto. */
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerHeartbeatTest {

	private static final String SECRET = "1b2c3d4e-secreto";

	@TempDir
	Path tempDir;

	private VigiaRunner runner(MockEnvironment environment) throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");
		TestPostgres database = TestPostgres.migratedDatabase();
		return new VigiaRunner(environment.withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
	}

	@Test
	void conDireccionLateEnSuPropioHiloSinEnsenarla(CapturedOutput output) throws IOException {
		// la tarea es falsa: nada sale del equipo
		VigiaRunner runner = runner(
				new MockEnvironment().withProperty("VIGIA_HEARTBEAT_URL", "https://latidos.invalid/" + SECRET));
		try (MockedConstruction<HeartbeatTask> tasks = mockConstruction(HeartbeatTask.class)) {
			runner.run(new DefaultApplicationArguments());

			assertThat(tasks.constructed()).hasSize(1);
			verify(tasks.constructed().getFirst(), timeout(5000)).run();
		} finally {
			runner.destroy();
		}
		assertThat(output.getAll()).doesNotContain(SECRET);
	}

	@Test
	void sinDireccionNoHayLatido() throws IOException {
		VigiaRunner runner = runner(new MockEnvironment().withProperty("VIGIA_HEARTBEAT_URL", ""));
		try (MockedConstruction<HeartbeatTask> tasks = mockConstruction(HeartbeatTask.class)) {
			runner.run(new DefaultApplicationArguments());

			assertThat(tasks.constructed()).isEmpty();
		} finally {
			runner.destroy();
		}
	}

	@Timeout(20)
	@ParameterizedTest
	@ValueSource(strings = {"http://latidos.invalid/" + SECRET, "https://latidos.invalid/" + SECRET + " x",
			"https://latidos.invalid/" + SECRET + "${abc}"})
	void unaDireccionMalaImpideArrancarSinEsperarALaBaseNiEnsenarla(String url, CapturedOutput output) {
		Throwable error = catchThrowable(() -> new SpringApplicationBuilder(VigiaApplication.class).run(
				"--vigia.config=src/test/resources/checks-test.yml", "--VIGIA_HEARTBEAT_URL=" + url,
				"--VIGIA_DB_URL=jdbc:postgresql://localhost:1/vigia"));

		assertThat(error).hasStackTraceContaining("VIGIA_HEARTBEAT_URL");
		assertThat(output.getAll()).contains("VIGIA_HEARTBEAT_URL").doesNotContain(SECRET);
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			assertThat(cause.toString()).doesNotContain(SECRET);
		}
	}
}
