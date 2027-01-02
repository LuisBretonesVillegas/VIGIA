package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * El informe semanal con Vigía entera: sale al arrancar si tocaba, y una vez.
 */
@ExtendWith(OutputCaptureExtension.class)
class VigiaRunnerReportTest {

	@TempDir
	Path tempDir;

	@Test
	void unInformeAtrasadoSaleAlArrancarYNoSeRepite(CapturedOutput output) throws IOException {
		TestPostgres database = TestPostgres.migratedDatabase();
		JdbcTemplate owner = new JdbcTemplate(database.owner());
		owner.update("UPDATE weekly_report SET last_slot = now() - interval '8 days'");
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");
		for (int i = 0; i < 2; i++) {
			VigiaRunner runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
					Flyway.configure().dataSource(database.app()).load(), database.app());
			try {
				runner.run(new DefaultApplicationArguments());
				await().atMost(Duration.ofSeconds(10)).until(() -> owner.queryForObject(
						"SELECT last_slot > now() - interval '7 days' FROM weekly_report", Boolean.class));
				await().pollDelay(Duration.ofMillis(500)).until(() -> true);
			} finally {
				runner.destroy();
			}
		}

		assertThat(output.getAll()).containsOnlyOnce("📋 Vigía").contains("Sin trabajos declarados");
	}
}
