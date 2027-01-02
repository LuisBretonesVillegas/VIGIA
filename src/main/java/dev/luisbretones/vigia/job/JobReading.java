package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;

import org.springframework.dao.DataAccessException;

/**
 * El veredicto, el último éxito no descartado con el que se calculó, el fallo
 * que manda y cuándo empezó la ejecución atascada. Esto último solo se mira si
 * no hay fallo ni plazo vencido. Con startsError (null si no hubo error) no se
 * sabe si hay atasco, pero lo demás vale.
 */
public record JobReading(JobVerdict verdict, Optional<Instant> lastSuccess, Optional<Instant> failure,
		Optional<Instant> stuckSince, DataAccessException startsError) {

	public JobReading(JobVerdict verdict, Optional<Instant> lastSuccess, Optional<Instant> failure) {
		this(verdict, lastSuccess, failure, Optional.empty(), null);
	}
}
