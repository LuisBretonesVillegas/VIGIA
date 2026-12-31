package dev.luisbretones.vigia.scheduler;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Una alerta que no se pudo enviar se reintenta en cada pasada del check, sin
 * esperar al siguiente cambio de estado: un intento por pasada como mucho.
 */
class PendingAlertRetryTest {

	private static final SavedState UP = new SavedState(ServiceStatus.UP, null);
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);
	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private Runnable duringCheck = () -> {
	};
	private CheckResult next = OK;

	private MonitorTask task(int threshold, ServiceStatus initial, String pending) {
		CheckDefinition definition = new CheckDefinition("servicio", CheckType.HTTP, "https://ejemplo.com", 60,
				threshold);
		return new MonitorTask(definition, () -> {
			duringCheck.run();
			return next;
		}, new ServiceStateMachine(threshold, initial), notifier, store, pending);
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		task.run();
	}

	private SavedState row() {
		return store.rows.get("servicio");
	}

	@Test
	void sinCambioDeEstadoLaPendienteSaleEnLaPasadaSiguienteYSeBorra() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		String alert = notifier.attempts.get(0);

		notifier.failing = false;
		run(task, FALLO);

		assertThat(notifier.delivered).containsExactly(alert);
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void haceUnIntentoPorPasadaYParaAlConseguirlo() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(3);

		notifier.failing = false;
		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.attempts).hasSize(4);
		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void unReintentoFallidoNoEscribeEnLaBase() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		int writes = store.attempts.size();

		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.attempts).hasSize(3);
		assertThat(store.attempts).hasSize(writes);
	}

	@Test
	void siElServicioCambiaEnUnReintentoSaleTodoEnUnSoloIntento() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		String down = notifier.attempts.get(0);
		run(task, FALLO);

		notifier.failing = false;
		run(task, OK);

		assertThat(notifier.attempts).hasSize(3);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).startsWith(down + "\n🟢").contains("recuperado");
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void laPendienteDelArranqueSeIntentaUnaVezEnLaPrimeraPasadaYOtraEnLaSegunda() {
		MonitorTask task = task(1, ServiceStatus.DOWN, "aviso de antes");
		notifier.failing = true;
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(1);

		notifier.failing = false;
		run(task, FALLO);

		assertThat(notifier.delivered).containsExactly("aviso de antes");
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void enviarDuranteUnFalloSueltoNoGuardaPendingDown() {
		MonitorTask task = task(3, ServiceStatus.DOWN, null);
		notifier.failing = true;
		run(task, OK);

		notifier.failing = false;
		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void unCheckQueLanzaUnaExcepcionTambienReintenta() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);

		notifier.failing = false;
		duringCheck = () -> {
			throw new IllegalStateException("check roto (simulado)");
		};
		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(1);
	}

	@Test
	void alPararVigiaNoReintentaYLaAlertaSigueGuardada() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		SavedState pending = row();

		duringCheck = () -> Thread.currentThread().interrupt();
		run(task, FALLO);
		assertThat(Thread.interrupted()).isTrue();
		assertThat(notifier.attempts).hasSize(1);
		assertThat(row()).isEqualTo(pending);

		duringCheck = () -> {
		};
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(2);
	}

	@Test
	void conLaBaseCaidaTambienReintentaYNoRepiteLoEnviado() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		store.failing = true;
		run(task, FALLO);

		notifier.failing = false;
		run(task, FALLO);
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);

		store.failing = false;
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void siAlArrancarFallaYElServicioCambiaHaceUnSoloIntentoEnEsaPasada() {
		MonitorTask task = task(1, ServiceStatus.DOWN, "aviso de antes");
		notifier.failing = true;
		run(task, OK);
		assertThat(notifier.attempts).hasSize(1);
		assertThat(row().status()).isEqualTo(ServiceStatus.UP);
		assertThat(row().pendingAlert()).startsWith("aviso de antes\n🟢");

		notifier.failing = false;
		run(task, OK);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).startsWith("aviso de antes\n🟢");
		assertThat(row()).isEqualTo(UP);
	}
}
