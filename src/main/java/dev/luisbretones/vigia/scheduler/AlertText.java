package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Texto de las alertas: un aviso por línea y nunca más de {@link #MAX_LENGTH}
 * caracteres, porque Telegram rechaza los mensajes de más de 4096.
 */
final class AlertText {

	private static final int MAX_LENGTH = 4000;
	private static final int MAX_LENGTH_IN_LOG = 500;
	// caben la primera línea, la de omitidos y la última
	private static final int MAX_LINE_WHEN_FULL = 1950;
	private static final int MAX_LISTED = 20;
	private static final int MAX_NAME_IN_MINIMAL = 60;
	private static final List<String> SIGNS = List.of("🔴", "🟢", "⚠️", "📋");
	private static final Pattern UNSAFE_IN_NAME = Pattern.compile("[^\\p{L}\\p{N} ._-]");
	private static final String OMITTED_PREFIX = "… avisos omitidos: ";
	private static final Pattern OMITTED = Pattern.compile(OMITTED_PREFIX + "(\\d{1,9})");
	private static final Pattern LINE_BREAK_OR_CONTROL = Pattern.compile("[\\p{Cc}\\u2028\\u2029]");
	private static final String[] UNITS = {"kB", "MB", "GB", "TB"};

	private AlertText() {
	}

	static String singleLine(String text) {
		return LINE_BREAK_OR_CONTROL.matcher(text).replaceAll(" ");
	}

	/**
	 * Lo justo para saber qué mirar cuando Telegram rechaza el texto: la señal de
	 * cada aviso, en su orden, y el nombre sin nada que pueda ser la causa.
	 */
	static String minimal(String name, String alerts) {
		List<String> signs = new ArrayList<>();
		for (String line : alerts.split("\n")) {
			SIGNS.stream().filter(line::startsWith).forEach(signs::add);
		}
		// si son muchas, las últimas: dicen cómo está ahora
		String recent = String.join("", signs.subList(Math.max(0, signs.size() - MAX_LISTED), signs.size()));
		return recent + " " + cut(UNSAFE_IN_NAME.matcher(name).replaceAll("?"), MAX_NAME_IN_MINIMAL)
				+ ": Telegram ha rechazado el texto de este aviso. Está en el log de Vigía.";
	}

	/** Redondeado y exacto: "12,3 MB (12345678 bytes)". */
	static String size(long bytes) {
		String exact = bytes + " bytes";
		if (bytes < 1000) {
			return "(" + exact + ")";
		}
		double value = bytes;
		int unit = -1;
		while (value >= 1000 && unit < UNITS.length - 1) {
			value /= 1000;
			unit++;
		}
		return String.format(Locale.of("es"), "%.1f %s (%s)", value, UNITS[unit], exact);
	}

	/** "a, b, c y M más": nombra como mucho los 20 primeros. */
	static String list(List<String> items) {
		int omitted = items.size() - MAX_LISTED;
		if (omitted <= 0) {
			return String.join(", ", items);
		}
		return String.join(", ", items.subList(0, MAX_LISTED)) + " y " + omitted + " más";
	}

	/**
	 * El mensaje de un check puede traer texto elegido por el servicio vigilado.
	 */
	static String forLog(String text) {
		return cut(singleLine(String.valueOf(text)), MAX_LENGTH_IN_LOG);
	}

	/**
	 * Añade un aviso a los pendientes ({@code null} si no hay). Si no caben todos,
	 * conserva el primero y los más recientes y cuenta los omitidos.
	 */
	static String append(String pending, String alert) {
		String text = pending == null ? cut(alert, MAX_LENGTH) : pending + "\n" + alert;
		if (text.length() <= MAX_LENGTH) {
			return text;
		}
		List<String> recent = new ArrayList<>();
		for (String line : text.split("\n")) {
			recent.add(cut(line, MAX_LINE_WHEN_FULL));
		}
		String first = recent.removeFirst();
		int omitted = 0;
		Matcher previous = OMITTED.matcher(recent.getFirst());
		if (previous.matches()) {
			omitted = Integer.parseInt(previous.group(1));
			recent.removeFirst();
		}
		text = join(first, omitted, recent);
		while (text.length() > MAX_LENGTH) {
			recent.removeFirst();
			omitted++;
			text = join(first, omitted, recent);
		}
		return text;
	}

	private static String join(String first, int omitted, List<String> recent) {
		String marker = omitted == 0 ? "" : OMITTED_PREFIX + omitted + "\n";
		return first + "\n" + marker + String.join("\n", recent);
	}

	static String cut(String text, int max) {
		if (text.length() <= max) {
			return text;
		}
		int end = max - 1;
		if (Character.isHighSurrogate(text.charAt(end - 1))) {
			end--; // no partir un emoji
		}
		return text.substring(0, end) + "…";
	}
}
