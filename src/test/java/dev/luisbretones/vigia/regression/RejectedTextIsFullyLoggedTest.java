package dev.luisbretones.vigia.regression;

import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.alert.RejectedTextException;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Al enviar el texto mínimo, el original se da por entregado: si el log lo
 * recorta, el final no queda en ninguna parte.
 */
@ExtendWith(OutputCaptureExtension.class)
class RejectedTextIsFullyLoggedTest {

	@Test
	@Timeout(20)
	void unaLineaLargaQuedaEnteraEnElLog(CapturedOutput output) {
		String pending = "⚠️ " + "x".repeat(3000) + "final-de-la-linea";
		InMemoryStateStore store = new InMemoryStateStore();
		CheckScheduler scheduler = new CheckScheduler(text -> {
			if (text.contains("final-de-la-linea")) {
				throw new RejectedTextException("Telegram devolvió HTTP 400");
			}
		}, store, Executors.newScheduledThreadPool(1));
		try {
			scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP, "http://127.0.0.1:1/", 3600, 3)),
					Map.of("web", new SavedState(ServiceStatus.UP, pending)));

			await().atMost(10, TimeUnit.SECONDS).until(() -> !store.saved.isEmpty());

			assertThat(output.getAll()).contains("final-de-la-linea");
		} finally {
			scheduler.stop();
		}
	}
}
