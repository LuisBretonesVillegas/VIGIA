package dev.luisbretones.vigia.job;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Cuánto puede encoger una copia, en tanto por ciento de su referencia, y desde
 * qué día de Madrid cuentan los tamaños (null si cuentan todos).
 */
public record SizeLimit(int maxDropPercent, LocalDate since) {

	public static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

	/** El primer instante que cuenta. */
	public Instant from() {
		return since == null ? Instant.EPOCH : since.atStartOfDay(MADRID).toInstant();
	}
}
