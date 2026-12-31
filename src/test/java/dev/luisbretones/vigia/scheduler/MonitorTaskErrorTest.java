package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.MessageFormatter;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.state.StateStore;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

/**
 * Un Error, o cualquier fallo inesperado, no puede cancelar el check en
 * silencio. Los errores de la JVM se lanzan a propósito, no se provocan.
 */
@ExtendWith(OutputCaptureExtension.class)
class MonitorTaskErrorTest {

	private static final String SECRET = "secreto-1234";
	private static final SavedState DOWN = new SavedState(ServiceStatus.DOWN, null);
	private static final CheckResult OK = CheckResult.ok(5, "HTTP 200");
	private static final CheckResult FALLO = CheckResult.failure(10, "HTTP 500");
	private static final StackTraceElement DE_VIGIA = new StackTraceElement("dev.luisbretones.vigia.check.HttpCheck",
			"leerRespuesta", "HttpCheck.java", 4242);
	private static final StackTraceElement OTRO_DE_VIGIA = new StackTraceElement("dev.luisbretones.vigia.VigiaRunner",
			"arrancar", "VigiaRunner.java", 5151);
	private static final StackTraceElement AJENO = new StackTraceElement("com.ejemplo.ClienteAjeno", "conectar",
			"ClienteAjeno.java", 3131);
	private static final StackTraceElement OTRO_AJENO = new StackTraceElement("com.ejemplo.OtroAjeno", "esperar",
			"OtroAjeno.java", 7171);
	private static final StackTraceElement DE_LA_CAUSA = new StackTraceElement("dev.luisbretones.vigia.Causante",
			"provocar", "Causante.java", 8181);
	private static final Runnable NADA = () -> {
	};
	private static final Runnable TELEGRAM_CAIDO = () -> {
		throw new AlertException("Telegram caído (simulado)");
	};

	private final InMemoryStateStore store = new InMemoryStateStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private CheckResult next = OK;
	private Runnable duringCheck = NADA;
	private Runnable duringSend = NADA;
	private Runnable duringSave = NADA;
	private Runnable duringResultLog = NADA;
	private Runnable duringOtherLog = NADA;
	private Runnable beforeStateChange = NADA;
	private final List<String> logTexts = new ArrayList<>();
	private int failedLogs;
	private LogHook hook;

	@BeforeEach
	void installHook() {
		hook = new LogHook(text -> {
			logTexts.add(text);
			try {
				(text.contains("->") ? duringResultLog : duringOtherLog).run();
			} catch (RuntimeException | Error e) {
				failedLogs++;
				throw e;
			}
		});
	}

	@AfterEach
	void removeHookAndInterruption() {
		hook.close();
		Thread.interrupted();
	}

	private MonitorTask task(int threshold, ServiceStatus initial, String pending) {
		CheckDefinition definition = new CheckDefinition("servicio", CheckType.HTTP, "https://ejemplo.com", 60,
				threshold);
		AlertNotifier target = message -> {
			notifier.attempts.add(message);
			duringSend.run();
			notifier.delivered.add(message);
		};
		StateStore targetStore = new StateStore() {
			@Override
			public Map<String, SavedState> loadAll() {
				return store.loadAll();
			}

			@Override
			public void save(String checkName, SavedState state) {
				duringSave.run();
				store.save(checkName, state);
			}

			@Override
			public void resetMissing(Collection<String> configuredNames) {
				store.resetMissing(configuredNames);
			}
		};
		return new MonitorTask(definition, () -> {
			duringCheck.run();
			return next;
		}, machine(threshold, initial), target, targetStore, pending);
	}

	/**
	 * La máquina real, que además ejecuta {@code beforeStateChange} antes de
	 * cambiar de estado: es un fallo que solo puede recoger la red final.
	 */
	private ServiceStateMachine machine(int threshold, ServiceStatus initial) {
		ServiceStateMachine machine = spy(new ServiceStateMachine(threshold, initial));
		doAnswer(call -> {
			beforeStateChange.run();
			return call.callRealMethod();
		}).when(machine).onResult(anyBoolean());
		return machine;
	}

	private MonitorTask task(int threshold) {
		return task(threshold, ServiceStatus.UP, null);
	}

	private void run(MonitorTask task, CheckResult result) {
		next = result;
		assertThatCode(task::run).as("si run() lanza, el check se cancela para siempre").doesNotThrowAnyException();
	}

	private SavedState row() {
		return store.rows.get("servicio");
	}

	// --- 2, 3, 4 y 9: un Error en el check

	@Test
	void unErrorCuentaComoFalloAvisaUnaVezYAvisaDeLaRecuperacion() {
		MonitorTask task = task(2);
		duringCheck = throwing(NoClassDefFoundError.class);
		run(task, OK);
		run(task, OK);
		run(task, OK);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("DOWN");

		duringCheck = NADA;
		run(task, OK);
		run(task, OK);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(1)).contains("servicio").contains("recuperado");
	}

	@Test
	void elAvisoDistingueUnFalloInternoDeUnaExcepcionDelCheck() {
		duringCheck = throwing(NoClassDefFoundError.class);
		run(task(1), OK);
		duringCheck = throwing(IllegalStateException.class);
		run(task(1), OK);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(0)).contains("fallo interno de Vigía: NoClassDefFoundError");
		assertThat(notifier.delivered.get(1)).contains("excepción en el check: IllegalStateException")
				.doesNotContain("fallo interno");
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, StackOverflowError.class, OutOfMemoryError.class})
	void cualquierErrorDeLaJvmAvisaConSuTipoYElCheckSigue(Class<? extends Throwable> type) {
		MonitorTask task = task(1);
		duringCheck = throwing(type);
		run(task, OK);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("fallo interno de Vigía: " + type.getSimpleName());

		duringCheck = NADA;
		run(task, OK);

		assertThat(notifier.delivered).hasSize(2);
	}

	@Test
	void losErroresNoAvisanAntesDelUmbralYSeSumanALosFallosNormales() {
		MonitorTask task = task(3);
		duringCheck = throwing(NoClassDefFoundError.class);
		run(task, OK);
		run(task, OK);
		duringCheck = NADA;
		run(task, OK);
		assertThat(notifier.attempts).as("dos errores y un éxito").isEmpty();

		duringCheck = throwing(NoClassDefFoundError.class);
		run(task, OK);
		duringCheck = NADA;
		run(task, FALLO);
		assertThat(notifier.attempts).as("justo antes del umbral").isEmpty();

		duringCheck = throwing(NoClassDefFoundError.class);
		run(task, OK);
		assertThat(notifier.delivered).as("justo en el umbral").hasSize(1);
	}

	// --- 5 y 6: un Error al enviar o al guardar

	@Test
	void unErrorAlGuardarDejaEnElLogSuTipoYElSqlStateSinSecretos(CapturedOutput output) {
		MonitorTask task = task(1);
		duringSave = () -> {
			// la SQLException no es la causa directa: hay que recorrer la cadena
			CausaPrivada middle = new CausaPrivada("token=" + SECRET);
			middle.initCause(new SQLException("password=" + SECRET, "08006"));
			NoClassDefFoundError error = new NoClassDefFoundError("password=" + SECRET);
			error.initCause(middle);
			throw error;
		};
		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(output.getAll().lines()).as("una línea con el tipo y el SQLState")
				.anyMatch(line -> line.contains("NoClassDefFoundError") && line.contains("08006"));
		assertNoSecrets(output);
	}

	@Test
	void unErrorAlEnviarDejaLaAlertaPendienteYSaleEnLaPasadaSiguiente() {
		MonitorTask task = task(1);
		duringSend = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(1);
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, notifier.attempts.get(0)));

		duringSend = NADA;
		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.delivered).containsExactly(notifier.attempts.get(0));
		assertThat(row()).isEqualTo(DOWN);
	}

	@Test
	void unErrorAlGuardarNoImpideAvisarYSeGuardaEnLaPasadaSiguiente() {
		MonitorTask task = task(1);
		duringSave = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("DOWN");
		assertThat(store.saved).isEmpty();

		duringSave = NADA;
		run(task, FALLO);

		assertThat(row()).isEqualTo(DOWN);
		assertThat(notifier.attempts).hasSize(1);
	}

	// --- 7 y 10: la red final

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void unFalloFueraDeLosTresSitiosAvisaUnaVezPorIncidente(Class<? extends Throwable> type) {
		MonitorTask task = task(3);
		beforeStateChange = throwing(type);
		run(task, OK);
		run(task, OK);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("fallo interno")
				.contains(type.getSimpleName());

		beforeStateChange = NADA;
		run(task, OK);
		assertThat(notifier.attempts).as("sin aviso de recuperación propio").hasSize(1);

		beforeStateChange = throwing(type);
		run(task, OK);
		assertThat(notifier.delivered).as("incidente nuevo tras una pasada buena").hasSize(2);
		assertThat(store.attempts).as("el aviso no se guarda en la base").isEmpty();
	}

	@Test
	void unErrorRepetidoNoMandaUnMensajeEnCadaPasada() {
		MonitorTask brokenCheck = task(1);
		duringCheck = throwing(NoClassDefFoundError.class);
		for (int i = 0; i < 10; i++) {
			run(brokenCheck, OK);
		}
		assertThat(notifier.attempts).as("Error en el check").hasSize(1);

		duringCheck = NADA;
		MonitorTask brokenOutside = task(1);
		for (int i = 0; i < 10; i++) {
			// aunque cambie el tipo, es el mismo incidente
			beforeStateChange = throwing(i % 2 == 0 ? NoClassDefFoundError.class : OutOfMemoryError.class);
			run(brokenOutside, OK);
		}
		assertThat(notifier.attempts).as("más un solo aviso de la red final").hasSize(2);
	}

	/** Vuelva Telegram con el segundo incidente abierto o ya cerrado. */
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void dosIncidentesDeLaRedFinalSinTelegramDejanUnSoloAviso(boolean stillBrokenWhenTelegramReturns) {
		MonitorTask task = task(1);
		duringSend = TELEGRAM_CAIDO;
		beforeStateChange = throwing(NoClassDefFoundError.class);
		run(task, OK);
		beforeStateChange = NADA;
		run(task, OK);
		beforeStateChange = throwing(OutOfMemoryError.class);
		run(task, OK);
		assertThat(notifier.attempts).as("un intento por pasada").hasSize(3);
		assertThat(notifier.delivered).isEmpty();

		duringSend = NADA;
		if (!stillBrokenWhenTelegramReturns) {
			beforeStateChange = NADA;
		}
		run(task, OK);
		run(task, OK);
		beforeStateChange = NADA;
		run(task, OK);

		assertThat(notifier.delivered).as("un solo aviso para los dos incidentes").hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").containsOnlyOnce("fallo interno");
	}

	// --- 11: si falla el log, la pasada sigue

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class, IllegalStateException.class})
	void conElLogFallandoSiempreLaCaidaAvisaEnElUmbralUnaVezYSeGuarda(Class<? extends Throwable> type) {
		MonitorTask task = task(2);
		everyLogFailsWith(type);
		run(task, FALLO);
		assertThat(notifier.attempts).as("justo antes del umbral").isEmpty();

		run(task, FALLO);
		assertThat(notifier.delivered).as("justo en el umbral").hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("está DOWN");
		assertThat(row()).isEqualTo(DOWN);

		run(task, FALLO);
		assertThat(notifier.attempts).as("no se repite").hasSize(1);
		assertNoInternalFailureAlert();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class, IllegalStateException.class})
	void conElLogFallandoSiempreLaRecuperacionAvisaUnaVezYSeGuarda(Class<? extends Throwable> type) {
		MonitorTask task = task(1, ServiceStatus.DOWN, null);
		everyLogFailsWith(type);
		run(task, OK);
		assertThat(notifier.delivered).as("en la misma pasada").hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("recuperado");
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.UP, null));

		run(task, OK);
		assertThat(notifier.attempts).as("no se repite").hasSize(1);
		assertNoInternalFailureAlert();
	}

	@Test
	void siElLogFallaSoloEnElUmbralLaCaidaAvisaEnEsaPasadaYNoSeRepite() {
		MonitorTask task = task(2);
		run(task, FALLO);
		duringResultLog = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("está DOWN");
		assertThat(row()).isEqualTo(DOWN);

		duringResultLog = NADA;
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(1);
		assertNoInternalFailureAlert();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void siFallaElLogDelFalloDelCheckEseFalloCuentaIgual(Class<? extends Throwable> type) {
		MonitorTask task = task(2);
		// una excepción, no un Error: su aviso no habla de "fallo interno"
		duringCheck = throwing(IllegalStateException.class);
		everyLogFailsWith(type);
		run(task, OK);
		assertThat(notifier.attempts).as("justo antes del umbral").isEmpty();

		run(task, OK);
		run(task, OK);

		assertThat(notifier.attempts).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("está DOWN")
				.contains("excepción en el check: IllegalStateException");
		assertThat(row()).isEqualTo(DOWN);
		assertNoInternalFailureAlert();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void siFallaElLogDeUnEnvioFallidoLaAlertaQuedaPendienteYSaleDespues(Class<? extends Throwable> type) {
		MonitorTask task = task(1);
		duringSend = TELEGRAM_CAIDO;
		duringOtherLog = throwing(type);
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(1);
		String alert = notifier.attempts.get(0);
		assertThat(alert).contains("está DOWN");
		assertThat(row()).isEqualTo(new SavedState(ServiceStatus.DOWN, alert));

		run(task, FALLO);
		assertThat(notifier.attempts).as("un intento por pasada").containsExactly(alert, alert);

		duringSend = NADA;
		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.attempts).hasSize(3);
		assertThat(notifier.delivered).containsExactly(alert);
		assertThat(row()).isEqualTo(DOWN);
		assertNoInternalFailureAlert();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void siFallaElLogDeUnGuardadoFallidoAvisaYSeGuardaEnLaPasadaSiguiente(Class<? extends Throwable> type) {
		MonitorTask task = task(1);
		// una excepción, que ya se captura hoy: lo que se prueba es su log
		duringSave = throwing(IllegalStateException.class);
		duringOtherLog = throwing(type);
		run(task, FALLO);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("está DOWN");
		assertThat(store.saved).isEmpty();

		duringSave = NADA;
		run(task, FALLO);

		assertThat(row()).isEqualTo(DOWN);
		assertThat(notifier.attempts).hasSize(1);
		assertNoInternalFailureAlert();
	}

	private void everyLogFailsWith(Class<? extends Throwable> type) {
		duringResultLog = throwing(type);
		duringOtherLog = throwing(type);
	}

	private void assertNoInternalFailureAlert() {
		assertThat(failedLogs).as("logs que han fallado").isPositive();
		assertThat(notifier.attempts).as("un fallo del log no es un incidente")
				.noneMatch(text -> text.contains("fallo interno"));
	}

	// --- System.err: una línea fija por cada log que falla

	enum FailingLog {
		RESULTADO, CHECK, ENVIO, GUARDADO, PARADA, RED_FINAL
	}

	@ParameterizedTest
	@EnumSource
	void cadaLogQueFallaEscribeUnaLineaFijaEnSystemErr(FailingLog failing, CapturedOutput output) {
		List<Class<? extends Throwable>> types = List.of(IllegalStateException.class, NoClassDefFoundError.class,
				OutOfMemoryError.class, StackOverflowError.class);
		List<List<String>> linesByType = new ArrayList<>();
		for (Class<? extends Throwable> type : types) {
			linesByType.add(errLinesWhenFails(failing, type, output));
		}

		assertThat(linesByType).as("el mismo texto con cualquier tipo").containsOnly(linesByType.get(0));
		assertThat(String.join("\n", linesByType.get(0))).doesNotContain("IllegalStateException",
				"NoClassDefFoundError", "OutOfMemoryError", "StackOverflowError", "java.lang", "\tat ", "Causante");
		assertNoSecrets(output);
	}

	private List<String> errLinesWhenFails(FailingLog failing, Class<? extends Throwable> type, CapturedOutput output) {
		MonitorTask task = task(1);
		Runnable failure = throwing(type);
		duringResultLog = failing == FailingLog.RESULTADO ? failure : NADA;
		duringOtherLog = failing == FailingLog.RESULTADO ? NADA : failure;
		duringCheck = switch (failing) {
			case CHECK -> failure;
			case PARADA -> interruptedAnd(NADA);
			default -> NADA;
		};
		duringSend = failing == FailingLog.ENVIO ? failure : NADA;
		duringSave = failing == FailingLog.GUARDADO ? failure : NADA;
		beforeStateChange = failing == FailingLog.RED_FINAL ? failure : NADA;
		failedLogs = 0;
		// desde aquí: al crear la tarea, Mockito puede escribir su propio aviso
		int start = output.getErr().length();
		run(task, FALLO);
		Thread.interrupted();
		return assertOneErrLinePerFailedLog(start, output);
	}

	private List<String> assertOneErrLinePerFailedLog(int start, CapturedOutput output) {
		List<String> lines = output.getErr().substring(start).lines().toList();
		assertThat(failedLogs).as("logs que han fallado").isPositive();
		assertThat(lines).as("líneas en System.err").hasSize(failedLogs).noneMatch(String::isBlank);
		return lines;
	}

	// --- 12: secretos en los cuatro sitios

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class, IllegalStateException.class})
	void unFalloEnElCheckNoMuestraSecretos(Class<? extends Throwable> type, CapturedOutput output) {
		duringCheck = throwing(type);
		run(task(1), OK);

		assertThat(notifier.delivered).hasSize(1);
		assertOnlyTheType(type, output);
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class, IllegalStateException.class})
	void unFalloAlEnviarNoMuestraSecretos(Class<? extends Throwable> type, CapturedOutput output) {
		MonitorTask task = task(1);
		duringSend = throwing(type);
		run(task, FALLO);
		assertOnlyTheType(type, output);

		// el mensaje de AlertException es nuestro y ya sale censurado
		duringSend = TELEGRAM_CAIDO;
		run(task, FALLO);
		assertThat(output.getAll()).contains("Telegram caído (simulado)");
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class})
	void unErrorAlGuardarNoMuestraSecretos(Class<? extends Throwable> type, CapturedOutput output) {
		duringSave = throwing(type);
		run(task(1), FALLO);

		assertOnlyTheType(type, output);
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, OutOfMemoryError.class, IllegalStateException.class})
	void laRedFinalNoMuestraSecretos(Class<? extends Throwable> type, CapturedOutput output) {
		beforeStateChange = throwing(type);
		run(task(1), OK);

		assertThat(notifier.delivered).hasSize(1);
		assertOnlyTheType(type, output);
	}

	@Test
	void siFallaElLogDeLaRedFinalSaleUnaLineaFijaSinDatosDelError(CapturedOutput output) {
		MonitorTask task = task(1);
		beforeStateChange = throwing(NoClassDefFoundError.class);
		duringOtherLog = throwing(OutOfMemoryError.class);
		duringSend = throwing(StackOverflowError.class);
		int start = output.getErr().length();
		run(task, OK);

		assertThat(String.join("\n", assertOneErrLinePerFailedLog(start, output)))
				.doesNotContain("NoClassDefFoundError", "OutOfMemoryError", "StackOverflowError");
		assertNoSecrets(output);
	}

	private void assertOnlyTheType(Class<? extends Throwable> type, CapturedOutput output) {
		assertThat(output.getAll()).as("el log dice el tipo").contains(type.getSimpleName());
		assertNoSecrets(output);
	}

	private void assertNoSecrets(CapturedOutput output) {
		assertThat(output.getOut()).as("stdout").doesNotContain(SECRET, "CausaPrivada");
		assertThat(output.getErr()).as("stderr").doesNotContain(SECRET, "CausaPrivada");
		assertThat(String.join("\n", notifier.attempts)).as("Telegram").doesNotContain(SECRET, "CausaPrivada");
	}

	// --- dónde falló el check: solo en su log

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void elLogDelCheckDiceElPrimerPuntoDeVigia(Class<? extends Throwable> type, CapturedOutput output) {
		duringCheck = throwingAt(type, AJENO, DE_VIGIA, OTRO_DE_VIGIA);
		run(task(1), OK);

		assertThat(checkErrorLine(type, output)).contains("HttpCheck", "leerRespuesta").containsPattern(number(4242))
				.doesNotContain("ClienteAjeno", "conectar", "VigiaRunner", "arrancar");
		assertPlaceNotInTelegram();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void sinCodigoDeVigiaEnLaTrazaElLogDiceElPrimerPunto(Class<? extends Throwable> type, CapturedOutput output) {
		duringCheck = throwingAt(type, AJENO, OTRO_AJENO);
		run(task(1), OK);

		assertThat(checkErrorLine(type, output)).contains("ClienteAjeno", "conectar").containsPattern(number(3131))
				.doesNotContain("OtroAjeno", "esperar");
		assertPlaceNotInTelegram();
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void unPaqueteQueSoloSePareceNoCuentaComoVigia(Class<? extends Throwable> type, CapturedOutput output) {
		StackTraceElement similar = new StackTraceElement("dev.luisbretones.vigiafalsa.Impostor", "suplantar",
				"Impostor.java", 6161);
		duringCheck = throwingAt(type, similar, DE_VIGIA);
		run(task(1), OK);

		assertThat(checkErrorLine(type, output)).contains("HttpCheck", "leerRespuesta").containsPattern(number(4242))
				.doesNotContain("Impostor", "suplantar");
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void conLaTrazaVaciaElLogDiceSoloElTipoYElFalloCuentaIgual(Class<? extends Throwable> type, CapturedOutput output) {
		MonitorTask task = task(2);
		duringCheck = throwingAt(type);
		run(task, OK);
		// ni siquiera el lugar de la causa, que sí tiene traza
		assertThat(checkErrorLine(type, output)).isNotBlank();
		assertThat(output.getAll()).doesNotContain("Causante", "provocar");
		assertNoSecrets(output);
		assertThat(notifier.attempts).as("justo antes del umbral").isEmpty();

		run(task, OK);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("está DOWN").contains(type.getSimpleName());
	}

	@ParameterizedTest
	@ValueSource(classes = {NoClassDefFoundError.class, IllegalStateException.class})
	void elLogDelCheckDiceElLugarSinSecretosNiElLugarDeLaCausa(Class<? extends Throwable> type, CapturedOutput output) {
		duringCheck = throwingAt(type, AJENO);
		run(task(1), OK);

		assertThat(checkErrorLine(type, output)).contains("ClienteAjeno", "conectar").containsPattern(number(3131));
		assertThat(output.getAll()).as("la traza de la causa").doesNotContain("Causante", "provocar");
		assertNoSecrets(output);
	}

	@ParameterizedTest
	@CsvSource({"java.lang.NoClassDefFoundError, -1", "java.lang.NoClassDefFoundError, -2",
			"java.lang.IllegalStateException, -1", "java.lang.IllegalStateException, -2"})
	void sinNumeroDeLineaElLogDiceSoloClaseYMetodo(Class<? extends Throwable> type, int line, CapturedOutput output) {
		// -2 es como marca Java los métodos nativos; sin archivo, el nombre es null
		duringCheck = throwingAt(type, new StackTraceElement(DE_VIGIA.getClassName(), "leerRespuesta", null, line));
		run(task(1), OK);

		assertThat(checkErrorLine(type, output)).contains("HttpCheck", "leerRespuesta");
		// el texto sin la cabecera de la línea: su fecha puede llevar un "-1"
		assertThat(logTexts).filteredOn(text -> text.contains("leerRespuesta")).hasSize(1)
				.allSatisfy(text -> assertThat(text).doesNotContain("-1", "-2", "null"));
		assertThat(output.getAll()).doesNotContain("Unknown Source", "Native Method");
	}

	/** La línea del log que cuenta el fallo, no la del resultado. */
	private static String checkErrorLine(Class<? extends Throwable> type, CapturedOutput output) {
		List<String> lines = output.getAll().lines()
				.filter(line -> line.contains(type.getSimpleName()) && !line.contains("->")).toList();
		assertThat(lines).as("líneas con el tipo del fallo").hasSize(1);
		return lines.get(0);
	}

	private static String number(int line) {
		return "(?<!\\d)" + line + "(?!\\d)";
	}

	private void assertPlaceNotInTelegram() {
		assertThat(notifier.attempts).hasSize(1);
		assertThat(notifier.attempts.get(0)).doesNotContain("HttpCheck", "leerRespuesta", "4242", "ClienteAjeno",
				"conectar", "3131");
	}

	// --- 13: Vigía parando

	@Test
	void pararVigiaDuranteUnErrorDelCheckNoGuardaNiAvisa() {
		MonitorTask task = task(1);
		duringCheck = interruptedAnd(throwing(NoClassDefFoundError.class));
		run(task, OK);
		assertNothingHappenedWhileStopping(task);
	}

	@Test
	void pararVigiaDuranteUnErrorFueraDelCheckNoAvisaDesdeLaRedFinal() {
		MonitorTask task = task(1);
		beforeStateChange = interruptedAnd(throwing(NoClassDefFoundError.class));
		run(task, FALLO);
		assertNothingHappenedWhileStopping(task);
	}

	@Test
	void siFallaElLogDeLaParadaNoCambiaElEstadoNiGuardaNiAvisa() {
		MonitorTask task = task(1);
		duringCheck = interruptedAnd(NADA);
		duringOtherLog = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertNothingHappenedWhileStopping(task);
	}

	@Test
	void pararVigiaDuranteUnErrorAlEnviarConservaLaPendiente() {
		MonitorTask task = task(1, ServiceStatus.UP, "aviso de antes");
		duringSend = interruptedAnd(throwing(NoClassDefFoundError.class));
		run(task, FALLO);

		assertThat(Thread.interrupted()).isTrue();
		assertThat(notifier.attempts).containsExactly("aviso de antes");
		assertThat(store.attempts).isEmpty();
	}

	private void assertNothingHappenedWhileStopping(MonitorTask task) {
		assertThat(Thread.interrupted()).as("sigue interrumpido").isTrue();
		assertThat(store.attempts).isEmpty();
		assertThat(notifier.attempts).isEmpty();

		duringCheck = NADA;
		duringOtherLog = NADA;
		beforeStateChange = NADA;
		run(task, OK);
		assertThat(notifier.attempts).as("si hubiera pasado a DOWN, avisaría de la recuperación")
				.noneMatch(text -> text.contains("recuperado"));
	}

	// --- 14: falla la propia red final

	@ParameterizedTest
	@ValueSource(classes = {AlertException.class, NoClassDefFoundError.class, OutOfMemoryError.class})
	void siFallaElAvisoDeLaRedFinalNoSeEscapaNada(Class<? extends Throwable> type) {
		beforeStateChange = throwing(NoClassDefFoundError.class);
		duringSend = throwing(type);
		MonitorTask task = task(1);
		run(task, OK);
		run(task, OK);

		assertThat(notifier.attempts).hasSize(2);
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, NoClassDefFoundError.class, OutOfMemoryError.class})
	void siFallaElLogDeLaRedFinalAvisaIgualYNoSeEscapaNada(Class<? extends Throwable> type, CapturedOutput output) {
		MonitorTask task = task(1);
		beforeStateChange = throwing(type);
		duringOtherLog = throwing(type);
		int start = output.getErr().length();
		run(task, OK);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("fallo interno");
		assertOneErrLinePerFailedLog(start, output);
	}

	@ParameterizedTest
	@ValueSource(classes = {AlertException.class, NoClassDefFoundError.class, OutOfMemoryError.class})
	void siFallanElLogYElAvisoDeLaRedFinalNoSeEscapaNadaYAvisaDespues(Class<? extends Throwable> type) {
		MonitorTask task = task(1);
		beforeStateChange = throwing(NoClassDefFoundError.class);
		duringOtherLog = throwing(OutOfMemoryError.class);
		duringSend = throwing(type);
		run(task, OK);
		run(task, OK);
		assertThat(failedLogs).as("logs que han fallado").isPositive();
		assertThat(notifier.attempts).as("un intento por pasada").hasSize(2);

		beforeStateChange = NADA;
		duringOtherLog = NADA;
		duringSend = NADA;
		run(task, OK);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("fallo interno").contains("NoClassDefFoundError");
	}

	// --- 15: reintento del aviso de la red final

	@ParameterizedTest
	@ValueSource(classes = {AlertException.class, NoClassDefFoundError.class})
	void elAvisoDeLaRedFinalSeReintentaHastaQueTelegramLoAcepta(Class<? extends Throwable> type) {
		MonitorTask task = task(1);
		duringSend = throwing(type);
		beforeStateChange = throwing(OutOfMemoryError.class);
		run(task, OK);
		run(task, OK);
		assertThat(notifier.attempts).as("un intento por pasada").hasSize(2);

		beforeStateChange = NADA;
		run(task, OK);
		assertThat(notifier.attempts).as("también si la pasada termina bien").hasSize(3);
		assertThat(notifier.delivered).isEmpty();

		duringSend = NADA;
		run(task, OK);
		run(task, OK);
		assertThat(notifier.attempts).as("una vez aceptado, no se repite").hasSize(4);
		assertThat(notifier.delivered).hasSize(1);
		assertThat(notifier.delivered.get(0)).contains("servicio").contains("fallo interno")
				.contains("OutOfMemoryError");
		assertThat(store.attempts).as("no se guarda en la base").isEmpty();
	}

	// --- un intento fallido por pasada como mucho, contando la red final

	@Test
	void siYaFalloLaPendienteDelArranqueLaRedFinalNoLoIntentaOtraVez() {
		MonitorTask task = task(1, ServiceStatus.UP, "aviso de antes");
		duringSend = TELEGRAM_CAIDO;
		beforeStateChange = throwing(NoClassDefFoundError.class);
		run(task, OK);
		assertThat(notifier.attempts).containsExactly("aviso de antes");

		duringSend = NADA;
		beforeStateChange = NADA;
		run(task, OK);

		assertThat(String.join("\n", notifier.delivered)).containsOnlyOnce("aviso de antes")
				.containsOnlyOnce("fallo interno");
	}

	@Test
	void conDosAvisosPendientesHaceUnSoloIntentoFallidoYLuegoSalenLosDos() {
		MonitorTask task = task(1);
		duringSend = TELEGRAM_CAIDO;
		beforeStateChange = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(1);

		beforeStateChange = NADA;
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(2);
		run(task, FALLO);
		assertThat(notifier.attempts).hasSize(3);

		duringSend = NADA;
		run(task, FALLO);
		run(task, FALLO);

		assertThat(String.join("\n", notifier.delivered)).containsOnlyOnce("está DOWN")
				.containsOnlyOnce("fallo interno");
	}

	// --- la alerta pendiente va antes que el aviso de la red final

	@Test
	void siFallaLaPendienteElAvisoDeLaRedFinalEsperaALaPasadaSiguiente() {
		MonitorTask task = task(1);
		duringSend = TELEGRAM_CAIDO;
		run(task, FALLO);
		String down = notifier.attempts.get(0);
		beforeStateChange = throwing(NoClassDefFoundError.class);
		run(task, FALLO);
		assertThat(notifier.attempts).as("un solo intento, y es la caída").containsExactly(down, down);

		duringSend = NADA;
		run(task, FALLO);
		run(task, FALLO);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(0)).isEqualTo(down);
		assertThat(notifier.delivered.get(1)).contains("fallo interno");
		assertThat(row()).as("ya no queda nada pendiente").isEqualTo(DOWN);
	}

	@Test
	void pararVigiaDuranteUnFalloInternoNoEnviaLaPendiente() {
		MonitorTask task = task(1);
		duringSend = TELEGRAM_CAIDO;
		run(task, FALLO);
		String down = notifier.attempts.get(0);

		duringSend = NADA;
		beforeStateChange = interruptedAnd(throwing(NoClassDefFoundError.class));
		run(task, FALLO);

		assertThat(Thread.interrupted()).as("sigue interrumpido").isTrue();
		assertThat(notifier.attempts).containsExactly(down);
		assertThat(row()).as("la pendiente se conserva").isEqualTo(new SavedState(ServiceStatus.DOWN, down));
	}

	/** Si el estado cambiara antes, la pasada siguiente ya no vería el cambio. */
	@ParameterizedTest
	@CsvSource({"UP, está DOWN", "DOWN, recuperado"})
	void siFallaPrepararElTextoLaAlertaSaleEnLaPasadaSiguiente(ServiceStatus initial, String expected) {
		MonitorTask task = task(1, initial, null);
		CheckResult result = initial == ServiceStatus.UP ? FALLO : OK;
		try (MockedStatic<AlertText> text = mockStatic(AlertText.class, CALLS_REAL_METHODS)) {
			text.when(() -> AlertText.singleLine(anyString())).thenThrow(new OutOfMemoryError("simulado"));
			run(task, result);
		}
		assertThat(notifier.attempts).as("no se pudo preparar ningún texto").isEmpty();

		run(task, result);
		run(task, result);

		assertThat(notifier.delivered).filteredOn(alert -> alert.contains(expected)).hasSize(1);
	}

	// --- apoyo

	/** Lanza un fallo nuevo cada vez, con el secreto en su mensaje y su causa. */
	static Runnable throwing(Class<? extends Throwable> type) {
		return () -> raise(create(type));
	}

	/** Como {@link #throwing}, con una traza fija; sin puntos, vacía. */
	private static Runnable throwingAt(Class<? extends Throwable> type, StackTraceElement... trace) {
		return () -> {
			Throwable error = create(type);
			error.setStackTrace(trace);
			raise(error);
		};
	}

	private static Throwable create(Class<? extends Throwable> type) {
		Throwable error;
		try {
			error = type.getConstructor(String.class).newInstance("password=" + SECRET);
		} catch (ReflectiveOperationException e) {
			throw new IllegalArgumentException(e);
		}
		CausaPrivada cause = new CausaPrivada("token=" + SECRET);
		cause.setStackTrace(new StackTraceElement[]{DE_LA_CAUSA});
		error.initCause(cause);
		error.addSuppressed(new CausaPrivada("otra vez " + SECRET));
		return error;
	}

	private static void raise(Throwable error) {
		if (error instanceof Error fatal) {
			throw fatal;
		}
		throw (RuntimeException) error;
	}

	private static Runnable interruptedAnd(Runnable then) {
		return () -> {
			Thread.currentThread().interrupt();
			then.run();
		};
	}

	private static final class CausaPrivada extends RuntimeException {
		CausaPrivada(String message) {
			super(message);
		}
	}

	/**
	 * Llama a {@code onLog} con cada línea que MonitorTask va a escribir. Es un
	 * TurboFilter porque lo que lanza llega a quien escribe el log; un appender
	 * podría tragárselo. Hay que cerrarlo siempre: es global.
	 */
	static final class LogHook extends TurboFilter implements AutoCloseable {
		private final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		private final Consumer<String> onLog;

		LogHook(Consumer<String> onLog) {
			this.onLog = onLog;
			context.addTurboFilter(this);
		}

		@Override
		public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] params,
				Throwable error) {
			if (format != null && logger.getName().equals(MonitorTask.class.getName())) {
				onLog.accept(MessageFormatter.arrayFormat(format, params).getMessage());
			}
			return FilterReply.NEUTRAL;
		}

		@Override
		public void close() {
			context.getTurboFilterList().remove(this);
		}
	}
}
