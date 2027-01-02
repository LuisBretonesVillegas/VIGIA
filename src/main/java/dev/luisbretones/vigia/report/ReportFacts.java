package dev.luisbretones.vigia.report;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Lo que el informe lee de la base: las ejecuciones que cuentan, los checks
 * caídos y desde cuándo se vigila cada trabajo que no está retirado.
 */
public record ReportFacts(int good, int failed, List<String> downChecks, Map<String, Instant> watchedSince) {
}
