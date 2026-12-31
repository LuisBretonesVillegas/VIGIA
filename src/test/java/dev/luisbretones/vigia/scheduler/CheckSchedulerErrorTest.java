package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.MonitorTaskErrorTest.LogHook;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static dev.luisbretones.vigia.scheduler.MonitorTaskErrorTest.throwing;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

/**
 * Con el planificador real: si una pasada lanza algo, Java cancela ese check
 * para siempre y nadie se entera.
 */
class CheckSchedulerErrorTest {

	private static final Duration MAX_WAIT = Duration.ofSeconds(5);

	private final AtomicInteger brokenRuns = new AtomicInteger();
	private final AtomicInteger healthyRuns = new AtomicInteger();

	private CheckScheduler scheduler(AlertNotifier notifier, Runnable duringBrokenCheck) {
		return new CheckScheduler(notifier, new InMemoryStateStore(), Executors.newScheduledThreadPool(1),
				definition -> () -> {
					if (definition.name().equals("roto")) {
						brokenRuns.incrementAndGet();
						duringBrokenCheck.run();
					} else {
						healthyRuns.incrementAndGet();
					}
					return CheckResult.ok(1, "ok");
				});
	}

	private static CheckDefinition definition(String name) {
		return new CheckDefinition(name, CheckType.HTTP, "https://ejemplo.com", 1, 1);
	}

	@Test
	void unCheckQueLanzaUnErrorSeVuelveAEjecutar() {
		CheckScheduler scheduler = scheduler(new RecordingNotifier(), throwing(NoClassDefFoundError.class));
		try {
			scheduler.start(List.of(definition("roto")), Map.of());

			await().atMost(MAX_WAIT).untilAsserted(
					() -> assertThat(brokenRuns.get()).as("ejecuciones del check").isGreaterThanOrEqualTo(2));
		} finally {
			scheduler.stop();
		}
	}

	@Test
	void unCheckRotoSigueYNoParaNiRetrasaALosDemas() {
		CheckScheduler scheduler = scheduler(new RecordingNotifier(), throwing(NoClassDefFoundError.class));
		try {
			// un solo hilo: lo que bloquee el roto lo sufre el sano
			scheduler.start(List.of(definition("roto"), definition("sano")), Map.of());

			await().atMost(MAX_WAIT).untilAsserted(() -> {
				assertThat(healthyRuns.get()).as("ejecuciones del sano").isGreaterThanOrEqualTo(3);
				assertThat(brokenRuns.get()).as("ejecuciones del roto").isGreaterThanOrEqualTo(3);
			});
			assertThat(healthyRuns.get()).as("el sano va al ritmo del roto")
					.isGreaterThanOrEqualTo(brokenRuns.get() - 1);
		} finally {
			scheduler.stop();
		}
	}

	@Test
	void siFallanElLogYElAvisoDeLaRedFinalElCheckSigueProgramado() {
		AtomicInteger failedNotices = new AtomicInteger();
		AtomicInteger failedLogs = new AtomicInteger();
		CheckScheduler scheduler = scheduler(message -> {
			failedNotices.incrementAndGet();
			throwing(NoClassDefFoundError.class).run();
		}, () -> {
		});
		// la máquina la crea start(): así falla fuera del check, el envío y el guardado
		try (LogHook hook = new LogHook(text -> {
			failedLogs.incrementAndGet();
			throwing(OutOfMemoryError.class).run();
		});
				MockedConstruction<ServiceStateMachine> machines = mockConstruction(ServiceStateMachine.class,
						(machine, context) -> {
							when(machine.status()).thenReturn(ServiceStatus.UP);
							doAnswer(call -> {
								throwing(StackOverflowError.class).run();
								return null;
							}).when(machine).onResult(anyBoolean());
						})) {
			scheduler.start(List.of(definition("roto")), Map.of());

			await().atMost(MAX_WAIT).untilAsserted(() -> {
				assertThat(brokenRuns.get()).as("ejecuciones del check").isGreaterThanOrEqualTo(3);
				// si no, el check seguiría vivo sin haber pasado por la red final
				assertThat(failedNotices.get()).as("avisos fallidos de la red final").isGreaterThanOrEqualTo(3);
				assertThat(failedLogs.get()).as("logs fallidos").isGreaterThanOrEqualTo(3);
			});
		} finally {
			scheduler.stop();
		}
	}
}
