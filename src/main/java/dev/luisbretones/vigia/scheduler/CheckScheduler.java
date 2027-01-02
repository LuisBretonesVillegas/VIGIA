package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.Check;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;

/**
 * Programa cada check con su propio intervalo, y aparte el vigilante de la
 * base. Los hilos de los executors no son daemon, así que mantienen vivo el
 * proceso tras arrancar Spring.
 */
public final class CheckScheduler {

	private static final int DATABASE_INTERVAL_SECONDS = 30;
	// cuánto pueden callar sin que se pare el latido
	private static final Duration CHECK_MARGIN = Duration.ofMinutes(5);
	private static final Duration DATABASE_SILENCE = Duration.ofMinutes(2);
	private static final SavedState NEVER_SAVED = new SavedState(ServiceStatus.UP, null);

	// como con dos hilos: más a la vez dejarían sin conexión a la sonda y a los
	// trabajos, y tras un reinicio se repetirían más avisos
	private static final int ALERTING_AT_ONCE = 2;

	private final AlertNotifier notifier;
	private final StateStore store;
	private final ScheduledExecutorService executor;
	private final Function<CheckDefinition, Check> checkFactory;
	private ScheduledExecutorService databaseExecutor;
	private final List<Vital> checks = new ArrayList<>();
	private Vital database;

	public CheckScheduler(AlertNotifier notifier, StateStore store, ScheduledExecutorService executor) {
		this(notifier, store, executor, CheckFactory::create);
	}

	CheckScheduler(AlertNotifier notifier, StateStore store, ScheduledExecutorService executor,
			Function<CheckDefinition, Check> checkFactory) {
		this.notifier = notifier;
		this.store = store;
		this.executor = executor;
		this.checkFactory = checkFactory;
	}

	/**
	 * Cada check sigue donde lo dejó según {@code saved}; sin estado guardado
	 * empieza en UP.
	 */
	public void start(List<CheckDefinition> definitions, Map<String, SavedState> saved) {
		Semaphore turns = new Semaphore(ALERTING_AT_ONCE, true);
		// primero se crean todas: si una falla, no queda ninguna programada
		Map<CheckDefinition, MonitorTask> tasks = new LinkedHashMap<>();
		for (CheckDefinition definition : definitions) {
			SavedState state = saved.getOrDefault(definition.name(), NEVER_SAVED);
			tasks.put(definition,
					new MonitorTask(definition, checkFactory.apply(definition),
							new ServiceStateMachine(definition.failuresBeforeAlert(), state.status()), notifier, store,
							state.pendingAlert(), turns));
		}
		// el intervalo cuenta desde que acaba cada check: tras un bloqueo largo, los
		// atrasados no salen de golpe ni toman un parpadeo por una caída
		tasks.forEach((definition, task) -> {
			checks.add(new Vital(task, Duration.ofSeconds(definition.intervalSeconds()).plus(CHECK_MARGIN)));
			executor.scheduleWithFixedDelay(task, 0, definition.intervalSeconds(), TimeUnit.SECONDS);
		});
	}

	/** Vigila la base en su propio executor. Se llama después de start(). */
	public void watchDatabase(Runnable probe, ScheduledExecutorService databaseExecutor) {
		this.databaseExecutor = databaseExecutor;
		DatabaseTask task = new DatabaseTask(probe, notifier);
		database = new Vital(task, DATABASE_SILENCE);
		databaseExecutor.scheduleWithFixedDelay(task, 0, DATABASE_INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	public void stop() {
		executor.shutdownNow();
		if (databaseExecutor != null) {
			databaseExecutor.shutdownNow();
		}
	}

	/** Lo que tiene que seguir en marcha para que Vigía dé señales de vida. */
	List<Vital> vitals() {
		List<Vital> all = new ArrayList<>(checks);
		if (database != null) {
			all.add(database);
		}
		return all;
	}

	/** Los checks, en el orden del YAML. */
	List<Vital> checks() {
		return List.copyOf(checks);
	}

	/** Null hasta que se llama a watchDatabase(). */
	Vital database() {
		return database;
	}
}
