package dev.luisbretones.vigia.job;

import java.util.List;

/** Las retiradas de trabajos pendientes de avisar. */
public interface RetirementStore {

	/** Las retiradas sin avisar, ordenadas por hora e id. */
	List<Retirement> unreported();

	/**
	 * Borra la marca de cada una solo si la hora guardada es la leída: una retirada
	 * más reciente se conserva.
	 */
	void markReported(List<Retirement> reported);
}
