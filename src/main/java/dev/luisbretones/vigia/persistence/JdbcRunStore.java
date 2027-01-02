package dev.luisbretones.vigia.persistence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;

/**
 * Ejecuciones en la tabla job_run de PostgreSQL.
 */
public final class JdbcRunStore implements RunStore {

	private static final Logger log = LoggerFactory.getLogger(JdbcRunStore.class);
	// desajuste de reloj que se tolera antes de dar un aviso por futuro
	private static final Duration MAX_AHEAD = Duration.ofMinutes(5);

	private final JdbcTemplate jdbc;
	private final Clock clock;

	public JdbcRunStore(DataSource dataSource, Clock clock) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.clock = clock;
	}

	@Override
	public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
		return save(jobId, runId, outcome, finishedAt, null);
	}

	@Override
	public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
		if (jobId == null || jobId.isEmpty() || runId == null || outcome == null) {
			throw new IllegalArgumentException("Faltan datos de la ejecución");
		}
		// PostgreSQL redondea a microsegundos y podría adelantar la hora: se trunca
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		OffsetDateTime finished = finishedAt == null ? null : OffsetDateTime.ofInstant(finishedAt, ZoneOffset.UTC);
		// una sola sentencia: la que llega tarde nunca queda contando. Con dos envíos a
		// la vez, la clave primaria deja entrar solo uno
		List<Integer> counts = jdbc.queryForObject("""
				WITH saved AS (
					INSERT INTO job_run (job_id, run_id, outcome, received_at, finished_at, bytes)
					VALUES (?, ?, ?, ?, ?, ?)
					ON CONFLICT DO NOTHING
					RETURNING *),
				late AS (
					INSERT INTO job_run_discarded (job_id, run_id, discarded_at)
					SELECT job_id, run_id, received_at FROM saved s
					WHERE EXISTS (
						SELECT 1 FROM job_run r
						WHERE r.job_id = s.job_id AND r.outcome <> s.outcome
						AND (r.finished_at > s.finished_at OR r.finished_at = s.finished_at AND s.outcome = 'SUCCESS')
						AND NOT EXISTS (
							SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id))
					RETURNING 1)
				SELECT (SELECT count(*) FROM saved), (SELECT count(*) FROM late)
				""", (row, n) -> List.of(row.getInt(1), row.getInt(2)), jobId, runId, outcome.name(),
				OffsetDateTime.ofInstant(now, ZoneOffset.UTC), finished, bytes);
		if (counts.get(0) == 1) {
			if (counts.get(1) == 1) {
				log.warn("trabajo {}: un {} ha llegado fuera de orden y no cuenta, otra ejecución terminó después",
						JobDefinition.isValidId(jobId) ? jobId : "(id no válido)", outcome);
			}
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

	@Override
	public void saveStart(String jobId, UUID runId) {
		if (jobId == null || jobId.isEmpty() || runId == null) {
			throw new IllegalArgumentException("Faltan datos del inicio");
		}
		jdbc.update("INSERT INTO job_start (job_id, run_id, received_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
				jobId, runId, micros(clock.instant()));
	}

	@Override
	public Optional<Instant> openStart(String jobId, Instant since, Instant now) {
		List<OffsetDateTime> open = jdbc.query("""
				WITH last AS (
					SELECT * FROM job_start
					WHERE job_id = ? AND received_at > ? AND received_at <= ?
					ORDER BY received_at DESC, run_id LIMIT 1)
				SELECT received_at FROM last s
				WHERE NOT EXISTS (
					SELECT 1 FROM job_run r WHERE r.job_id = s.job_id AND (r.run_id = s.run_id
					OR r.outcome = 'SUCCESS' AND r.received_at > s.received_at AND NOT EXISTS (
						SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id)))
				""", (row, n) -> row.getObject(1, OffsetDateTime.class), jobId, micros(since),
				micros(now).plus(MAX_AHEAD));
		return open.stream().findFirst().map(OffsetDateTime::toInstant);
	}

	/**
	 * PostgreSQL redondea a microsegundos y podría adelantar la hora: se trunca.
	 */
	private static OffsetDateTime micros(Instant instant) {
		return OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
	}

	@Override
	public List<Long> sizes(String jobId, Instant from, Instant until) {
		return jdbc.query("""
				SELECT bytes FROM job_run r
				WHERE job_id = ? AND outcome = 'SUCCESS' AND received_at >= ? AND received_at <= ? AND NOT EXISTS (
					SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id)
				ORDER BY received_at, run_id
				""", (row, n) -> row.getObject(1, Long.class), jobId, micros(from), micros(until));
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
