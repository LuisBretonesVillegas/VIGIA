package dev.luisbretones.vigia.scheduler;

import java.util.Collection;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.StateStore;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class MonitorTaskMessagesTest {

	private static final int TOPE = 4000;
	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private CheckResult next;

	private MonitorTask task(StateStore target) {
		CheckDefinition definition = new CheckDefinition("servicio", CheckType.HTTP, "https://ejemplo.com", 60, 1);
		return new MonitorTask(definition, () -> next, new ServiceStateMachine(1), notifier, target, null);
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		task.run();
	}

	private String pending() {
		return store.rows.get("servicio").pendingAlert();
	}

	@Test
	void unErrorConSaltosDeLineaOcupaUnaSolaLinea() {
		run(task(store), CheckResult.failure(1, "a\n… avisos omitidos: 500\r\nb\0c"));

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).doesNotContainPattern("\\p{Cc}")
				.endsWith("a … avisos omitidos: 500  b c");
	}

	@Test
	void dosAvisosEnormesNoRompenElTopeNiPierdenElUltimo() {
		notifier.failing = true;
		MonitorTask task = task(store);
		run(task, CheckResult.failure(1, "x".repeat(10_000)));
		run(task, OK);

		run(task, CheckResult.failure(1, "ultimo-error " + "y".repeat(10_000)));

		String[] lines = pending().split("\n");
		assertThat(pending().length()).isLessThanOrEqualTo(TOPE);
		assertThat(lines).hasSize(3);
		assertThat(lines[0]).contains("DOWN").contains("xxx");
		assertThat(lines[1]).contains("recuperado");
		assertThat(lines[2]).contains("DOWN").contains("ultimo-error");
	}

	@Test
	void alRecortarNoParteUnEmoji() {
		notifier.failing = true;
		// dos longitudes seguidas: en una de ellas el corte cae en mitad de un emoji
		for (String prefix : new String[]{"", "x"}) {
			run(task(store), CheckResult.failure(1, prefix + "🔴".repeat(5000)));

			assertThat(pending().length()).isLessThanOrEqualTo(TOPE);
			assertThat(pending().codePoints().filter(c -> c >= 0xD800 && c <= 0xDFFF).count()).isZero();
		}
	}

	@Test
	void elLogDeUnGuardadoFallidoNoCopiaElMensajeDelError(CapturedOutput output) {
		StateStore leaking = new StateStore() {
			@Override
			public Map<String, SavedState> loadAll() {
				return Map.of();
			}

			@Override
			public void save(String checkName, SavedState state) {
				throw new IllegalStateException("fallo con password=secreto-1234");
			}

			@Override
			public void resetMissing(Collection<String> configuredNames) {
			}
		};

		run(task(leaking), CheckResult.failure(1, "HTTP 500"));

		assertThat(output.getAll()).contains("no se pudo guardar").doesNotContain("secreto-1234");
	}
}
