package dev.luisbretones.vigia.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * El cuerpo de un aviso: run_id y finished_at, una vez cada uno, y al final
 * bytes si se sabe (null si no).
 */
record CheckinBody(UUID runId, Instant finishedAt, Long bytes) {

	static final int MAX_BYTES = 1024;
	private static final String RUN = "run_id=([0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})";
	private static final String FINISHED = "finished_at=([0-9]{1,11})";
	private static final String SIZE = "(?:&bytes=([0-9]{1,15}))?";
	private static final Pattern RUN_ONLY = Pattern.compile(RUN);
	private static final Pattern RUN_FIRST = Pattern.compile(RUN + "&" + FINISHED + SIZE);
	private static final Pattern FINISHED_FIRST = Pattern.compile(FINISHED + "&" + RUN + SIZE);

	CheckinBody(UUID runId, Instant finishedAt) {
		this(runId, finishedAt, null);
	}

	/** Null si no vale. */
	static CheckinBody parse(byte[] bytes) {
		String text = new String(bytes, StandardCharsets.ISO_8859_1);
		Matcher matcher = RUN_FIRST.matcher(text);
		if (matcher.matches()) {
			return of(matcher.group(1), matcher.group(2), matcher.group(3));
		}
		matcher = FINISHED_FIRST.matcher(text);
		return matcher.matches() ? of(matcher.group(2), matcher.group(1), matcher.group(3)) : null;
	}

	/** El cuerpo de un inicio: solo run_id. Null si no vale. */
	static UUID parseStart(byte[] bytes) {
		Matcher matcher = RUN_ONLY.matcher(new String(bytes, StandardCharsets.ISO_8859_1));
		return matcher.matches() ? UUID.fromString(matcher.group(1)) : null;
	}

	private static CheckinBody of(String runId, String finishedAt, String size) {
		return new CheckinBody(UUID.fromString(runId), Instant.ofEpochSecond(Long.parseLong(finishedAt)),
				size == null ? null : Long.valueOf(size));
	}
}
