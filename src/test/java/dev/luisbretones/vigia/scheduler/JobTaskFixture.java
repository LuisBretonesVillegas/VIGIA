package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.JobWatchStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.RecordingNotifier;
import dev.luisbretones.vigia.support.TestPostgres;

/**
 * Un trabajo vigilado contra PostgreSQL. El reloj va en UTC: las horas de los
 * mensajes tienen que salir en la de Madrid de todos modos.
 */
abstract class JobTaskFixture {

	static final String ID = "dump-documentos";
	static final JobDefinition DUMP = job(ID, "0 2 * * *", 2);
	static final Instant VISTO = at("2027-06-10T00:20:00+02:00");
	static final Instant PLAZO = at("2027-06-10T04:00:00+02:00");

	final RecordingNotifier notifier = new RecordingNotifier();
	final MutableClock clock = new MutableClock(VISTO, ZoneOffset.UTC);
	TestPostgres database;
	private long runs;

	@BeforeEach
	void crearBase() {
		database = TestPostgres.migratedDatabase();
	}

	static Instant at(String madrid) {
		return OffsetDateTime.parse(madrid).toInstant();
	}

	static JobDefinition job(String id, String cron, int graceHours) {
		return new JobDefinition(id, JobSchedule.parse(cron, Duration.ofHours(graceHours)));
	}

	static String caida(String id, String plazo) {
		return "🔴 " + id + ": no ha llegado el aviso de que terminó bien. Plazo: " + plazo;
	}

	static String caida(String plazo) {
		return caida(ID, plazo);
	}

	static String fallo(String hora) {
		return "🔴 " + ID + ": ha avisado de que falló (" + hora + ")";
	}

	static String recuperado(String plazo) {
		return "🟢 " + ID + " se ha recuperado. Próximo plazo: " + plazo;
	}

	RunStore runStore() {
		return new JdbcRunStore(database.app(), clock);
	}

	JobWatchStore watchStore() {
		return new JdbcWatchStore(database.app());
	}

	JobStateStore stateStore() {
		return new JdbcJobStateStore(database.app());
	}

	/** Objetos nuevos con lo guardado en la base, como tras un arranque. */
	JobTask arranque(JobDefinition job, RunStore runStore, JobStateStore store, AlertNotifier target) {
		JobState saved = new JdbcJobStateStore(database.app()).loadAll().getOrDefault(job.id(),
				new JobState(ServiceStatus.UP, null, null));
		return new JobTask(job, new JobDeadlineCheck(runStore, watchStore(), clock), saved, target, store);
	}

	JobTask arranque(JobDefinition job) {
		return arranque(job, runStore(), stateStore(), notifier);
	}

	JobTask arranque() {
		return arranque(DUMP);
	}

	void go(Instant now) {
		clock.advance(Duration.between(clock.instant(), now));
	}

	void pasadaEn(JobTask task, String madrid) {
		go(at(madrid));
		task.run();
	}

	/** Un éxito recibido a esa hora, aunque el reloj de Vigía marque otra. */
	void successAt(String jobId, String madrid) {
		new JdbcRunStore(database.app(), new MutableClock(at(madrid), ZoneOffset.UTC)).save(jobId, new UUID(0, ++runs),
				RunOutcome.SUCCESS);
	}

	void successAt(String madrid) {
		successAt(ID, madrid);
	}

	/** Un fallo recibido a esa hora, aunque el reloj de Vigía marque otra. */
	void failAt(String jobId, String madrid) {
		new JdbcRunStore(database.app(), new MutableClock(at(madrid), ZoneOffset.UTC)).save(jobId, new UUID(0, ++runs),
				RunOutcome.FAIL);
	}

	void failAt(String madrid) {
		failAt(ID, madrid);
	}

	/** Lee la fila sin pasar por JdbcJobStateStore. Null si no existe. */
	JobState row(String jobId) {
		List<JobState> rows = new JdbcTemplate(database.owner())
				.query("SELECT status, pending_alert, last_success FROM job_state WHERE job_id = ?", (rs, n) -> {
					OffsetDateTime last = rs.getObject(3, OffsetDateTime.class);
					return new JobState(ServiceStatus.valueOf(rs.getString(1)), rs.getString(2),
							last == null ? null : last.toInstant());
				}, jobId);
		return rows.isEmpty() ? null : rows.getFirst();
	}

	JobState row() {
		return row(ID);
	}

	static JobState down(String pending, String lastSuccess) {
		return new JobState(ServiceStatus.DOWN, pending, lastSuccess == null ? null : at(lastSuccess));
	}
}
