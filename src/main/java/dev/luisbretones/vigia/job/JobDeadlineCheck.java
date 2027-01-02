package dev.luisbretones.vigia.job;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * Decide si un trabajo está en plazo, vencido o atascado, y si su última copia
 * es demasiado pequeña.
 */
public final class JobDeadlineCheck {

	private static final Logger log = LoggerFactory.getLogger(JobDeadlineCheck.class);

	private final RunStore runs;
	private final JobWatchStore watches;
	private final Clock clock;

	public JobDeadlineCheck(RunStore runs, JobWatchStore watches, Clock clock) {
		this.runs = runs;
		this.watches = watches;
		this.clock = clock;
	}

	/** Un fallo de la base sale como excepción: nunca es un veredicto. */
	public JobVerdict check(JobDefinition job) {
		return read(job).verdict();
	}

	/**
	 * Como check(), con el último éxito, el fallo que manda, el tamaño y el atasco.
	 */
	public JobReading read(JobDefinition job) {
		// antes de leer: un éxito que llegue entretanto no puede parecer del futuro
		Instant now = clock.instant();
		Instant since = watches.watchedSince(job.id(), now);
		Optional<Instant> lastFailure = runs.lastFailure(job.id());
		int discarded = runs.discardFutureSuccesses(job.id(), now);
		if (discarded > 0) {
			log.warn("Trabajo {}: {} éxito(s) con fecha futura descartado(s)", job.id(), discarded);
		}
		Optional<Instant> lastSuccess = runs.lastSuccess(job.id());
		boolean successWhileWatched = lastSuccess.filter(last -> last.isAfter(since)).isPresent();
		Instant base = successWhileWatched ? lastSuccess.get() : since;
		Instant deadline = job.schedule().deadlineAfter(base);
		// si coinciden, manda el fallo
		Optional<Instant> failure = lastFailure
				.filter(failed -> failed.isAfter(since) && lastSuccess.filter(last -> last.isAfter(failed)).isEmpty());
		// el último: si algo falla antes, la pasada siguiente vuelve a ver este fallo
		int discardedFailures = runs.discardFutureFailures(job.id(), now);
		if (discardedFailures > 0) {
			log.warn("Trabajo {}: {} fallo(s) con fecha futura descartado(s)", job.id(), discardedFailures);
		}
		boolean overdue = !now.isBefore(deadline);
		boolean sound = !overdue && failure.isEmpty();
		SizeReading size = null;
		DataAccessException sizesError = null;
		// un trabajo repuesto empieza de cero: ni se juzga ni se compara lo de antes
		if (job.size() != null && sound && successWhileWatched) {
			Instant from = job.size().from().isAfter(since) ? job.size().from() : since;
			try {
				size = SizeReading.of(runs.sizes(job.id(), from, lastSuccess.get()), job.size());
			} catch (DataAccessException e) {
				// no puede frenar los demás avisos
				sizesError = e;
			}
		}
		Optional<Instant> stuck = Optional.empty();
		DataAccessException startsError = null;
		if (job.maxRuntime() != null && sound) {
			try {
				stuck = runs.openStart(job.id(), since, now)
						.filter(started -> !now.isBefore(started.plus(job.maxRuntime())));
			} catch (DataAccessException e) {
				// no poder leer los inicios no puede frenar lo demás: un caído que no se
				// recupera no avisaría de su fallo siguiente
				startsError = e;
			}
		}
		return new JobReading(new JobVerdict(overdue, deadline), lastSuccess, failure, size, sizesError, stuck,
				startsError, successWhileWatched);
	}
}
