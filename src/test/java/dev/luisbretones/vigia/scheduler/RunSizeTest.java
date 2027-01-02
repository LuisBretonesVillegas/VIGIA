package dev.luisbretones.vigia.scheduler;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.SaveResult;

import static dev.luisbretones.vigia.job.RunOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;

/** El tamaño recibido llega a la base y no cambia después. */
class RunSizeTest extends JobTaskFixture {

	private static final UUID RUN = new UUID(1, 1);

	private List<Long> sizes() {
		return new JdbcTemplate(database.owner()).queryForList("SELECT bytes FROM job_run ORDER BY run_id", Long.class);
	}

	@Test
	void seGuardaElPrimerTamanoYRepetirConOtroNoLoCambia() {
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		try {
			JobScheduler scheduler = new JobScheduler(notifier, executor);
			scheduler.watch(List.of(DUMP), new JobDeadlineCheck(runStore(), watchStore(), clock), stateStore(),
					Map.of());
			CheckinReceiver receiver = scheduler.receiver(runStore());

			assertThat(receiver.receive(ID, RUN, SUCCESS, clock.instant(), 999_999_999_999_999L))
					.isEqualTo(SaveResult.NEW);
			assertThat(receiver.receive(ID, RUN, SUCCESS, clock.instant(), 1L)).isEqualTo(SaveResult.REPEATED_SAME);
			assertThat(receiver.receive(ID, RUN, SUCCESS, clock.instant())).isEqualTo(SaveResult.REPEATED_SAME);

			assertThat(sizes()).containsExactly(999_999_999_999_999L);
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	void sinTamanoQuedaNuloYNoCero() {
		runStore().save(ID, RUN, SUCCESS, clock.instant());

		assertThat(sizes()).containsExactly((Long) null);
	}
}
