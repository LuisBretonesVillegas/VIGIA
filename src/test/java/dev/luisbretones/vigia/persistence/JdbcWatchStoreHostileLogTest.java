package dev.luisbretones.vigia.persistence;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class JdbcWatchStoreHostileLogTest {

	@Test
	void unIdGuardadoQueNoEsValidoNoSeCopiaAlLogAlRetirarlo(CapturedOutput output) {
		TestPostgres database = TestPostgres.migratedDatabase();
		JdbcWatchStore store = new JdbcWatchStore(database.app());
		store.watchedSince("dump", Instant.parse("2001-06-10T00:20:00Z"));
		new JdbcTemplate(database.owner()).update("INSERT INTO job_watch (job_id, watched_since) VALUES (?, now())",
				"x\nERROR linea-falsificada");

		store.retireMissing(List.of());

		assertThat(output.getAll()).contains("dump").doesNotContain("linea-falsificada");
		assertThat(output.getAll().lines().filter(l -> l.contains("trabajo retirado"))).hasSize(2);
		assertThat(new JdbcTemplate(database.owner()).queryForList("SELECT retired FROM job_watch", Boolean.class))
				.containsExactly(true, true);
	}
}
