package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

/**
 * Cada hilo que usa la base necesita su conexión: si no, uno colgado deja a
 * otro esperando por ella.
 */
class DatabasePoolSizeTest {

	@TempDir
	Path tempDir;

	@Test
	void elPoolRealTieneUnaConexionPorCadaHiloQueUsaLaBase() throws IOException {
		// más la API, que guarda de uno en uno
		int threads = threadsUsingTheDatabase() + 1;
		assertThat(threads).as("hilos encontrados").isGreaterThanOrEqualTo(3);

		new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
				.withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
				.run(context -> assertThat(context.getBean(HikariDataSource.class).getMaximumPoolSize())
						.as("conexiones para %d hilos", threads).isGreaterThanOrEqualTo(threads));
	}

	/** Arranca como en producción y cuenta los hilos de los cuatro executors. */
	private int threadsUsingTheDatabase() throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:9/
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");
		TestPostgres database = TestPostgres.migratedDatabase();
		VigiaRunner runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
		ScheduledExecutorService[] executors = new ScheduledExecutorService[4];

		try (MockedConstruction<CheckScheduler> schedulers = mockConstruction(CheckScheduler.class,
				(mock, context) -> executors[0] = (ScheduledExecutorService) context.arguments().get(2));
				MockedConstruction<JobScheduler> jobs = mockConstruction(JobScheduler.class,
						(mock, context) -> executors[2] = (ScheduledExecutorService) context.arguments().get(1))) {
			try {
				runner.run(new DefaultApplicationArguments());
				ArgumentCaptor<ScheduledExecutorService> captor = ArgumentCaptor
						.forClass(ScheduledExecutorService.class);
				verify(schedulers.constructed().getFirst()).watchDatabase(any(), captor.capture());
				executors[1] = captor.getValue();
				assertThat(jobs.constructed()).as("vigilante de trabajos").hasSize(1);
				verify(jobs.constructed().getFirst()).report(any(), any(), captor.capture());
				executors[3] = captor.getValue();
				return threads(executors[0]) + threads(executors[1]) + threads(executors[2]) + threads(executors[3]);
			} finally {
				runner.destroy();
				for (ScheduledExecutorService executor : executors) {
					if (executor != null) {
						executor.shutdownNow();
					}
				}
			}
		}
	}

	/** Cuántas tareas puede tener a la vez a medias. */
	private static int threads(ScheduledExecutorService executor) {
		AtomicInteger running = new AtomicInteger();
		CountDownLatch release = new CountDownLatch(1);
		for (int i = 0; i < 20; i++) {
			executor.submit(() -> {
				running.incrementAndGet();
				release.await();
				return null;
			});
		}
		await().pollDelay(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).until(() -> running.get() >= 1);
		int together = running.get();
		release.countDown();
		return together;
	}
}
