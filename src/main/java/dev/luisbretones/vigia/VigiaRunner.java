package dev.luisbretones.vigia;

import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.alert.LogNotifier;
import dev.luisbretones.vigia.alert.TelegramNotifier;
import dev.luisbretones.vigia.alertmanager.AlertmanagerClient;
import dev.luisbretones.vigia.alertmanager.Mirror;
import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.MetricsEndpoint;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.ChecksConfigLoader;
import dev.luisbretones.vigia.config.VigiaConfig;
import dev.luisbretones.vigia.heartbeat.HeartbeatClient;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.persistence.DatabaseVersion;
import dev.luisbretones.vigia.persistence.JdbcDatabaseProbe;
import dev.luisbretones.vigia.persistence.JdbcJobStateStore;
import dev.luisbretones.vigia.persistence.JdbcReportStore;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.scheduler.CheckFactory;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.scheduler.HeartbeatTask;
import dev.luisbretones.vigia.scheduler.JobScheduler;
import dev.luisbretones.vigia.scheduler.MetricsText;
import dev.luisbretones.vigia.scheduler.MirrorTask;
import dev.luisbretones.vigia.startup.DatabaseWaiter;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.StateStore;

@Component
class VigiaRunner implements ApplicationRunner, DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(VigiaRunner.class);

	private static final String METRICS_TOKEN = "vigia.metrics.token_sha256";

	private final Environment environment;
	private final Flyway flyway;
	private final DataSource dataSource;
	private CheckScheduler scheduler;
	private JobScheduler jobScheduler;
	private CheckinServer server;
	private ScheduledExecutorService heartbeats;
	private ScheduledExecutorService mirrors;
	private boolean stopped;

	VigiaRunner(Environment environment, Flyway flyway, DataSource dataSource) {
		this.environment = environment;
		this.flyway = flyway;
		this.dataSource = dataSource;
	}

	@Override
	public void run(ApplicationArguments args) {
		String configPath = environment.getProperty("vigia.config");
		if (configPath == null || configPath.isBlank()) {
			throw new IllegalStateException(
					"falta la propiedad vigia.config (ruta al checks.yml). Ejemplo: --vigia.config=/opt/vigia/checks.yml");
		}
		VigiaConfig config = ChecksConfigLoader.load(Path.of(configPath));
		Clock clock = Clock.systemUTC();
		rejectFutureSizeSince(config.jobs(), clock);
		ApiSettings api = ApiSettings.from(environment::getProperty).orElse(null);
		if (api == null && !config.jobs().isEmpty()) {
			throw new IllegalStateException("la sección 'jobs' necesita la API para que los trabajos puedan avisar:"
					+ " falta vigia.api.address, vigia.api.cert y vigia.api.key");
		}
		TokenHash metricsToken = addOn("métricas apagadas", () -> metricsToken(api, config.tokens()));
		List<CheckDefinition> definitions = config.checks();
		// lo que esperar a la base no arregla debe fallar antes de esperarla
		definitions.forEach(CheckFactory::create);
		rejectCredentialsInDatabaseUrl();
		rejectMigrationPassword();
		List<String> names = definitions.stream().map(CheckDefinition::name).toList();
		AlertNotifier notifier = buildNotifier();
		Runnable beat = HeartbeatClient.from(secretSetting("VIGIA_HEARTBEAT_URL")).orElse(null);
		Mirror mirror = addOn("espejo de Alertmanager apagado",
				() -> AlertmanagerClient.from(this::secretSetting).orElse(null));
		StateStore store = new JdbcStateStore(dataSource);
		JdbcWatchStore watchStore = new JdbcWatchStore(dataSource);
		JobStateStore jobStateStore = new JdbcJobStateStore(dataSource);
		List<String> jobIds = config.jobs().stream().map(JobDefinition::id).toList();
		Map<String, SavedState> saved = new HashMap<>();
		Map<String, JobState> savedJobs = new HashMap<>();
		new DatabaseWaiter(notifier, clock, Thread::sleep).await(() -> {
			DatabaseVersion.check(flyway);
			store.resetMissing(names);
			saved.putAll(store.loadAll());
			watchStore.retireMissing(jobIds);
			// antes de abrir la API: un fallo que llegase antes del inicio de vigilancia se
			// perdería
			jobIds.forEach(id -> watchStore.watchedSince(id, clock.instant()));
			// después de retirar: así no se carga el estado viejo de un retirado
			savedJobs.putAll(jobStateStore.loadAll());
		});
		startScheduler(notifier, store, config, saved, watchStore, jobStateStore, savedJobs, clock, api, metricsToken,
				beat, mirror);
		log.info("Vigía en marcha: {} checks y {} trabajos cargados desde {}", definitions.size(), jobIds.size(),
				configPath);
	}

	/**
	 * Lo que no es vigilar ni avisar, mal configurado, se apaga. Impedir el
	 * arranque dejaría todo sin vigilar: por ejemplo, si se borra la CA del espejo.
	 */
	private static <T> T addOn(String off, Supplier<T> settings) {
		try {
			return settings.get();
		} catch (IllegalStateException e) {
			// estos mensajes son nuestros y no llevan ningún valor
			log.error("{}: {}", off, e.getMessage());
		} catch (RuntimeException e) {
			log.error("{}: {}", off, e.getClass().getSimpleName());
		}
		return null;
	}

	/** Null si las métricas están apagadas. */
	private TokenHash metricsToken(ApiSettings api, Map<String, TokenHash> jobTokens) {
		String hash = secretSetting(METRICS_TOKEN);
		if (hash == null || hash.isBlank()) {
			return null;
		}
		if (api == null) {
			throw new IllegalStateException(
					METRICS_TOKEN + " necesita la API: falta vigia.api.address, vigia.api.cert y vigia.api.key");
		}
		TokenHash token;
		try {
			token = new TokenHash(hash);
		} catch (IllegalArgumentException e) {
			throw new IllegalStateException(METRICS_TOKEN + " no es válido. " + e.getMessage());
		}
		if (jobTokens.containsValue(token)) {
			throw new IllegalStateException(
					METRICS_TOKEN + " es el de un trabajo: las métricas necesitan su propio token");
		}
		return token;
	}

	/** Con un día futuro no se miraría ningún tamaño hasta entonces. */
	private static void rejectFutureSizeSince(List<JobDefinition> jobs, Clock clock) {
		for (JobDefinition job : jobs) {
			if (job.size() != null && job.size().from().isAfter(clock.instant())) {
				throw new IllegalStateException("trabajo `" + job.id() + "`: 'size_since' es un día futuro");
			}
		}
	}

	/**
	 * El driver no admite usuario:contraseña@servidor y escribiría la contraseña en
	 * el log. Se rechaza cualquier "@": la contraseña podría llevar un "?".
	 */
	private void rejectCredentialsInDatabaseUrl() {
		String url = environment.getProperty("spring.datasource.url", "");
		if (url.contains("@")) {
			throw new IllegalStateException("VIGIA_DB_URL no puede llevar usuario ni contraseña:"
					+ " van en VIGIA_DB_USER y VIGIA_DB_PASSWORD");
		}
	}

	/** El proceso que vigila no debe tener la clave que cambia las tablas. */
	private void rejectMigrationPassword() {
		boolean present;
		try {
			String password = environment.getProperty("VIGIA_DB_MIGRATION_PASSWORD");
			present = password != null && !password.isBlank();
		} catch (IllegalArgumentException e) {
			// contiene "${": está definida. Sin la causa: su mensaje lleva el valor
			present = true;
		}
		if (present) {
			throw new IllegalStateException("VIGIA_DB_MIGRATION_PASSWORD no puede estar en el entorno de Vigía:"
					+ " quítala de /etc/vigia/env. Va solo en /etc/vigia/migrate.env");
		}
	}

	private synchronized void startScheduler(AlertNotifier notifier, StateStore store, VigiaConfig config,
			Map<String, SavedState> saved, JdbcWatchStore watchStore, JobStateStore jobStateStore,
			Map<String, JobState> savedJobs, Clock clock, ApiSettings api, TokenHash metricsToken, Runnable beat,
			Mirror mirror) {
		// destroy() llega desde otro hilo, quizá mientras se esperaba a la base
		if (stopped) {
			throw new IllegalStateException("Vigía se ha parado antes de empezar a vigilar");
		}
		// un hilo por check: uno que espera a Telegram no frena a los demás
		int threads = Math.max(1, config.checks().size());
		scheduler = new CheckScheduler(notifier, store, Executors.newScheduledThreadPool(threads));
		scheduler.start(config.checks(), saved);
		// en un hilo propio: una base colgada no frena los checks, ni al revés
		scheduler.watchDatabase(new JdbcDatabaseProbe(dataSource), Executors.newSingleThreadScheduledExecutor());
		jobScheduler = new JobScheduler(notifier, Executors.newSingleThreadScheduledExecutor());
		jobScheduler.start(watchStore);
		RunStore runStore = new JdbcRunStore(dataSource, clock);
		jobScheduler.watch(config.jobs(), new JobDeadlineCheck(runStore, watchStore, clock), jobStateStore, savedJobs);
		jobScheduler.report(new JdbcReportStore(dataSource), clock, Executors.newSingleThreadScheduledExecutor());
		if (api != null) {
			MetricsEndpoint metrics = metricsToken == null
					? null
					: new MetricsEndpoint(metricsToken, new MetricsText(scheduler, jobScheduler));
			server = new CheckinServer(api, config.tokens(), jobScheduler.receiver(runStore), clock, metrics);
			jobScheduler.keepOpen(server::open);
		}
		if (beat != null) {
			// al final, con todas las tareas ya programadas, y en su propio hilo
			heartbeats = Executors.newSingleThreadScheduledExecutor();
			heartbeats.scheduleWithFixedDelay(new HeartbeatTask(scheduler, jobScheduler, beat), 0, 1, TimeUnit.MINUTES);
		}
		if (mirror != null) {
			// también en su propio hilo: colgado, no frena nada
			mirrors = Executors.newSingleThreadScheduledExecutor();
			MirrorTask task = new MirrorTask(scheduler, jobScheduler,
					retired(saved.keySet(), config.checks().stream().map(CheckDefinition::name).toList()),
					retired(savedJobs.keySet(), config.jobs().stream().map(JobDefinition::id).toList()), mirror, clock);
			mirrors.scheduleWithFixedDelay(task, 0, 1, TimeUnit.MINUTES);
		}
	}

	/** Lo que la base recuerda y ya no está en el YAML. */
	private static Set<String> retired(Set<String> saved, List<String> declared) {
		Set<String> retired = new HashSet<>(saved);
		declared.forEach(retired::remove);
		return retired;
	}

	@Override
	public synchronized void destroy() {
		stopped = true;
		if (heartbeats != null) {
			heartbeats.shutdownNow();
		}
		if (mirrors != null) {
			mirrors.shutdownNow();
		}
		// primero: un aviso que esté entrando termina de guardarse
		if (server != null) {
			server.stop();
		}
		if (scheduler != null) {
			scheduler.stop();
		}
		if (jobScheduler != null) {
			jobScheduler.stop();
		}
	}

	private AlertNotifier buildNotifier() {
		String token = secretSetting("VIGIA_TG_TOKEN");
		String chatId = secretSetting("VIGIA_TG_CHAT");
		if (token == null || token.isBlank() || chatId == null || chatId.isBlank()) {
			log.warn("VIGIA_TG_TOKEN/VIGIA_TG_CHAT sin definir: las alertas solo saldrán por el log");
			return new LogNotifier();
		}
		return new TelegramNotifier(token, chatId);
	}

	/** Spring toma "${" por una referencia y enseña el valor si no la resuelve. */
	private String secretSetting(String name) {
		try {
			return environment.getProperty(name);
		} catch (IllegalArgumentException e) {
			// sin la causa: su mensaje lleva el valor
			throw new IllegalStateException(name + " no es válido: contiene \"${\"");
		}
	}
}
