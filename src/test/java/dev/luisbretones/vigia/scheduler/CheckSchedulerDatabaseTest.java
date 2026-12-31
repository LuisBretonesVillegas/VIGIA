package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static dev.luisbretones.vigia.scheduler.DatabaseTaskTest.CAIDA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class CheckSchedulerDatabaseTest {

	private static final Duration MAX_WAIT = Duration.ofSeconds(5);
	private static final CheckDefinition WEB = new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 1, 1);

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final InMemoryStateStore store = new InMemoryStateStore();
	private volatile boolean serviceUp = true;

	private CheckScheduler scheduler(AlertNotifier target, ScheduledExecutorService executor) {
		return new CheckScheduler(target, store, executor,
				definition -> () -> serviceUp ? CheckResult.ok(1, "ok") : CheckResult.failure(1, "HTTP 500"));
	}

	private long serviceAlerts(String fragment) {
		return notifier.delivered.stream().filter(text -> text.contains("web") && text.contains(fragment)).count();
	}

	private void serviceFallsAndRecovers() {
		serviceUp = false;
		await().atMost(MAX_WAIT).until(() -> serviceAlerts("DOWN") == 1);
		serviceUp = true;
		await().atMost(MAX_WAIT).until(() -> serviceAlerts("recuperado") == 1);
	}

	@Test
	void programaLaBaseCadaTreintaSegundosDesdeQueAcabaLaPasada() {
		ScheduledExecutorService checks = mock(ScheduledExecutorService.class);
		ScheduledExecutorService database = mock(ScheduledExecutorService.class);
		CheckScheduler scheduler = scheduler(notifier, checks);
		scheduler.start(List.of(WEB), Map.of());

		scheduler.watchDatabase(() -> {
		}, database);

		ArgumentCaptor<Long> delay = ArgumentCaptor.forClass(Long.class);
		ArgumentCaptor<TimeUnit> unit = ArgumentCaptor.forClass(TimeUnit.class);
		verify(database).scheduleWithFixedDelay(any(DatabaseTask.class), anyLong(), delay.capture(), unit.capture());
		assertThat(unit.getValue().toMillis(delay.getValue())).isEqualTo(30_000);
		verify(database, never()).scheduleAtFixedRate(any(), anyLong(), anyLong(), any());
		// en el executor de los checks solo está el check
		verify(checks).scheduleWithFixedDelay(any(), anyLong(), anyLong(), any());
	}

	@Test
	void muchasPasadasSinPoderGuardarUnCheckNoAvisanDeLaBaseSiLaSondaVaBien() {
		ScheduledExecutorService checks = mock(ScheduledExecutorService.class);
		ScheduledExecutorService database = mock(ScheduledExecutorService.class);
		CheckScheduler scheduler = scheduler(notifier, checks);
		scheduler.start(List.of(WEB), Map.of());
		scheduler.watchDatabase(() -> {
		}, database);
		ArgumentCaptor<Runnable> check = ArgumentCaptor.forClass(Runnable.class);
		ArgumentCaptor<Runnable> watch = ArgumentCaptor.forClass(Runnable.class);
		verify(checks).scheduleWithFixedDelay(check.capture(), anyLong(), anyLong(), any());
		verify(database).scheduleWithFixedDelay(watch.capture(), anyLong(), anyLong(), any());

		store.failing = true;
		for (int i = 0; i < 60; i++) {
			serviceUp = i % 20 >= 10;
			check.getValue().run();
			watch.getValue().run();
		}

		assertThat(store.attempts).hasSizeGreaterThan(30);
		assertThat(store.saved).isEmpty();
		assertThat(serviceAlerts("DOWN")).isPositive();
		assertThat(notifier.attempts).allSatisfy(text -> assertThat(text).doesNotContain("base de datos"));
	}

	@Test
	void conLaSondaBloqueadaLosChecksSiguenAvisando() {
		CountDownLatch blocked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CheckScheduler scheduler = scheduler(notifier, new AcceleratedExecutor());
		try {
			scheduler.start(List.of(WEB), Map.of());
			scheduler.watchDatabase(() -> {
				blocked.countDown();
				block(release);
			}, new AcceleratedExecutor());
			await().atMost(MAX_WAIT).until(() -> blocked.getCount() == 0);

			serviceFallsAndRecovers();

			assertThat(release.getCount()).as("la sonda seguía bloqueada").isEqualTo(1);
		} finally {
			release.countDown();
			scheduler.stop();
		}
	}

	@Test
	void conElEnvioDelAvisoDeLaBaseBloqueadoLosChecksSiguenAvisando() {
		CountDownLatch blocked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AlertNotifier slow = message -> {
			if (message.equals(CAIDA)) {
				blocked.countDown();
				block(release);
			}
			notifier.send(message);
		};
		CheckScheduler scheduler = scheduler(slow, new AcceleratedExecutor());
		try {
			scheduler.start(List.of(WEB), Map.of());
			scheduler.watchDatabase(() -> {
				throw new IllegalStateException("base caída (simulado)");
			}, new AcceleratedExecutor());
			await().atMost(MAX_WAIT).until(() -> blocked.getCount() == 0);

			serviceFallsAndRecovers();

			assertThat(notifier.delivered).doesNotContain(CAIDA);
		} finally {
			release.countDown();
			scheduler.stop();
		}
	}

	@Test
	void stopParaTambienElExecutorDeLaBaseSinAvisar() throws InterruptedException {
		AtomicInteger probes = new AtomicInteger();
		CountDownLatch blocked = new CountDownLatch(1);
		CountDownLatch never = new CountDownLatch(1);
		AcceleratedExecutor database = new AcceleratedExecutor();
		CheckScheduler scheduler = scheduler(notifier, new AcceleratedExecutor());
		try {
			scheduler.start(List.of(WEB), Map.of());
			scheduler.watchDatabase(() -> {
				// la tercera pasada se queda a medias hasta que stop() la interrumpe
				if (probes.incrementAndGet() == 3) {
					blocked.countDown();
					block(never);
				}
				throw new IllegalStateException("base caída (simulado)");
			}, database);
			await().atMost(MAX_WAIT).until(() -> blocked.getCount() == 0);

			scheduler.stop();

			assertThat(database.isShutdown()).isTrue();
			assertThat(database.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			assertThat(probes).hasValue(3);
			assertThat(notifier.attempts).isEmpty();
		} finally {
			database.shutdownNow();
			scheduler.stop();
		}
	}

	private static void block(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("sonda interrumpida", e);
		}
	}
}
