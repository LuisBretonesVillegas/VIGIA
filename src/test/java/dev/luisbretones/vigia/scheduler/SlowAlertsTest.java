package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Telegram colgado: los checks sanos siguen, y los que avisan salen de dos en
 * dos, sin perder ni repetir ninguno.
 */
@Timeout(30)
class SlowAlertsTest {

	private static final int DOWN = 5;

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(DOWN + 1);
	private final List<String> delivered = new CopyOnWriteArrayList<>();
	private final AtomicInteger sending = new AtomicInteger();
	private final AtomicInteger together = new AtomicInteger();
	private final AtomicInteger healthyRuns = new AtomicInteger();
	private final AtomicInteger failures = new AtomicInteger();
	private final Semaphore release = new Semaphore(0);
	private final AlertNotifier hung = message -> {
		together.accumulateAndGet(sending.incrementAndGet(), Math::max);
		try {
			release.acquire();
			delivered.add(message);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AlertException("envío interrumpido");
		} finally {
			sending.decrementAndGet();
		}
	};
	private final CheckScheduler scheduler = new CheckScheduler(hung, store, executor, definition -> () -> {
		if (definition.name().equals("sano")) {
			healthyRuns.incrementAndGet();
			return CheckResult.ok(1, "ok");
		}
		failures.incrementAndGet();
		return CheckResult.failure(1, "simulado");
	});

	@AfterEach
	void stop() {
		scheduler.stop();
	}

	private void start() {
		List<CheckDefinition> definitions = new ArrayList<>();
		for (int i = 0; i < DOWN; i++) {
			definitions.add(new CheckDefinition("caido" + i, CheckType.HTTP, "https://ejemplo.com", 3600, 1));
		}
		definitions.add(new CheckDefinition("sano", CheckType.HTTP, "https://ejemplo.com", 1, 1));
		scheduler.start(definitions, Map.of());
		await().until(() -> failures.get() == DOWN && sending.get() >= 2);
		// los demás ya esperan su turno
		await().pollDelay(300, TimeUnit.MILLISECONDS).until(() -> true);
	}

	@Test
	void unCheckSanoSigueYNoSalenMasDeDosAvisosALaVez() {
		start();

		int before = healthyRuns.get();
		await().atMost(10, TimeUnit.SECONDS).until(() -> healthyRuns.get() >= before + 2);

		assertThat(together.get()).isEqualTo(2);
	}

	@Test
	void alResponderTelegramSaleCadaAvisoUnaVezYSeBorraLoPendiente() {
		start();

		release.release(100);

		await().until(() -> store.rows.size() == DOWN
				&& store.rows.values().stream().allMatch(row -> row.pendingAlert() == null));
		assertThat(delivered).hasSize(DOWN).doesNotHaveDuplicates();
	}

	@Test
	void elAvisoDeBaseCaidaNoHaceColaDetrasDeLosChecks() {
		start();

		scheduler.watchDatabase(() -> {
			throw new IllegalStateException("base caída (simulado)");
		}, new AcceleratedExecutor());

		// los dos turnos de los checks siguen ocupados: este es un tercer envío
		await().atMost(5, TimeUnit.SECONDS).until(() -> sending.get() == 3);
	}
	@Test
	void alPararElQueEsperaTurnoNoEnviaYSuAvisoSigueGuardado() throws InterruptedException {
		start();

		scheduler.stop();

		assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
		assertThat(delivered).isEmpty();
		assertThat(store.rows).hasSize(DOWN).allSatisfy((name, row) -> {
			assertThat(row.status()).isEqualTo(ServiceStatus.DOWN);
			assertThat(row.pendingAlert()).startsWith("🔴 " + name);
		});
	}

	@Test
	void alPararMientrasEsperaTurnoLoPendienteDelArranqueSigueIgual() throws InterruptedException {
		Map<String, SavedState> saved = new HashMap<>();
		List<CheckDefinition> definitions = new ArrayList<>();
		for (int i = 0; i < DOWN; i++) {
			saved.put("caido" + i, new SavedState(ServiceStatus.UP, "recuperación sin enviar " + i));
			definitions.add(new CheckDefinition("caido" + i, CheckType.HTTP, "https://ejemplo.com", 3600, 1));
		}
		store.rows.putAll(saved);
		scheduler.start(definitions, saved);
		await().until(() -> sending.get() == 2);
		await().pollDelay(300, TimeUnit.MILLISECONDS).until(() -> true);

		scheduler.stop();

		assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
		assertThat(delivered).isEmpty();
		assertThat(store.rows).isEqualTo(saved);
	}
}
