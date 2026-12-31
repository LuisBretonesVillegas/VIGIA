package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.util.Collection;

/** Desde cuándo se vigila cada trabajo. */
public interface JobWatchStore {

	/**
	 * Devuelve desde cuándo se vigila el trabajo. Reiniciar no lo mueve: solo pasa
	 * a ser now la primera vez, si el trabajo estaba retirado o si lo guardado es
	 * posterior a now.
	 */
	Instant watchedSince(String jobId, Instant now);

	/**
	 * Marca como retirados, sin borrarlos, los trabajos guardados que no estén en
	 * la lista, y en la misma operación deja su estado en UP, sin alerta pendiente
	 * ni último éxito. Con la lista vacía los retira todos. Un id nulo se rechaza
	 * con IllegalArgumentException.
	 */
	void retireMissing(Collection<String> declaredIds);
}
