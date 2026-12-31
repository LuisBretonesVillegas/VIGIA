package dev.luisbretones.vigia.support;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.StateStore;

/** StateStore falso que apunta lo guardado y puede fallar a voluntad. */
public final class InMemoryStateStore implements StateStore {

	public final Map<String, SavedState> rows = new ConcurrentHashMap<>();
	/** Guardados que salieron bien, en orden. */
	public final List<SavedState> saved = new CopyOnWriteArrayList<>();
	/** Todos los guardados pedidos, también los fallidos. */
	public final List<SavedState> attempts = new CopyOnWriteArrayList<>();
	public volatile boolean failing;

	@Override
	public Map<String, SavedState> loadAll() {
		return Map.copyOf(rows);
	}

	@Override
	public void save(String checkName, SavedState state) {
		attempts.add(state);
		if (failing) {
			throw new IllegalStateException("base de datos caída (simulado)");
		}
		saved.add(state);
		rows.put(checkName, state);
	}

	@Override
	public void resetMissing(Collection<String> configuredNames) {
		throw new AssertionError("las tareas no deben llamar a resetMissing");
	}
}
