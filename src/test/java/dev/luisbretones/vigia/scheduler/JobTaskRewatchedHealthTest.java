package dev.luisbretones.vigia.scheduler;

import java.time.*;
import java.util.*;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.job.*;
import dev.luisbretones.vigia.persistence.*;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Con la base de verdad: falla, se quita del YAML, se repone. */
class JobTaskRewatchedHealthTest {

	@Test
	void repuestoTrasUnFalloNoEstaBien() {
		TestPostgres database = TestPostgres.migratedDatabase();
		MutableClock clock = new MutableClock(Instant.parse("2027-01-09T10:00:00Z"), ZoneOffset.UTC);
		JdbcRunStore runs = new JdbcRunStore(database.app(), clock);
		JdbcWatchStore watches = new JdbcWatchStore(database.app());
		JdbcJobStateStore states = new JdbcJobStateStore(database.app());
		JobDefinition job = new JobDefinition("dump", JobSchedule.parse("0 2 * * *", Duration.ofHours(2)), null, null);
		List<String> sent = new ArrayList<>();
		watches.watchedSince("dump", clock.instant());
		clock.advance(Duration.ofHours(15));
		clock.advance(Duration.ofMinutes(5));
		runs.save("dump", UUID.randomUUID(), RunOutcome.SUCCESS, null);
		clock.advance(Duration.ofHours(8));
		runs.save("dump", UUID.randomUUID(), RunOutcome.FAIL, null);
		clock.advance(Duration.ofMinutes(1));
		assertThat(pass(job, runs, watches, states, clock, sent)).isEqualTo(Health.DOWN);
		watches.retireMissing(List.of());
		clock.advance(Duration.ofMinutes(1));
		Health health = pass(job, runs, watches, states, clock, sent);
		assertThat(health).as("repuesto, la última ejecución falló").isNotEqualTo(Health.GOOD);
	}

	private Health pass(JobDefinition job, JdbcRunStore runs, JdbcWatchStore watches, JdbcJobStateStore states,
			Clock clock, List<String> sent) {
		JobTask task = new JobTask(job, new JobDeadlineCheck(runs, watches, clock),
				states.loadAll().getOrDefault("dump", new JobState(ServiceStatus.UP, null, null)), sent::add, states);
		task.run();
		return task.lastHealth(System.nanoTime(), Duration.ofMinutes(5));
	}
}
