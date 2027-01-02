package dev.luisbretones.vigia.scheduler;

import java.time.Duration;

/** Una tarea que se mira desde fuera y cuánto puede callar. */
record Vital(AlertingTask task, Duration maxSilence) {

	/** Cómo está lo que vigila. Lo que calla demasiado deja de saberse. */
	Health health(long now) {
		return task.lastHealth(now, maxSilence);
	}
}
