package dev.luisbretones.vigia.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.dao.IncorrectUpdateSemanticsDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.report.ReportFacts;
import dev.luisbretones.vigia.report.ReportStore;

/** Lo que el informe semanal lee y apunta en PostgreSQL. */
public final class JdbcReportStore implements ReportStore {

	private final JdbcTemplate jdbc;

	public JdbcReportStore(DataSource dataSource) {
		this.jdbc = new JdbcTemplate(dataSource);
	}

	@Override
	public Instant lastSlot() {
		return jdbc.queryForObject("SELECT last_slot FROM weekly_report",
				(row, n) -> row.getObject(1, OffsetDateTime.class).toInstant());
	}

	@Override
	public void saveSlot(Instant slot) {
		if (jdbc.update("UPDATE weekly_report SET last_slot = ?", utc(slot)) != 1) {
			throw new IncorrectUpdateSemanticsDataAccessException("weekly_report no tiene su fila");
		}
	}

	@Override
	public ReportFacts facts(List<String> jobIds, Instant since) {
		Object[] ids = jobIds.toArray();
		Map<String, Integer> counts = new HashMap<>();
		jdbc.query("""
				SELECT outcome, count(*) FROM job_run r
				WHERE job_id = ANY (?) AND received_at > ? AND NOT EXISTS (
					SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id)
				GROUP BY outcome
				""", statement -> {
			statement.setArray(1, statement.getConnection().createArrayOf("text", ids));
			statement.setObject(2, utc(since));
		}, row -> {
			counts.put(row.getString(1), row.getInt(2));
		});
		Map<String, Instant> watched = new HashMap<>();
		jdbc.query("SELECT job_id, watched_since FROM job_watch WHERE NOT retired", row -> {
			watched.put(row.getString(1), row.getObject(2, OffsetDateTime.class).toInstant());
		});
		List<String> down = jdbc.queryForList("SELECT check_name FROM check_state WHERE status = 'DOWN' ORDER BY 1",
				String.class);
		return new ReportFacts(counts.getOrDefault("SUCCESS", 0), counts.getOrDefault("FAIL", 0), down, watched);
	}

	private static OffsetDateTime utc(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
