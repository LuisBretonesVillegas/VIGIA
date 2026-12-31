package dev.luisbretones.vigia.regression;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.AlertEvent;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

/**
 * Una caída que no salió porque Telegram no respondía debe salir cuando vuelva,
 * aunque desde entonces todas las pasadas acaben en la red final.
 */
class PendingAlertDuringInternalFailureTest {

	@Test
	void laCaidaPendienteSaleAunqueLasPasadasSiganFallando() {
		RecordingNotifier notifier = new RecordingNotifier();
		AtomicBoolean broken = new AtomicBoolean();
		List<Runnable> tasks = new ArrayList<>();
		// apunta la tarea en vez de programarla: las pasadas las da el test
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1) {
			@Override
			public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay,
					TimeUnit unit) {
				tasks.add(command);
				return null;
			}
		};
		try (MockedConstruction<ServiceStateMachine> machines = mockConstruction(ServiceStateMachine.class,
				(machine, context) -> {
					when(machine.status()).thenReturn(ServiceStatus.UP, ServiceStatus.DOWN);
					doAnswer(call -> {
						if (broken.get()) {
							throw new NoClassDefFoundError("simulado");
						}
						return AlertEvent.WENT_DOWN;
					}).when(machine).onResult(anyBoolean());
				})) {
			// nadie escucha en el puerto 1: el check falla siempre
			new CheckScheduler(notifier, new InMemoryStateStore(), executor).start(
					List.of(new CheckDefinition("web", CheckType.HTTP, "http://127.0.0.1:1/", 3600, 1)), Map.of());
			Runnable task = tasks.get(0);
			notifier.failing = true;
			task.run();
			assertThat(notifier.attempts).hasSize(1);
			String down = notifier.attempts.get(0);
			assertThat(down).contains("está DOWN");

			notifier.failing = false;
			broken.set(true);
			task.run();
			task.run();

			assertThat(notifier.delivered).as("la caída, con Telegram ya funcionando").containsOnlyOnce(down);
		} finally {
			executor.shutdownNow();
		}
	}
}
