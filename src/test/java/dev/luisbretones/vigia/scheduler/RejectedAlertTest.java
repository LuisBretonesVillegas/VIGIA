package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.alert.RejectedTextException;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;

/** Una alerta que Telegram rechaza siempre no puede atascar las siguientes. */
@ExtendWith(OutputCaptureExtension.class)
class RejectedAlertTest {

	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult MALO = CheckResult.failure(10, "texto-malo");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final List<String> attempts = new ArrayList<>();
	private final List<String> delivered = new ArrayList<>();
	private Predicate<String> rejected = text -> text.contains("texto-malo");
	private Predicate<String> unreachable = text -> false;
	private CheckResult next;

	private final AlertNotifier telegram = text -> {
		attempts.add(text);
		if (unreachable.test(text)) {
			throw new AlertException("Telegram devolvió HTTP 502");
		}
		if (rejected.test(text)) {
			throw new RejectedTextException("Telegram devolvió HTTP 400");
		}
		delivered.add(text);
	};

	private MonitorTask task(String name, ServiceStatus status, String pending) {
		CheckDefinition definition = new CheckDefinition(name, CheckType.HTTP, "https://ejemplo.com", 60, 1);
		return new MonitorTask(definition, () -> next, new ServiceStateMachine(1, status), telegram, store, pending);
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		task.run();
	}

	private SavedState row() {
		return store.rows.get("web");
	}

	@Test
	void saleUnTextoMinimoElOriginalQuedaEnElLogYElSiguienteAvisoSaleEntero(CapturedOutput output) {
		MonitorTask task = task("web", ServiceStatus.UP, null);

		run(task, MALO);

		assertThat(delivered).singleElement().asString().startsWith("🔴 web: ").contains("log")
				.doesNotContain("texto-malo");
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, null));
		assertThat(output.getAll()).contains("rechazado").contains("Último error: texto-malo");

		run(task, MALO);
		run(task, OK);
		assertThat(delivered).hasSize(2);
		assertThat(delivered.get(1)).startsWith("🟢 web se ha recuperado");
	}

	@Test
	void elMinimoLlevaLasSenalesDeTodoLoPendienteEnSuOrden() {
		MonitorTask task = task("web", ServiceStatus.DOWN, "🔴 web texto-malo\n… avisos omitidos: 3\n⚠️ otro");

		run(task, OK);

		assertThat(delivered).hasSize(2);
		assertThat(delivered.get(0)).startsWith("🔴⚠️ web: ");
		assertThat(delivered.get(1)).startsWith("🟢 web");
	}

	@Test
	void siElChatRechazaTodoSeConservaElOriginalYSaleEnteroAlArreglarse() {
		MonitorTask task = task("web", ServiceStatus.UP, null);
		rejected = text -> true;
		run(task, FALLO);
		run(task, FALLO);
		run(task, FALLO);

		// el original y el mínimo, una vez cada uno por pasada
		assertThat(attempts).hasSize(6);
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);
		assertThat(row().pendingAlert()).contains("HTTP 500");

		rejected = text -> false;
		run(task, FALLO);
		run(task, FALLO);

		assertThat(delivered).singleElement().asString().startsWith("🔴 web está DOWN").contains("HTTP 500");
		assertThat(row().pendingAlert()).isNull();
	}

	@Test
	void unFalloDeRedNoCambiaElAvisoPorUnoPobre() {
		MonitorTask task = task("web", ServiceStatus.UP, null);
		unreachable = text -> true;
		run(task, FALLO);
		assertThat(attempts).hasSize(1);

		unreachable = text -> false;
		run(task, FALLO);

		assertThat(delivered).singleElement().asString().contains("HTTP 500");
	}

	@Test
	void siElMinimoNoLlegaPorLaRedSeConservaElOriginal() {
		MonitorTask task = task("web", ServiceStatus.UP, null);
		unreachable = text -> !text.contains("texto-malo");

		run(task, MALO);

		assertThat(attempts).hasSize(2);
		assertThat(delivered).isEmpty();
		assertThat(row().pendingAlert()).contains("texto-malo");
	}

	@Test
	void elMinimoNoArrastraUnNombreHostil() {
		MonitorTask task = task("w\u202eeb<b>\uD83D " + "x".repeat(5000), ServiceStatus.UP, null);
		rejected = text -> text.length() > 300 || text.contains("<") || text.contains("\u202e")
				|| text.contains("\uD83D ");

		run(task, MALO);

		assertThat(delivered).singleElement().asString().startsWith("🔴 w?eb?b?? xxx");
	}

	@Test
	void conMuchosAvisosElMinimoLlevaLasUltimasSenales() {
		assertThat(AlertText.minimal("web", "🔴 a\n".repeat(30) + "🟢 b\n📋 c"))
				.startsWith("🔴".repeat(18) + "🟢📋 web: ");
	}
}
