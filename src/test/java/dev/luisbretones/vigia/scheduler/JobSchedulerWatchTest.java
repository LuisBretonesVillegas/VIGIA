package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class JobSchedulerWatchTest extends JobRoundFixture {

	private final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);

	private Runnable scheduled() {
		ArgumentCaptor<Runnable> command = ArgumentCaptor.forClass(Runnable.class);
		ArgumentCaptor<Long> delay = ArgumentCaptor.forClass(Long.class);
		ArgumentCaptor<TimeUnit> unit = ArgumentCaptor.forClass(TimeUnit.class);
		verify(executor).scheduleWithFixedDelay(command.capture(), eq(0L), delay.capture(), unit.capture());
		verifyNoMoreInteractions(executor);
		assertThat(unit.getValue().toSeconds(delay.getValue())).isEqualTo(60);
		return command.getValue();
	}

	@Test
	void variosTrabajosSeProgramanEnUnaSolaPasadaYaYCadaSesentaSegundos() {
		new JobScheduler(notifier, executor).watch(List.of(job("a"), job("b"), job("c")), check(), states, Map.of());

		Runnable round = scheduled();
		assertThat(round).isInstanceOf(JobRound.class);
		round.run();
		assertThat(readCount).containsOnlyKeys("a", "b", "c");
	}

	@Test
	void sinTrabajosNoProgramaNada() {
		new JobScheduler(notifier, executor).watch(List.of(), check(), states, Map.of());

		verifyNoInteractions(executor);
	}

	@Test
	void laPasadaUsaElTiempoMonotonoQueSeLeDa() {
		reads.put("a", () -> {
			throw new DataAccessResourceFailureException("base caída");
		});
		new JobScheduler(notifier, executor, nanos::get).watch(List.of(job("a")), check(), states, Map.of());
		Runnable round = scheduled();

		round.run();
		elapse(Duration.ofMinutes(16));
		round.run();

		assertThat(notifier.delivered).singleElement().asString().contains("sin poder comprobar");
	}

	@Test
	void unEstadoGuardadoCaidoNoRepiteElRojoYUnoSinEstadoEmpiezaEnPie() {
		overdue.put("caido", true);
		overdue.put("nuevo", true);
		AcceleratedExecutor real = new AcceleratedExecutor();
		try {
			new JobScheduler(notifier, real).watch(List.of(job("caido"), job("nuevo")), check(), states,
					Map.of("caido", new JobState(ServiceStatus.DOWN, null, null)));

			await().atMost(Duration.ofSeconds(5)).until(() -> readCount.getOrDefault("nuevo", 0) >= 3);

			assertThat(notifier.attempts).singleElement().asString().startsWith("🔴 nuevo");
		} finally {
			real.shutdownNow();
		}
	}

	/** Con la hora del sistema, un salto del reloj daría un aviso falso. */
	@Test
	void enProduccionElTiempoEsElMonotono() {
		LongSupplier time = (LongSupplier) ReflectionTestUtils.getField(new JobScheduler(notifier, executor),
				"nanoTime");
		long before = System.nanoTime();

		long read = time.getAsLong();

		assertThat(read - before).isBetween(0L, TimeUnit.SECONDS.toNanos(10));
	}
}
