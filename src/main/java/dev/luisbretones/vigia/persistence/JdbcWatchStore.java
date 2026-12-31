package dev.luisbretones.vigia.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobWatchStore;

/** Inicio de vigilancia en la tabla job_watch de PostgreSQL. */
public final class JdbcWatchStore implements JobWatchStore {

	private final JdbcTemplate jdbc;

	public JdbcWatchStore(DataSource dataSource) {
		this.jdbc = new JdbcTemplate(dataSource);
	}

	@Override
	public Instant watchedSince(String jobId, Instant now) {
		OffsetDateTime at = OffsetDateTime.ofInstant(now.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
		// se lee primero para no escribir cuando no hay nada que cambiar
		List<Instant> valid = stored(jobId, at);
		if (!valid.isEmpty()) {
			return valid.getFirst();
		}
		// una sola sentencia: con dos llamadas a la vez no se duplica ni se pisa
		jdbc.update("""
				INSERT INTO job_watch (job_id, watched_since) VALUES (?, ?)
				ON CONFLICT (job_id) DO UPDATE SET watched_since = excluded.watched_since, retired = false
				WHERE job_watch.retired OR job_watch.watched_since > excluded.watched_since
				""", jobId, at);
		// si otra llamada se adelantó, vale lo que dejó guardado
		return jdbc.queryForObject("SELECT watched_since FROM job_watch WHERE job_id = ?",
				(row, n) -> row.getObject(1, OffsetDateTime.class), jobId).toInstant();
	}

	/** El inicio guardado, solo si sigue valiendo a esa hora. */
	private List<Instant> stored(String jobId, OffsetDateTime at) {
		return jdbc.query("SELECT watched_since FROM job_watch WHERE job_id = ? AND NOT retired AND watched_since <= ?",
				(row, n) -> row.getObject(1, OffsetDateTime.class).toInstant(), jobId, at);
	}

	@Override
	public void retireMissing(Collection<String> declaredIds) {
		// en SQL, <> ALL con un nulo no retiraría a nadie y no daría error
		if (declaredIds.stream().anyMatch(Objects::isNull)) {
			throw new IllegalArgumentException("Hay un id nulo en la lista de trabajos");
		}
		// una sola sentencia: nadie queda retirado con su estado viejo
		jdbc.update("""
				WITH newly_retired AS (
					UPDATE job_watch SET retired = true
					WHERE job_id <> ALL (?) AND NOT retired
					RETURNING job_id)
				UPDATE job_state SET status = 'UP', pending_alert = NULL, last_success = NULL, updated_at = now()
				FROM newly_retired WHERE job_state.job_id = newly_retired.job_id
				""", statement -> statement.setArray(1,
				statement.getConnection().createArrayOf("text", declaredIds.toArray())));
	}
}
