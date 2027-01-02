package dev.luisbretones.vigia.job;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * El tamaño de la última copia frente a las anteriores.
 *
 * <p>
 * La referencia es la mediana de 5 copias seguidas más alta que ha habido: sube
 * sola, pero ni una bajada lenta ni muchas copias cortadas la bajan.
 *
 * @param known
 *            cuántas copias anteriores tienen tamaño
 * @param reference
 *            0 si aún no hay bastantes
 * @param minimum
 *            lo menos que puede ocupar; 0 sin referencia
 */
public record SizeReading(long bytes, int known, long reference, long minimum) {

	public static final int WINDOW = 5;

	/**
	 * sizes: todas las copias por orden de llegada, con la última al final. Null si
	 * no hay nada que juzgar.
	 */
	static SizeReading of(List<Long> sizes, SizeLimit limit) {
		if (sizes.isEmpty() || sizes.getLast() == null) {
			return null;
		}
		long[] previous = sizes.subList(0, sizes.size() - 1).stream().filter(Objects::nonNull)
				.mapToLong(Long::longValue).toArray();
		long reference = 0;
		for (int end = WINDOW; end <= previous.length; end++) {
			long median = Arrays.stream(previous, end - WINDOW, end).sorted().skip(WINDOW / 2).findFirst().getAsLong();
			reference = Math.max(reference, median);
		}
		// hacia arriba: con 1001 y la mitad, 500 ya es menos de la mitad
		long minimum = Math.ceilDiv(reference * (100 - limit.maxDropPercent()), 100L);
		return new SizeReading(sizes.getLast(), previous.length, reference, minimum);
	}

	public boolean tooSmall() {
		return bytes < minimum;
	}
}
