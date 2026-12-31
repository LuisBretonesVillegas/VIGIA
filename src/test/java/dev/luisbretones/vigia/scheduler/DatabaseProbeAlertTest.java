package dev.luisbretones.vigia.scheduler;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.persistence.JdbcDatabaseProbe;
import dev.luisbretones.vigia.support.RecordingNotifier;
import dev.luisbretones.vigia.support.TestPostgres;

import static dev.luisbretones.vigia.scheduler.DatabaseTaskTest.CAIDA;
import static dev.luisbretones.vigia.scheduler.DatabaseTaskTest.VUELTA;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * La tarea y la sonda reales contra un PostgreSQL que responde pero no deja
 * escribir.
 */
class DatabaseProbeAlertTest {

	private final RecordingNotifier notifier = new RecordingNotifier();
	private final TestPostgres database = TestPostgres.migratedDatabase();
	private final JdbcTemplate owner = new JdbcTemplate(database.owner());
	private final DatabaseTask task = new DatabaseTask(new JdbcDatabaseProbe(database.app()), notifier);

	private void passes(int count) {
		for (int i = 0; i < count; i++) {
			task.run();
		}
	}

	private void assertAnswers() {
		assertThat(new JdbcTemplate(database.app()).queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
	}

	@Test
	void sinPoderEscribirSaleUnSoloRojoALaTerceraYAlVolverUnSoloVerde() {
		passes(3);
		assertThat(notifier.attempts).isEmpty();

		owner.execute("REVOKE UPDATE (checked_at) ON database_probe FROM " + TestPostgres.APP);
		assertAnswers();
		passes(2);
		assertThat(notifier.attempts).isEmpty();
		passes(1);
		assertThat(notifier.attempts).containsExactly(CAIDA);
		passes(20);
		assertThat(notifier.attempts).containsExactly(CAIDA);

		owner.execute("GRANT UPDATE (checked_at) ON database_probe TO " + TestPostgres.APP);
		passes(20);

		assertThat(notifier.attempts).containsExactly(CAIDA, VUELTA);
		assertThat(owner.queryForObject("SELECT count(*) FROM database_probe", Integer.class)).isEqualTo(1);
	}
}
