package dev.luisbretones.vigia.job;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Decide si un trabajo está en plazo o vencido. */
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

	/** Como check(), con el último éxito no descartado y el fallo que manda. */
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
		Instant base = lastSuccess.filter(last -> last.isAfter(since)).orElse(since);
		Instant deadline = job.schedule().deadlineAfter(base);
		// si coinciden, manda el fallo
		Optional<Instant> failure = lastFailure
				.filter(failed -> failed.isAfter(since) && lastSuccess.filter(last -> last.isAfter(failed)).isEmpty());
		// el último: si algo falla antes, la pasada siguiente vuelve a ver este fallo
		int discardedFailures = runs.discardFutureFailures(job.id(), now);
		if (discardedFailures > 0) {
			log.warn("Trabajo {}: {} fallo(s) con fecha futura descartado(s)", job.id(), discardedFailures);
		}
		return new JobReading(new JobVerdict(!now.isBefore(deadline), deadline), lastSuccess, failure);
	}
}
