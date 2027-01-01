package dev.luisbretones.vigia.persistence;

import java.time.Clock;
import java.time.Duration;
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

	// desajuste de reloj que se tolera antes de dar un aviso por futuro
	private static final Duration MAX_AHEAD = Duration.ofMinutes(5);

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
		return last(jobId, RunOutcome.SUCCESS);
	}

	@Override
	public Optional<Instant> lastFailure(String jobId) {
		return last(jobId, RunOutcome.FAIL);
	}

	@Override
	public int discardFutureSuccesses(String jobId, Instant now) {
		return discardFuture(jobId, RunOutcome.SUCCESS, now);
	}

	@Override
	public int discardFutureFailures(String jobId, Instant now) {
		return discardFuture(jobId, RunOutcome.FAIL, now);
	}

	private Optional<Instant> last(String jobId, RunOutcome outcome) {
		OffsetDateTime last = jdbc.queryForObject("""
				SELECT max(received_at) FROM job_run r
				WHERE job_id = ? AND outcome = ? AND NOT EXISTS (
					SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id)
				""", (row, n) -> row.getObject(1, OffsetDateTime.class), jobId, outcome.name());
		return Optional.ofNullable(last).map(OffsetDateTime::toInstant);
	}

	private int discardFuture(String jobId, RunOutcome outcome, Instant now) {
		OffsetDateTime at = OffsetDateTime.ofInstant(now.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
		return jdbc.update("""
				INSERT INTO job_run_discarded (job_id, run_id, discarded_at)
				SELECT job_id, run_id, ? FROM job_run
				WHERE job_id = ? AND outcome = ? AND received_at > ?
				ON CONFLICT DO NOTHING
				""", at, jobId, outcome.name(), at.plus(MAX_AHEAD));
	}
}
