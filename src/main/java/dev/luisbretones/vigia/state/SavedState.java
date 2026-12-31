package dev.luisbretones.vigia.state;

/**
 * Lo que se recuerda de un check entre reinicios. {@code status} solo puede ser
 * UP o DOWN; {@code pendingAlert} es null si no queda nada por enviar.
 */
public record SavedState(ServiceStatus status, String pendingAlert) {
}
