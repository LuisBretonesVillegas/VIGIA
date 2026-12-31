package dev.luisbretones.vigia.state;

import java.util.Collection;
import java.util.Map;

/**
 * Memoria del estado de los checks entre reinicios.
 */
public interface StateStore {

	Map<String, SavedState> loadAll();

	void save(String checkName, SavedState state);

	/**
	 * Deja en UP y sin alerta pendiente los checks guardados que ya no están en la
	 * configuración. No los borra.
	 */
	void resetMissing(Collection<String> configuredNames);
}
