package dev.luisbretones.vigia.regression;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Parar Vigía mientras envía la alerta que quedó pendiente: el check de esa
 * pasada empieza ya interrumpido y no debe añadir una caída falsa.
 */
class StopWhileSendingPendingAlertTest {

	@Test
	@Timeout(20)
	void laAlertaPendienteSigueIgual() throws Exception {
		SavedState pending = new SavedState(ServiceStatus.UP, "recuperación sin enviar");
		InMemoryStateStore store = new InMemoryStateStore();
		store.rows.put("web", pending);
		CountDownLatch sending = new CountDownLatch(1);
		ScheduledExecutorService executor = Executors.newScheduledThreadPool(1);
		// como TelegramNotifier: al interrumpirlo restaura la marca y lanza
		CheckScheduler scheduler = new CheckScheduler(message -> {
			sending.countDown();
			try {
				new CountDownLatch(1).await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AlertException("envío interrumpido");
			}
		}, store, executor);

		scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP, "http://127.0.0.1:1/", 3600, 1)),
				Map.copyOf(store.rows));
		assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
		scheduler.stop();
		assertThat(executor.awaitTermination(8, TimeUnit.SECONDS)).isTrue();

		assertThat(store.rows.get("web")).isEqualTo(pending);
	}
}
