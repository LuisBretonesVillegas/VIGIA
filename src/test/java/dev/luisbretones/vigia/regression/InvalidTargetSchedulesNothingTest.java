package dev.luisbretones.vigia.regression;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * Si un check no se puede crear, el arranque falla. Los anteriores no deben
 * haber empezado: se interrumpirían a medias y avisarían de una caída falsa.
 */
class InvalidTargetSchedulesNothingTest {

	@Test
	void unTargetInvalidoNoDejaChecksAnterioresProgramados() {
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
		CheckScheduler scheduler = new CheckScheduler(new RecordingNotifier(), new InMemoryStateStore(), executor);
		CheckDefinition valid = new CheckDefinition("web", CheckType.HTTP, "http://127.0.0.1:1/", 3600, 3);
		CheckDefinition invalid = new CheckDefinition("rota", CheckType.HTTP, "ftp://nas/", 3600, 3);

		try {
			assertThatIllegalArgumentException().isThrownBy(() -> scheduler.start(List.of(valid, invalid), Map.of()));

			assertThat(executor.getTaskCount()).as("checks programados").isZero();
		} finally {
			executor.shutdownNow();
		}
	}
}
