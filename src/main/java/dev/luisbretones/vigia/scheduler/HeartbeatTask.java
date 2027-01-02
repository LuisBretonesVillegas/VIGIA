package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

/**
 * Da señales de vida a un servicio externo, pero solo si Vigía está vigilando.
 * Cuenta pasadas terminadas bien y no hilos vivos: uno colgado también vive. El
 * tiempo es monótono, como en {@link JobRound}.
 */
public final class HeartbeatTask implements Runnable {

	private static final Logger log = LoggerFactory.getLogger(HeartbeatTask.class);
	// con menos, un bucle de reinicios parecería salud
	private static final Duration WARM_UP = Duration.ofMinutes(3);
	private static final Duration MAX_UNDELIVERED = Duration.ofMinutes(30);
	private static final String BEATING = "latido enviado";

	private final List<Watched> watched = new ArrayList<>();
	private final Runnable beat;
	private final LongSupplier nanoTime;
	private final long start;
	private String lastOutcome;

	/** Lo último que se ha visto de una tarea. */
	private static final class Watched {
		private final Vital vital;
		private long passes;
		private long progressAt;
		private boolean undelivered;
		private long undeliveredSince;

		Watched(Vital vital, long now) {
			this.vital = vital;
			this.progressAt = now;
		}
	}

	/** Se llama con todas las tareas ya programadas. */
	public HeartbeatTask(CheckScheduler checks, JobScheduler jobs, Runnable beat) {
		this(both(checks.vitals(), jobs.vitals()), beat, System::nanoTime);
	}

	HeartbeatTask(List<Vital> vitals, Runnable beat, LongSupplier nanoTime) {
		this.beat = beat;
		this.nanoTime = nanoTime;
		this.start = nanoTime.getAsLong();
		vitals.forEach(vital -> watched.add(new Watched(vital, start)));
	}

	private static List<Vital> both(List<Vital> checks, List<Vital> jobs) {
		List<Vital> all = new ArrayList<>(checks);
		all.addAll(jobs);
		return all;
	}

	@Override
	public void run() {
		try {
			String problem = problem(nanoTime.getAsLong());
			if (problem == null) {
				problem = beat();
			}
			String outcome = problem == null ? BEATING : problem;
			// una línea por cambio y no por minuto
			if (!Objects.equals(outcome, lastOutcome)) {
				lastOutcome = outcome;
				boolean fine = problem == null;
				AlertingTask.logSafely(() -> log.atLevel(fine ? Level.INFO : Level.WARN)
						.log(fine ? outcome : "sin latido: " + outcome));
			}
		} catch (Throwable e) {
			// si escapara, la tarea no volvería a ejecutarse
			AlertingTask.logSafely(() -> log.error("sin latido: fallo interno ({})", AlertingTask.typeOf(e)));
		}
	}

	/** Por qué no se ha podido enviar; null si ha salido. */
	private String beat() {
		try {
			beat.run();
			return null;
		} catch (IllegalStateException e) {
			// los mensajes de HeartbeatClient son nuestros y no llevan la dirección
			return e.getMessage();
		} catch (RuntimeException e) {
			return AlertingTask.typeOf(e);
		}
	}

	/** Por qué no se puede decir que Vigía vigila; null si vigila. */
	private String problem(long now) {
		// primero se miran todas: si no, una parada escondería cuánto llevan las demás
		for (Watched each : watched) {
			look(each, now);
		}
		if (now - start < WARM_UP.toNanos()) {
			return "Vigía acaba de arrancar";
		}
		for (Watched each : watched) {
			AlertingTask task = each.vital.task();
			if (each.passes == 0 || now - each.progressAt > each.vital.maxSilence().toNanos()) {
				return "'" + AlertText.forLog(task.name()) + "' no termina bien ninguna pasada";
			}
			if (each.undelivered && now - each.undeliveredSince > MAX_UNDELIVERED.toNanos()) {
				return "'" + AlertText.forLog(task.name()) + "' lleva más de " + MAX_UNDELIVERED.toMinutes()
						+ " minutos con un aviso sin entregar";
			}
		}
		return null;
	}

	private static void look(Watched each, long now) {
		long passes = each.vital.task().goodPasses();
		if (passes != each.passes) {
			each.passes = passes;
			each.progressAt = now;
		}
		boolean undelivered = each.vital.task().undelivered();
		if (undelivered && !each.undelivered) {
			each.undeliveredSince = now;
		}
		each.undelivered = undelivered;
	}
}
