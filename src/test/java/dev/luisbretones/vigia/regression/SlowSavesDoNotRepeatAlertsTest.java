package dev.luisbretones.vigia.regression;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.StateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Lo enviado y aún no borrado de la base se repite si Vigía se reinicia. Con un
 * hilo por check y la base lenta, en una caída general eran casi todos.
 */
class SlowSavesDoNotRepeatAlertsTest {

	private static final int CHECKS = 8;

	@Test
	@Timeout(30)
	void comoMuchoHayDosAvisosEnviadosSinBorrar() {
		List<String> delivered = new CopyOnWriteArrayList<>();
		CountDownLatch slow = new CountDownLatch(1);
		AtomicInteger saving = new AtomicInteger();
		AtomicInteger together = new AtomicInteger();
		StateStore store = new StateStore() {
			@Override
			public Map<String, SavedState> loadAll() {
				return Map.of();
			}

			@Override
			public void save(String checkName, SavedState state) {
				together.accumulateAndGet(saving.incrementAndGet(), Math::max);
				try {
					// se atasca justo al borrar lo ya enviado
					if (state.pendingAlert() == null) {
						slow.await();
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					saving.decrementAndGet();
				}
			}

			@Override
			public void resetMissing(Collection<String> configuredNames) {
			}
		};
		CheckScheduler scheduler = new CheckScheduler(delivered::add, store, Executors.newScheduledThreadPool(CHECKS));
		List<CheckDefinition> definitions = new ArrayList<>();
		for (int i = 0; i < CHECKS; i++) {
			// nadie escucha en el puerto 1
			definitions.add(new CheckDefinition("web" + i, CheckType.HTTP, "http://127.0.0.1:1/", 3600, 1));
		}
		try {
			scheduler.start(definitions, Map.of());
			await().until(() -> delivered.size() >= 2);
			await().pollDelay(1, TimeUnit.SECONDS).until(() -> true);

			assertThat(delivered).hasSize(2);

			slow.countDown();
			await().until(() -> delivered.size() == CHECKS);
			// y una caída general no se queda con las conexiones de los demás
			assertThat(together.get()).isLessThanOrEqualTo(2);
		} finally {
			scheduler.stop();
		}
	}
}
