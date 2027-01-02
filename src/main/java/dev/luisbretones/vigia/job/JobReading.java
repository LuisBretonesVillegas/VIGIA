package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Optional;

import org.springframework.dao.DataAccessException;

/**
 * El veredicto, el último éxito no descartado con el que se calculó, el fallo
 * que manda, el tamaño de la última copia (null si no se compara) y cuándo
 * empezó la ejecución atascada. El tamaño y el atasco solo se miran si no hay
 * fallo ni plazo vencido. Con sizesError o startsError (null si no hubo error)
 * no se sabe lo suyo, pero lo demás vale. successWhileWatched dice si el último
 * éxito llegó desde que se vigila el trabajo: uno anterior no demuestra nada.
 */
public record JobReading(JobVerdict verdict, Optional<Instant> lastSuccess, Optional<Instant> failure, SizeReading size,
		DataAccessException sizesError, Optional<Instant> stuckSince, DataAccessException startsError,
		boolean successWhileWatched) {

	public JobReading(JobVerdict verdict, Optional<Instant> lastSuccess, Optional<Instant> failure) {
		this(verdict, lastSuccess, failure, null, null, Optional.empty(), null, false);
	}
}
