package dev.luisbretones.vigia.persistence;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;

/**
 * Ejecuciones en la tabla job_run de PostgreSQL.
 */
public final class JdbcRunStore implements RunStore {

	private final JdbcTemplate jdbc;
	private final Clock clock;

	public JdbcRunStore(DataSource dataSource, Clock clock) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.clock = clock;
	}

	@Override
	public SaveResult save(String jobId, UUID runId, RunOutcome outcome) {
		if (jobId == null || jobId.isEmpty() || runId == null || outcome == null) {
			throw new IllegalArgumentException("Faltan datos de la ejecución");
		}
		// PostgreSQL redondea a microsegundos y podría adelantar la hora: se trunca
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		// con dos envíos a la vez, la clave primaria deja entrar solo uno
		int inserted = jdbc.update("""
				INSERT INTO job_run (job_id, run_id, outcome, received_at)
				VALUES (?, ?, ?, ?)
				ON CONFLICT DO NOTHING
				""", jobId, runId, outcome.name(), OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
		if (inserted == 1) {
			return SaveResult.NEW;
		}
		String saved = jdbc.queryForObject("SELECT outcome FROM job_run WHERE job_id = ? AND run_id = ?", String.class,
				jobId, runId);
		return outcome.name().equals(saved) ? SaveResult.REPEATED_SAME : SaveResult.REPEATED_DIFFERENT;
	}

	@Override
	public Optional<Instant> lastSuccess(String jobId) {
		OffsetDateTime last = jdbc.queryForObject(
				"SELECT max(received_at) FROM job_run WHERE job_id = ? AND outcome = 'SUCCESS'",
				(row, n) -> row.getObject(1, OffsetDateTime.class), jobId);
		return Optional.ofNullable(last).map(OffsetDateTime::toInstant);
	}
}
