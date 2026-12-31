package dev.luisbretones.vigia.job;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

class JobReadingTest {

	private static final Instant VISTO = Instant.parse("2027-06-09T22:20:00Z");
	private static final Instant PLAZO = Instant.parse("2027-06-10T02:00:00Z");
	private static final JobDefinition DUMP = new JobDefinition("dump",
			JobSchedule.parse("0 2 * * *", Duration.ofHours(2)));

	private TestPostgres database;
	private final List<String> calls = new ArrayList<>();

	@BeforeEach
	void preparar() {
		database = TestPostgres.migratedDatabase();
	}

	private static JdbcRunStore runs(TestPostgres database, Instant now) {
		return new JdbcRunStore(database.app(), new MutableClock(now, ZoneOffset.UTC));
	}

	private void successAt(Instant received, long run) {
		runs(database, received).save("dump", new UUID(0, run), RunOutcome.SUCCESS);
	}

	private JobDeadlineCheck check(Instant now) {
		JdbcRunStore real = runs(database, now);
		RunStore recording = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome) {
				return real.save(jobId, runId, outcome);
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				calls.add("lastSuccess");
				return real.lastSuccess(jobId);
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant at) {
				calls.add("discard");
				return real.discardFutureSuccesses(jobId, at);
			}
		};
		return new JobDeadlineCheck(recording, new JdbcWatchStore(database.app()),
				new MutableClock(now, ZoneOffset.UTC));
	}

	@Test
	void sinExitosDaElVeredictoYNingunExito() {
		assertThat(check(VISTO).read(DUMP)).isEqualTo(new JobReading(new JobVerdict(false, PLAZO), Optional.empty()));
	}

	@Test
	void unExitoAnteriorAlInicioDeVigilanciaTambienSeDevuelve() {
		Instant antiguo = Instant.parse("2027-03-01T01:10:00Z");
		successAt(antiguo, 1);

		assertThat(check(VISTO).read(DUMP))
				.isEqualTo(new JobReading(new JobVerdict(false, PLAZO), Optional.of(antiguo)));
	}

	@Test
	void elExitoFuturoSeDescartaAntesDeLeerYSeLeeUnaSolaVez() {
		Instant valido = Instant.parse("2027-06-09T00:10:00Z");
		successAt(valido, 1);
		successAt(Instant.parse("2027-07-01T00:10:00Z"), 2);

		JobReading reading = check(VISTO).read(DUMP);

		assertThat(reading).isEqualTo(new JobReading(new JobVerdict(false, PLAZO), Optional.of(valido)));
		assertThat(calls).containsExactly("discard", "lastSuccess");
	}
}
