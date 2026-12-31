package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

class MonitorTaskPersistenceTest {

	private static final int TOPE = 4000;
	private static final SavedState UP = new SavedState(ServiceStatus.UP, null);
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);
	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private CheckResult next = OK;
	private int checksRun;

	private MonitorTask task(int threshold, ServiceStatus initial, String pending, AlertNotifier target) {
		CheckDefinition definition = new CheckDefinition("servicio", CheckType.HTTP, "https://ejemplo.com", 60,
				threshold);
		return new MonitorTask(definition, () -> {
			checksRun++;
			return next;
		}, new ServiceStateMachine(threshold, initial), target, store, pending);
	}

	private MonitorTask task(int threshold, ServiceStatus initial, String pending) {
		return task(threshold, initial, pending, notifier);
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		task.run();
	}

	private SavedState row() {
		return store.rows.get("servicio");
	}

	private static String lastLine(String text) {
		return text.substring(text.lastIndexOf('\n') + 1);
	}

	// --- guardar, enviar, borrar

	@Test
	void guardaElEstadoYLaAlertaAntesDeEnviarYLuegoLaBorra() {
		List<SavedState> rowWhenSending = new ArrayList<>();
		MonitorTask task = task(1, ServiceStatus.UP, null, message -> {
			rowWhenSending.add(row());
			notifier.send(message);
		});

		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(rowWhenSending).containsExactly(new SavedState(ServiceStatus.DOWN, notifier.delivered.get(0)));
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void siElEnvioFallaLaAlertaSiguePendienteYSeReintentaEnCadaPasada() {
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.UP, null);

		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.attempts).hasSize(3);
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, notifier.attempts.get(0)));
	}

	@Test
	void sinCambioDeEstadoNoEscribeEnLaBase() {
		MonitorTask healthy = task(3, ServiceStatus.UP, null);
		run(healthy, OK);
		run(healthy, FALLO);
		run(healthy, FALLO);
		run(healthy, OK);
		MonitorTask down = task(3, ServiceStatus.DOWN, null);
		run(down, FALLO);

		assertThat(store.attempts).isEmpty();
		assertThat(notifier.attempts).isEmpty();
	}

	// --- la base falla

	@Test
	void siGuardarFallaAlertaIgualYReintentaElGuardadoEnLaPasadaSiguiente() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		store.failing = true;
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(store.attempts).isNotEmpty();
		assertThat(store.saved).isEmpty();

		store.failing = false;
		run(task, FALLO);
		assertThat(row()).isEqualTo(DOWN);

		int attempts = store.attempts.size();
		run(task, FALLO);
		assertThat(store.attempts).as("una vez guardado, deja de escribir").hasSize(attempts);
		assertThat(notifier.attempts).hasSize(1);
	}

	@Test
	void siFallanElGuardadoYElEnvioLaPasadaSiguienteGuardaLaAlertaPendiente() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		store.failing = true;
		notifier.failing = true;
		run(task, FALLO);

		store.failing = false;
		run(task, FALLO);

		assertThat(notifier.attempts).hasSize(2);
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, notifier.attempts.get(0)));
	}

	@Test
	void siSoloFallaElBorradoTrasEnviarSeReintentaSinRepetirLaAlerta() {
		MonitorTask task = task(1, ServiceStatus.UP, null, message -> {
			notifier.send(message);
			store.failing = true;
		});
		run(task, FALLO);
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, notifier.delivered.get(0)));

		store.failing = false;
		run(task, FALLO);

		assertThat(row()).isEqualTo(DOWN);
		assertThat(notifier.attempts).hasSize(1);
	}

	@Test
	void elReintentoDeGuardadoNuncaGuardaPendingDown() {
		MonitorTask task = task(2, ServiceStatus.DOWN, null);
		store.failing = true;
		run(task, OK);

		store.failing = false;
		run(task, FALLO);

		assertThat(row()).isEqualTo(UP);
		assertThat(store.attempts).extracting(SavedState::status).doesNotContain(ServiceStatus.PENDING_DOWN);
	}

	@Test
	void unaAlertaYaEnviadaNoSeRepiteEnLaSiguienteAunqueNoSeGuardara() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		store.failing = true;
		run(task, FALLO);
		run(task, OK);
		assertThat(notifier.delivered).hasSize(1);
		store.failing = false;
		run(task, OK);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(1)).contains("recuperado").doesNotContain("DOWN");
	}

	@Test
	void ningunaExcepcionEscapaAunqueFalleTodo() {
		store.failing = true;
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.UP, "pendiente de antes");

		assertThatNoException().isThrownBy(() -> {
			run(task, FALLO);
			run(task, OK);
			run(task, null);
			run(task, FALLO);
		});

		assertThat(checksRun).isEqualTo(4);
	}

	// --- alerta pendiente al arrancar

	@Test
	void laAlertaPendienteSaleAntesDelPrimerCheckYUnaSolaVez() {
		List<Integer> checksWhenSending = new ArrayList<>();
		MonitorTask task = task(1, ServiceStatus.DOWN, "aviso de antes", message -> {
			checksWhenSending.add(checksRun);
			notifier.send(message);
		});

		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.delivered).containsExactly("aviso de antes");
		assertThat(checksWhenSending).containsExactly(0);
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void siLaPendienteFallaAlArrancarSeHaceElCheckYSeReintentaEnCadaPasada() {
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.DOWN, "aviso de antes");

		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);

		assertThat(checksRun).isEqualTo(3);
		assertThat(notifier.attempts).containsExactly("aviso de antes", "aviso de antes", "aviso de antes");
	}

	@Test
	void siLaPendienteSaleYElPrimerCheckSeRecuperaSonDosAvisosEnOrden() {
		MonitorTask task = task(1, ServiceStatus.DOWN, "aviso de antes");

		run(task, OK);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(0)).isEqualTo("aviso de antes");
		assertThat(notifier.delivered.get(1)).contains("recuperado").doesNotContain("aviso de antes");
		assertThat(row()).isEqualTo(UP);
	}

	// --- acumular avisos

	@Test
	void unaRecuperacionLlevaDelanteLaCaidaQueNoSeEnvio() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		String down = notifier.attempts.get(0);

		notifier.failing = false;
		run(task, OK);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).startsWith(down + "\n");
		assertThat(lastLine(notifier.delivered.get(0))).contains("recuperado");
		assertThat(row()).isEqualTo(UP);
	}

	@Test
	void caidaRecuperacionYCaidaSalenJuntasYEnOrden() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, CheckResult.failure(1, "error-1"));
		run(task, CheckResult.ok(2222, "ok"));
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.UP, notifier.attempts.get(1)));

		notifier.failing = false;
		run(task, CheckResult.failure(1, "error-3"));

		assertThat(notifier.delivered).hasSize(1);
		String[] lines = notifier.delivered.get(0).split("\n");
		assertThat(lines).hasSize(3);
		assertThat(lines[0]).contains("DOWN").contains("error-1");
		assertThat(lines[1]).contains("recuperado").contains("2222");
		assertThat(lines[2]).contains("DOWN").contains("error-3");
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void loYaEnviadoNoSeArrastraAlSiguienteAviso() {
		MonitorTask task = task(1, ServiceStatus.UP, null);
		notifier.failing = true;
		run(task, FALLO);
		notifier.failing = false;
		run(task, OK);

		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(1)).contains("DOWN").doesNotContain("recuperado").doesNotContain("\n");
	}

	// --- tope de 4000 caracteres

	@Test
	void conMuchosCambiosNoPasaDelTopeYCuentaLosOmitidos() {
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.UP, null);
		List<String> all = new ArrayList<>();

		for (int i = 0; i < 200; i++) {
			run(task, CheckResult.failure(1, "error-" + i));
			all.add(lastLine(row().pendingAlert()));
			assertThat(all.getLast()).contains("DOWN").endsWith("error-" + i);
			assertThat(row().pendingAlert().length()).isLessThanOrEqualTo(TOPE);

			run(task, CheckResult.ok(i, "ok"));
			all.add(lastLine(row().pendingAlert()));
			assertThat(all.getLast()).contains("recuperado").contains(" " + i + " ms");
			assertThat(row().pendingAlert().length()).isLessThanOrEqualTo(TOPE);
		}

		assertTruncated(row().pendingAlert(), all);
		assertThat(notifier.attempts).allSatisfy(text -> assertThat(text.length()).isLessThanOrEqualTo(TOPE));
	}

	@Test
	void justoEnElTopeSeConservaTodo() {
		String recovery = recoveryText();
		String pending = String.join("\n", linesOfTotalLength(TOPE - 1 - recovery.length()));
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.DOWN, pending);

		run(task, OK);

		String saved = row().pendingAlert();
		assertThat(saved).hasSize(TOPE).isEqualTo(pending + "\n" + recovery);
	}

	@Test
	void unCaracterPorEncimaDelTopeOmiteAvisos() {
		String recovery = recoveryText();
		List<String> all = linesOfTotalLength(TOPE - recovery.length());
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.DOWN, String.join("\n", all));

		run(task, OK);

		all.add(recovery);
		assertThat(row().pendingAlert().length()).isLessThanOrEqualTo(TOPE);
		assertTruncated(row().pendingAlert(), all);
	}

	@Test
	void unPrimerAvisoEnormeNoRompeElTopeNiPierdeLaRecuperacion() {
		notifier.failing = true;
		MonitorTask task = task(1, ServiceStatus.UP, null);
		run(task, CheckResult.failure(1, "x".repeat(10_000)));

		run(task, OK);

		String saved = row().pendingAlert();
		assertThat(saved.length()).isLessThanOrEqualTo(TOPE);
		assertThat(saved).startsWith("🔴 servicio está DOWN");
		assertThat(lastLine(saved)).contains("recuperado");
	}

	/** Texto exacto del aviso de recuperación, sacado de un envío normal. */
	private String recoveryText() {
		RecordingNotifier other = new RecordingNotifier();
		run(task(1, ServiceStatus.DOWN, null, other), OK);
		assertThat(other.delivered).hasSize(1);
		return other.delivered.get(0);
	}

	/** Avisos distintos de unos 100 caracteres que, unidos, miden {@code total}. */
	private static List<String> linesOfTotalLength(int total) {
		List<String> lines = new ArrayList<>();
		int remaining = total;
		while (remaining > 250) {
			String line = String.format("aviso-%03d ", lines.size()) + "x".repeat(90);
			lines.add(line);
			remaining -= line.length() + 1;
		}
		lines.add("ultimo-aviso " + "y".repeat(remaining - "ultimo-aviso ".length()));
		assertThat(String.join("\n", lines)).hasSize(total);
		return lines;
	}

	/** Primera línea, una línea con el número de omitidos y las más recientes. */
	private static void assertTruncated(String text, List<String> all) {
		List<String> lines = List.of(text.split("\n"));
		List<String> kept = lines.stream().filter(all::contains).toList();
		List<String> added = lines.stream().filter(line -> !all.contains(line)).toList();
		List<String> recent = kept.subList(1, kept.size());
		int omitted = all.size() - kept.size();

		assertThat(lines.get(0)).isEqualTo(all.get(0));
		assertThat(recent).hasSizeGreaterThan(1).isEqualTo(all.subList(all.size() - recent.size(), all.size()));
		assertThat(omitted).isPositive();
		assertThat(added).hasSize(1);
		assertThat(added.get(0)).containsPattern("(?<!\\d)" + omitted + "(?!\\d)");
	}
}
