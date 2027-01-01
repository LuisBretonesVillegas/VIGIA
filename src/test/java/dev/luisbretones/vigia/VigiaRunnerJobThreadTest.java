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
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;

/** Un trabajo que no responde no puede quitar hilos a los checks. */
class VigiaRunnerJobThreadTest {

	@TempDir
	Path tempDir;

	@Test
	void losTrabajosVanEnUnSoloHiloDistintoDelDeLosChecksYDelDeLaSonda() throws Exception {
		AtomicReference<ScheduledExecutorService> checks = new AtomicReference<>();
		AtomicReference<ScheduledExecutorService> jobs = new AtomicReference<>();
		VigiaRunner runner = runner();
		ScheduledExecutorService probe = null;
		try (MockedConstruction<CheckScheduler> checkSchedulers = mockConstruction(CheckScheduler.class,
				(mock, context) -> checks.set((ScheduledExecutorService) context.arguments().get(2)));
				MockedConstruction<JobScheduler> jobSchedulers = mockConstruction(JobScheduler.class,
						(mock, context) -> jobs.set((ScheduledExecutorService) context.arguments().get(1)))) {
			runner.run(new DefaultApplicationArguments());
			ArgumentCaptor<ScheduledExecutorService> captor = ArgumentCaptor.forClass(ScheduledExecutorService.class);
			verify(checkSchedulers.constructed().getFirst()).watchDatabase(any(), captor.capture());
			probe = captor.getValue();

			assertThat(jobSchedulers.constructed()).hasSize(1);
			assertThat(jobs.get()).isNotSameAs(checks.get()).isNotSameAs(probe);
			assertThat(secondTaskStartsWithTheFirstBlocked(jobs.get())).as("más de un hilo").isFalse();
		} finally {
			runner.destroy();
			for (ScheduledExecutorService executor : new ScheduledExecutorService[]{checks.get(), jobs.get(), probe}) {
				if (executor != null) {
					executor.shutdownNow();
				}
			}
		}
	}

	private static boolean secondTaskStartsWithTheFirstBlocked(ScheduledExecutorService executor)
			throws InterruptedException {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch second = new CountDownLatch(1);
		executor.submit(() -> {
			release.await();
			return null;
		});
		executor.submit(second::countDown);
		boolean started = second.await(300, TimeUnit.MILLISECONDS);
		release.countDown();
		return started;
	}

	private VigiaRunner runner() throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:9/
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");
		TestPostgres database = TestPostgres.migratedDatabase();
		return new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
	}
}
