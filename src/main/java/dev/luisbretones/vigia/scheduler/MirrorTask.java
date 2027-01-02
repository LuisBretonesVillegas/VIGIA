package dev.luisbretones.vigia.scheduler;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import dev.luisbretones.vigia.alertmanager.Mirror;

/**
 * Copia en Alertmanager cómo está cada check y cada trabajo. Solo lee de
 * memoria. Lo que no se sabe no se envía: darlo por bueno resolvería algo que
 * puede seguir caído.
 */
public final class MirrorTask implements Runnable {

	private static final Logger log = LoggerFactory.getLogger(MirrorTask.class);
	private static final String CHECK = "VigiaCheck";
	private static final String JOB = "VigiaJob";
	private static final String FINE = "espejo de Alertmanager al día";
	// sin final, Alertmanager la daría por resuelta a los 5 minutos de no recibirla
	private static final Duration DOWN_LASTS = Duration.ofDays(30);
	// margen por si los relojes no coinciden: con el final en el futuro no se
	// resolvería
	private static final Duration RESOLVED_AGO = Duration.ofMinutes(5);

	private final CheckScheduler checks;
	private final JobScheduler jobs;
	private final Collection<String> retiredChecks;
	private final Collection<String> retiredJobs;
	private final Mirror mirror;
	private final Clock clock;
	private final LongSupplier nanoTime;
	private String lastOutcome;
	// el primer rechazo de esta pasada
	private String rejection;

	/** Los retirados son los que la base recuerda y ya no están en el YAML. */
	public MirrorTask(CheckScheduler checks, JobScheduler jobs, Collection<String> retiredChecks,
			Collection<String> retiredJobs, Mirror mirror, Clock clock) {
		this(checks, jobs, retiredChecks, retiredJobs, mirror, clock, System::nanoTime);
	}

	MirrorTask(CheckScheduler checks, JobScheduler jobs, Collection<String> retiredChecks,
			Collection<String> retiredJobs, Mirror mirror, Clock clock, LongSupplier nanoTime) {
		this.checks = checks;
		this.jobs = jobs;
		this.retiredChecks = List.copyOf(retiredChecks);
		this.retiredJobs = List.copyOf(retiredJobs);
		this.mirror = mirror;
		this.clock = clock;
		this.nanoTime = nanoTime;
	}

	@Override
	public void run() {
		try {
			String outcome = copyAll();
			// una línea por cambio y no por minuto
			if (!Objects.equals(outcome, lastOutcome)) {
				lastOutcome = outcome;
				AlertingTask.logSafely(
						() -> log.atLevel(outcome.equals(FINE) ? Level.INFO : Level.WARN).log("{}", outcome));
			}
		} catch (Throwable e) {
			// si escapara, la tarea no volvería a ejecutarse
			AlertingTask
					.logSafely(() -> log.error("espejo de Alertmanager: fallo interno ({})", AlertingTask.typeOf(e)));
		}
	}

	private String copyAll() {
		rejection = null;
		try {
			// las caídas primero: si Alertmanager deja de responder, que lleguen ellas
			copy(Health.DOWN);
			copy(Health.GOOD);
			for (String name : retiredChecks) {
				send(CHECK, name, Health.GOOD);
			}
			for (String id : retiredJobs) {
				send(JOB, id, Health.GOOD);
			}
		} catch (IOException e) {
			// el resto, el minuto siguiente. Solo el tipo: el mensaje puede llevar la
			// dirección
			return "espejo de Alertmanager: sin respuesta (" + AlertingTask.typeOf(e) + ")";
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return "espejo de Alertmanager: Vigía se está parando";
		}
		return rejection == null ? FINE : rejection;
	}

	private void copy(Health wanted) throws IOException, InterruptedException {
		copy(CHECK, checks.checks(), wanted);
		copy(JOB, jobs.jobs(), wanted);
	}

	/** El estado se mira justo antes de cada envío: puede cambiar entre dos. */
	private void copy(String alertname, List<Vital> watched, Health wanted) throws IOException, InterruptedException {
		for (Vital vital : watched) {
			if (vital.health(nanoTime.getAsLong()) == wanted) {
				send(alertname, vital.task().name(), wanted);
			}
		}
	}

	private void send(String alertname, String name, Health health) throws IOException, InterruptedException {
		Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
		Instant ago = now.minus(RESOLVED_AGO);
		int status = health == Health.DOWN
				? mirror.send(alertname, name, now, now.plus(DOWN_LASTS))
				: mirror.send(alertname, name, ago, ago);
		if (rejection == null && (status < 200 || status > 299)) {
			rejection = "espejo de Alertmanager: no acepta '" + AlertText.forLog(name) + "' (HTTP " + status + ")";
		}
	}
}
