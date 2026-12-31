package dev.luisbretones.vigia.persistence;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.state.ServiceStatus;

/** Estado de los trabajos en la tabla job_state de PostgreSQL. */
public final class JdbcJobStateStore implements JobStateStore {

	private final JdbcTemplate jdbc;

	public JdbcJobStateStore(DataSource dataSource) {
		this.jdbc = new JdbcTemplate(dataSource);
	}

	@Override
	public Map<String, JobState> loadAll() {
		Map<String, JobState> states = new HashMap<>();
		jdbc.query("SELECT job_id, status, pending_alert, last_success FROM job_state", row -> {
			OffsetDateTime last = row.getObject("last_success", OffsetDateTime.class);
			states.put(row.getString("job_id"), new JobState(ServiceStatus.valueOf(row.getString("status")),
					row.getString("pending_alert"), last == null ? null : last.toInstant()));
		});
		return states;
	}

	@Override
	public void save(String jobId, JobState state) {
		OffsetDateTime last = state.lastSuccess() == null
				? null
				: OffsetDateTime.ofInstant(state.lastSuccess(), ZoneOffset.UTC);
		jdbc.update("""
				INSERT INTO job_state (job_id, status, pending_alert, last_success, updated_at)
				VALUES (?, ?, ?, ?, now())
				ON CONFLICT (job_id) DO UPDATE
				SET status = excluded.status, pending_alert = excluded.pending_alert,
					last_success = excluded.last_success, updated_at = excluded.updated_at
				""", jobId, state.status().name(), state.pendingAlert(), last);
	}
}
