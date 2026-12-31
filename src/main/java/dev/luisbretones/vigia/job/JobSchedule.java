package dev.luisbretones.vigia.job;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneRules;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.scheduling.support.CronExpression;

/** Horario de un trabajo y cálculo de su plazo. */
public final class JobSchedule {

	private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");
	// de sobra para cualquier cron real, y evita analizar entradas enormes
	private static final int MAX_LENGTH = 1000;
	// una tolerancia enorme equivale a no alertar nunca
	private static final Duration MAX_GRACE = Duration.ofDays(7);
	// solo la sintaxis de cron; Spring admite además L, W, #, ?, nombres y macros.
	// Dos cifras como mucho: un paso enorme desborda el contador de Spring
	private static final String ITEM = "(\\d{1,2}|(\\*|\\d{1,2}-\\d{1,2})(/\\d{1,2})?)";
	private static final Pattern FIELD = Pattern.compile(ITEM + "(," + ITEM + ")*");

	private final CronExpression cron;
	private final Duration grace;
	/** Regla de Debian: con * en minuto u hora se sigue el reloj real. */
	private final boolean followsClock;

	private JobSchedule(CronExpression cron, Duration grace, boolean followsClock) {
		this.cron = cron;
		this.grace = grace;
		this.followsClock = followsClock;
	}

	public static JobSchedule parse(String cron, Duration grace) {
		if (grace == null || grace.isNegative() || grace.compareTo(MAX_GRACE) > 0) {
			throw new IllegalArgumentException("La tolerancia es obligatoria y debe estar entre 0 y 7 días");
		}
		if (cron == null || cron.length() > MAX_LENGTH) {
			throw new IllegalArgumentException("El cron falta o es demasiado largo");
		}
		String[] fields = cron.strip().split("\\s+");
		if (fields.length != 5) {
			throw new IllegalArgumentException("El cron debe tener 5 campos");
		}
		for (String field : fields) {
			if (!FIELD.matcher(field).matches()) {
				throw new IllegalArgumentException(
						"El cron solo admite números, *, comas, rangos y pasos sobre * o rango");
			}
		}
		if (!fields[2].equals("*") && !fields[4].equals("*")) {
			throw new IllegalArgumentException("El cron no puede fijar a la vez el día del mes y el de la semana");
		}
		CronExpression expression;
		try {
			fields[4] = weekDays(fields[4]);
			expression = CronExpression.parse("0 " + String.join(" ", fields));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("El cron tiene un valor, rango o paso no válido", e);
		}
		if (expression.next(LocalDateTime.of(2000, 1, 1, 0, 0)) == null) {
			throw new IllegalArgumentException("El cron pide una fecha que no existe");
		}
		return new JobSchedule(expression, grace, fields[0].contains("*") || fields[1].contains("*"));
	}

	/**
	 * Traduce el día de la semana a una lista: Spring cuenta de lunes (1) a domingo
	 * (7) y cron de 0 a 7, con 0 y 7 domingo, así que sus pasos caen en otros días.
	 */
	private static String weekDays(String field) {
		BitSet days = new BitSet();
		for (String item : field.split(",")) {
			String[] rangeAndStep = item.split("/");
			String[] ends = (rangeAndStep[0].equals("*") ? "0-7" : rangeAndStep[0]).split("-");
			int from = Integer.parseInt(ends[0]);
			int to = Integer.parseInt(ends[ends.length - 1]);
			int step = rangeAndStep.length == 2 ? Integer.parseInt(rangeAndStep[1]) : 1;
			if (from > to || to > 7 || step == 0) {
				throw new IllegalArgumentException("Día de la semana no válido");
			}
			for (int day = from; day <= to; day += step) {
				days.set(day % 7);
			}
		}
		return days.stream().mapToObj(String::valueOf).collect(Collectors.joining(","));
	}

	public Instant deadlineAfter(Instant lastSuccess) {
		// se empieza antes: con el cambio de hora, una hora local anterior puede caer
		// después
		LocalDateTime local = LocalDateTime.ofInstant(lastSuccess, MADRID).minusHours(3);
		Instant next = null;
		while (true) {
			local = cron.next(local);
			List<Instant> instants = instantsOf(local);
			if (instants.isEmpty()) {
				continue;
			}
			// las horas locales siguientes ya no pueden dar un instante anterior
			if (next != null && !instants.getFirst().isBefore(next)) {
				return next.plus(grace);
			}
			for (Instant instant : instants) {
				if (instant.isAfter(lastSuccess) && (next == null || instant.isBefore(next))) {
					next = instant;
				}
			}
		}
	}

	/** Instantes en los que se espera el trabajo para una hora local, en orden. */
	private List<Instant> instantsOf(LocalDateTime local) {
		ZoneRules rules = MADRID.getRules();
		List<ZoneOffset> offsets = rules.getValidOffsets(local);
		if (followsClock) {
			return offsets.stream().map(local::toInstant).toList();
		}
		if (offsets.isEmpty()) {
			return List.of(rules.getTransition(local).getInstant());
		}
		return List.of(local.toInstant(offsets.getFirst()));
	}
}
