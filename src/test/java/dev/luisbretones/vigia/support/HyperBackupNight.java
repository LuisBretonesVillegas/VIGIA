package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.config.ChecksConfigLoader;
import dev.luisbretones.vigia.config.VigiaConfig;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.scheduler.JobScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * El NAS y una Vigía con su API, su base, sus plazos y sus alertas de verdad.
 * Los dos relojes y el arranque del NAS los mueve la prueba. Las fechas y los
 * números del registro son inventados.
 */
public abstract class HyperBackupNight {

	protected static final String ID = "hyperbackup-nas1";
	protected static final String TOKEN = "a1".repeat(32);
	protected static final String TASK = "[WebDAV][Hetzner offsite]";
	protected static final int NOT_REPORTED = 2;
	protected static final int BUSY = 75;

	protected static final String STARTED = line("info", "Backup task started.");
	protected static final String GOOD = line("info",
			"Backup task finished successfully. [1204 files scanned] [1204 files unchanged]");
	protected static final String EXCEPTION = line("err", "Exception occurred while backing up data. "
			+ "(Failed to resolve the destination address. Please check the DNS setting is correct.)");
	protected static final String FAILED = line("err", "Failed to run backup task.");
	// inventada: no hay ninguna integridad mala en el registro
	protected static final String BAD_INTEGRITY = line("err", "Backup integrity check is finished. Errors were found.");

	@TempDir
	protected Path tempDir;

	protected final RecordingNotifier notifier = new RecordingNotifier();
	// las 03:40 en Madrid
	protected final MutableClock clock = new MutableClock(Instant.parse("2027-01-10T02:40:00Z"), ZoneOffset.UTC);
	// cuánto adelanta el reloj del NAS al de Vigía
	protected Duration skew = Duration.ZERO;
	protected TestPostgres database;
	protected ApiSettings api;
	protected VigiaConfig config;
	protected HyperBackupHost nas;
	protected CheckinServer server;
	private ManualExecutor executor;

	/** Ejecuta las tareas periódicas cuando lo pide la prueba. */
	private static final class ManualExecutor extends ScheduledThreadPoolExecutor {

		private final List<Runnable> tasks = new ArrayList<>();

		private ManualExecutor() {
			super(1);
		}

		@Override
		public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long first, long delay, TimeUnit unit) {
			tasks.add(task);
			return null;
		}
	}

	private static String line(String level, String message) {
		return level + "\t2026/12/01 03:38:12\tusuario\t" + TASK + " " + message + "\n";
	}

	@BeforeEach
	void preparar() throws Exception {
		database = TestPostgres.migratedDatabase();
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		nas = new HyperBackupHost(Files.createDirectory(tempDir.resolve("nas")), ID, port, TOKEN,
				certificate.certPem());
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		api = ApiSettings.from(properties::get).orElseThrow();
		config = ChecksConfigLoader.load(Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: gateway
				    type: ping
				    target: 127.0.0.1
				    interval_seconds: 3600
				    failures_before_alert: 3
				jobs:
				  - id: %s
				    schedule: "30 3 * * *"
				    grace: PT12H
				    token_sha256: "%s"
				""".formatted(ID, ApiClient.sha256(TOKEN))));
		startVigia();
		nas.setClock(clock.instant());
		nas.append(STARTED + FAILED + STARTED + GOOD + STARTED);
		assertThat(nas.run(ID, TASK).exit()).isZero();
	}

	@AfterEach
	void parar() throws IOException {
		nas.holdSending(false);
		stopVigia();
	}

	/** Como VigiaRunner, con el reloj y las pasadas en manos de la prueba. */
	protected void startVigia() {
		JdbcRunStore runs = new JdbcRunStore(database.app(), clock);
		JdbcWatchStore watches = new JdbcWatchStore(database.app());
		JdbcJobStateStore states = new JdbcJobStateStore(database.app());
		watches.watchedSince(ID, clock.instant());
		executor = new ManualExecutor();
		JobScheduler scheduler = new JobScheduler(notifier, executor);
		scheduler.watch(config.jobs(), new JobDeadlineCheck(runs, watches, clock), states, states.loadAll());
		server = new CheckinServer(api, config.tokens(), scheduler.receiver(runs), clock);
		server.open();
	}

	protected void stopVigia() {
		if (server != null) {
			server.stop();
			executor.shutdownNow();
			server = null;
		}
	}

	protected void vigiaPass() {
		if (server != null) {
			executor.tasks.forEach(Runnable::run);
		}
	}

	protected void time(Duration passed) throws IOException {
		clock.advance(passed);
		nas.pass(passed.toSeconds());
		nas.setClock(clock.instant().plus(skew));
	}

	/** Cinco minutos después: aparecen las líneas, pasa el script y pasa Vigía. */
	protected HyperBackupHost.Result pass(String lines, int exit) throws Exception {
		time(Duration.ofMinutes(5));
		nas.append(lines);
		HyperBackupHost.Result result = nas.run(ID, TASK);
		assertThat(result.exit()).as(result.output()).isEqualTo(exit);
		vigiaPass();
		return result;
	}

	/** Pasa el tiempo con el script en marcha y sin nada nuevo en el registro. */
	protected void quiet(Duration duration, int exit) throws Exception {
		for (long minutes = 0; minutes < duration.toMinutes(); minutes += 5) {
			pass("", exit);
		}
	}

	protected void onlyAlerts(String... starts) {
		assertThat(notifier.delivered).hasSize(starts.length);
		for (int i = 0; i < starts.length; i++) {
			assertThat(notifier.delivered.get(i)).startsWith(starts[i] + " " + ID);
		}
	}

	/** Los resultados que cuentan para Vigía, en orden de llegada. */
	protected List<String> counted() {
		return new JdbcTemplate(database.owner()).queryForList("""
				SELECT outcome FROM job_run r WHERE NOT EXISTS (
					SELECT 1 FROM job_run_discarded d WHERE d.job_id = r.job_id AND d.run_id = r.run_id)
				ORDER BY received_at""", String.class);
	}

}
