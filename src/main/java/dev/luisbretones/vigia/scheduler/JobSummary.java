package dev.luisbretones.vigia.scheduler;

import java.time.Instant;

import dev.luisbretones.vigia.job.SizeReading;
import dev.luisbretones.vigia.state.ServiceStatus;

/**
 * Cómo quedó un trabajo en la última pasada que pudo leerlo.
 *
 * @param lastSuccess
 *            null si no hay ninguno
 * @param sizeWatched
 *            si se vigila cuánto ocupan sus copias
 * @param size
 *            null si no se ha comparado
 */
record JobSummary(ServiceStatus status, Instant deadline, Instant lastSuccess, boolean sizeWatched, SizeReading size) {
}
