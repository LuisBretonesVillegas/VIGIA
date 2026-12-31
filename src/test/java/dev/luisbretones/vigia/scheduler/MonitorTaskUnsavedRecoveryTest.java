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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * En los checks HTTP y ping, un 🟢 no sale hasta que se ha guardado, y mientras
 * espera no retiene ninguna caída. «La base caída» es que falle
 * StateStore.save.
 */
class MonitorTaskUnsavedRecoveryTest {

	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");
	private static final String CAIDA = caida(1);
	private static final String VERDE = "🟢 servicio se ha recuperado (latencia 5 ms)";
	private static final SavedState UP = new SavedState(ServiceStatus.UP, null);
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private CheckResult next = OK;
	private boolean internalFailure;

	private static String caida(int threshold) {
		return "🔴 servicio está DOWN tras " + threshold + " fallos consecutivos. Último error: HTTP 500";
	}

	/** La tarea real creada desde la fila guardada, como tras un arranque. */
	private MonitorTask task(int threshold) {
		SavedState saved = store.rows.getOrDefault("servicio", UP);
		CheckDefinition definition = new CheckDefinition("servicio", CheckType.HTTP, "https://ejemplo.com", 60,
				threshold);
		// la máquina real, que puede fallar antes de cambiar de estado: ese fallo
		// solo puede recogerlo la red final
		ServiceStateMachine machine = spy(new ServiceStateMachine(threshold, saved.status()));
		doAnswer(call -> {
			if (internalFailure) {
				throw new IllegalStateException("fallo");
			}
			return call.callRealMethod();
		}).when(machine).onResult(anyBoolean());
		return new MonitorTask(definition, () -> next, machine, notifier, store, saved.pendingAlert());
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		task.run();
	}

	private SavedState row() {
		return store.rows.get("servicio");
	}

	/** Caída enviada y guardada; llega un éxito y la recuperación no se guarda. */
	private MonitorTask conRecuperacionEnEspera() {
		MonitorTask task = task(1);
		run(task, FALLO);
		store.failing = true;
		run(task, OK);
		return task;
	}

	@Test
	void conLaBaseCaidaElVerdeNoSaleYAlVolverSaleUnaSolaVez() {
		MonitorTask task = conRecuperacionEnEspera();
		run(task, OK);
		run(task, OK);
		assertThat(notifier.attempts).containsExactly(CAIDA);
		assertThat(row()).isEqualTo(DOWN);

		store.failing = false;
		run(task, OK);
		run(task, OK);
		run(task(1), OK);

		assertThat(notifier.attempts).containsExactly(CAIDA, VERDE);
		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void reiniciarAntesDeGuardarLaRecuperacionEsElMismoIncidenteYNoSePierdeNada() {
		conRecuperacionEnEspera();

		store.failing = false;
		MonitorTask restarted = task(1);
		run(restarted, FALLO);
		run(restarted, FALLO);
		assertThat(notifier.attempts).as("sigue siendo el mismo incidente").containsExactly(CAIDA);

		run(restarted, OK);
		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(UP);

		run(task(1), FALLO);
		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE, CAIDA);
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void otraCaidaSaleAlMomentoEnUnSoloMensajeConElVerdeDelanteAunqueLaBaseSigaCaida() {
		MonitorTask task = conRecuperacionEnEspera();
		assertThat(notifier.attempts).containsExactly(CAIDA);
		String juntos = VERDE + "\n" + CAIDA;

		run(task, FALLO);
		assertThat(notifier.delivered).containsExactly(CAIDA, juntos);
		run(task, FALLO);

		store.failing = false;
		run(task, FALLO);
		run(task, FALLO);
		run(task(1), FALLO);

		assertThat(notifier.attempts).containsExactly(CAIDA, juntos);
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void elVerdeEnEsperaNoRetieneUnaCaidaAnteriorSinEnviar() {
		MonitorTask task = task(1);
		notifier.failing = true;
		run(task, FALLO);
		store.failing = true;
		run(task, OK);
		assertThat(notifier.attempts).containsExactly(CAIDA, CAIDA);

		notifier.failing = false;
		run(task, OK);
		run(task, OK);
		assertThat(notifier.delivered).containsExactly(CAIDA);

		store.failing = false;
		run(task, OK);
		run(task, OK);

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void unFalloInternoNoSacaElVerdeSinGuardarYSaleCuandoSePuedeGuardar() {
		MonitorTask task = conRecuperacionEnEspera();
		String interno = "⚠️ servicio: fallo interno de Vigía (IllegalStateException)";
		internalFailure = true;
		run(task, OK);
		run(task, OK);
		assertThat(notifier.attempts).containsExactly(CAIDA, interno);

		// las pasadas siguen acabando en la red final, pero ya se puede guardar
		store.failing = false;
		run(task, OK);
		run(task, OK);

		assertThat(notifier.delivered).containsExactly(CAIDA, interno, VERDE);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void laRecuperacionGuardadaConTelegramCaidoNoSePierdeAlReiniciar() {
		MonitorTask task = task(1);
		run(task, FALLO);
		notifier.failing = true;
		run(task, OK);
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.UP, VERDE));

		notifier.failing = false;
		run(task(1), OK);
		run(task(1), OK);

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void conElVerdeEnEsperaUnFalloSueltoNuncaGuardaPendingDown() {
		MonitorTask task = task(3);
		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);
		store.failing = true;
		run(task, OK);
		run(task, FALLO);
		assertThat(notifier.attempts).containsExactly(caida(3));

		store.failing = false;
		run(task, FALLO);

		assertThat(store.attempts).extracting(SavedState::status).doesNotContain(ServiceStatus.PENDING_DOWN);
		assertThat(notifier.delivered).containsExactly(caida(3), VERDE);
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void elVerdeOcupaUnaSolaLineaAunqueElNombreTraigaSaltos() {
		CheckDefinition definition = new CheckDefinition("mi\nservicio", CheckType.HTTP, "https://ejemplo.com", 60, 1);
		new MonitorTask(definition, () -> OK, new ServiceStateMachine(1, ServiceStatus.DOWN), notifier, store, null)
				.run();

		assertThat(notifier.delivered).containsExactly("🟢 mi servicio se ha recuperado (latencia 5 ms)");
	}
}
