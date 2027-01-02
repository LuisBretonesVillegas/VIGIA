package dev.luisbretones.vigia.regression;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SizeLimit;
import dev.luisbretones.vigia.job.SizeReading;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un trabajo retirado y repuesto empieza de cero. Se juzgaba el tamaño de su
 * última copia de antes, y repetía un 🔴 que ya había salido.
 */
class RewatchedJobIgnoresOldSizesTest {

	private static final Instant START = Instant.parse("2027-06-10T00:10:00Z");
	private static final JobDefinition DUMP = new JobDefinition("dump",
			JobSchedule.parse("0 2 * * *", Duration.ofHours(2)), null, new SizeLimit(50, null));

	private final TestPostgres database = TestPostgres.migratedDatabase();
	private final JdbcWatchStore watches = new JdbcWatchStore(database.app());
	private final MutableClock clock = new MutableClock(START.minusSeconds(60), ZoneOffset.UTC);
	private final JdbcRunStore runs = new JdbcRunStore(database.app(), clock);
	private final JobDeadlineCheck check = new JobDeadlineCheck(runs, watches, clock);
	private int copies;

	private void copyAfter(Duration time, long bytes) {
		clock.advance(time);
		runs.save("dump", new UUID(1, ++copies), RunOutcome.SUCCESS, clock.instant(), bytes);
	}

	@Test
	void niJuzgaNiUsaComoReferenciaLasCopiasDeAntes() {
		check.read(DUMP);
		for (int i = 0; i < 5; i++) {
			copyAfter(Duration.ofMinutes(1), 1000);
		}
		copyAfter(Duration.ofMinutes(1), 1);
		assertThat(check.read(DUMP).size().tooSmall()).as("el 🔴 de antes").isTrue();

		watches.retireMissing(List.of());
		clock.advance(Duration.ofHours(1));
		assertThat(check.read(DUMP).size()).as("repuesto, sin copias nuevas").isNull();

		copyAfter(Duration.ofMinutes(1), 1);
		assertThat(check.read(DUMP).size()).isEqualTo(new SizeReading(1, 0, 0, 0));
	}
}
