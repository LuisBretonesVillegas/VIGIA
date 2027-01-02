package dev.luisbretones.vigia.scheduler;

import java.time.Duration;

/** Una tarea de la que depende el latido y cuánto puede callar. */
record Vital(AlertingTask task, Duration maxSilence) {
}
