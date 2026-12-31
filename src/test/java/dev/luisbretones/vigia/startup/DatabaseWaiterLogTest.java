package dev.luisbretones.vigia.startup;

import java.time.Clock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class DatabaseWaiterLogTest {

	@Test
	void elLogNoCopiaElMensajeDelError(CapturedOutput output) {
		int[] attempts = {0};

		new DatabaseWaiter(new RecordingNotifier(), Clock.systemUTC(), duration -> {
		}).await(() -> {
			if (attempts[0]++ == 0) {
				throw new IllegalStateException("fallo con password=secreto-1234");
			}
		});

		assertThat(output.getAll()).contains("base de datos no disponible").doesNotContain("secreto-1234");
	}
}
