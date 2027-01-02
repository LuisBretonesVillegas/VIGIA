package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockConstruction;

/** Con Telegram colgado, los que avisan no dejan sin hilo a los demás. */
class VigiaRunnerCheckThreadsTest {

	private static final int CHECKS = 5;

	@TempDir
	Path tempDir;

	@Test
	void cadaCheckTieneSuHilo() throws Exception {
		AtomicReference<ScheduledExecutorService> checks = new AtomicReference<>();
		VigiaRunner runner = runner();
		CountDownLatch release = new CountDownLatch(1);
		try (MockedConstruction<CheckScheduler> schedulers = mockConstruction(CheckScheduler.class,
				(mock, context) -> checks.set((ScheduledExecutorService) context.arguments().get(2)))) {
			runner.run(new DefaultApplicationArguments());
			assertThat(schedulers.constructed()).hasSize(1);

			CountDownLatch together = new CountDownLatch(CHECKS);
			for (int i = 0; i < CHECKS; i++) {
				checks.get().submit(() -> {
					together.countDown();
					release.await();
					return null;
				});
			}

			assertThat(together.await(5, TimeUnit.SECONDS)).as("todos en marcha a la vez").isTrue();
		} finally {
			release.countDown();
			runner.destroy();
			if (checks.get() != null) {
				checks.get().shutdownNow();
			}
		}
	}

	private VigiaRunner runner() throws IOException {
		StringBuilder yaml = new StringBuilder("checks:\n");
		for (int i = 0; i < CHECKS; i++) {
			yaml.append("""
					  - name: web%d
					    type: http
					    target: http://127.0.0.1:9/
					    interval_seconds: 3600
					    failures_before_alert: 3
					""".formatted(i));
		}
		Path config = Files.writeString(tempDir.resolve("checks.yml"), yaml);
		TestPostgres database = TestPostgres.migratedDatabase();
		return new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
	}
}
