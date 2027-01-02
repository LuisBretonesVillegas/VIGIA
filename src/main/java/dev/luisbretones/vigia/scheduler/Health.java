package dev.luisbretones.vigia.scheduler;

import dev.luisbretones.vigia.state.ServiceStatus;

/** Lo que se sabe de algo vigilado. Ante la duda, nunca GOOD. */
enum Health {
	GOOD, DOWN, UNKNOWN;

	/** Con fallos que aún no llegan al umbral no se sabe. */
	static Health of(ServiceStatus status) {
		return switch (status) {
			case UP -> GOOD;
			case DOWN -> DOWN;
			case PENDING_DOWN -> UNKNOWN;
		};
	}
}
