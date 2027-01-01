package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import dev.luisbretones.vigia.job.Retirement;
import dev.luisbretones.vigia.job.RetirementStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class JobSchedulerTest {

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final AtomicInteger reads = new AtomicInteger();
	private volatile boolean marked;

	private final RetirementStore store = new RetirementStore() {
		@Override
		public List<Retirement> unreported() {
			reads.incrementAndGet();
			return marked ? List.of() : List.of(new Retirement("dump", Instant.EPOCH, false));
		}

		@Override
		public void markReported(List<Retirement> reported) {
			marked = true;
		}
	};

	@Test
	void programaLaPasadaYaYCadaSesentaSegundosDesdeQueAcabaLaAnterior() {
		ScheduledExecutorService executor = mock(ScheduledExecutorService.class);

		new JobScheduler(notifier, executor).start(store);

		ArgumentCaptor<Long> delay = ArgumentCaptor.forClass(Long.class);
		ArgumentCaptor<TimeUnit> unit = ArgumentCaptor.forClass(TimeUnit.class);
		verify(executor).scheduleWithFixedDelay(any(), eq(0L), delay.capture(), unit.capture());
		assertThat(unit.getValue().toSeconds(delay.getValue())).isEqualTo(60);
	}

	@Test
	void repiteLasPasadasYAlPararCierraElExecutor() {
		AcceleratedExecutor executor = new AcceleratedExecutor();
		JobScheduler scheduler = new JobScheduler(notifier, executor);
		try {
			scheduler.start(store);
			await().atMost(Duration.ofSeconds(5)).until(() -> reads.get() >= 3);

			scheduler.stop();

			assertThat(executor.isShutdown()).isTrue();
			assertThat(notifier.delivered).singleElement().asString().contains("dejado de vigilar", "dump");
		} finally {
			executor.shutdownNow();
		}
	}
}
