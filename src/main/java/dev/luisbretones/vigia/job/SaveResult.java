package dev.luisbretones.vigia.job;

/** Qué pasó al guardar una ejecución. */
public enum SaveResult {
	NEW, REPEATED_SAME, REPEATED_DIFFERENT,
	/** No se ha guardado: a ese trabajo se le vigila el tamaño y no lo ha dicho. */
	SIZE_MISSING
}
