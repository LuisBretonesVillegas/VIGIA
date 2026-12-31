package dev.luisbretones.vigia.job;

import java.time.Instant;

import dev.luisbretones.vigia.state.ServiceStatus;

/**
 * Lo que se guarda de un trabajo: UP o DOWN, la alerta sin enviar y el último
 * éxito que se conocía al caer (null si no había ninguno).
 */
public record JobState(ServiceStatus status, String pendingAlert, Instant lastSuccess) {
}
