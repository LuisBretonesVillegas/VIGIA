# Vigía v2: diseño

Contrato para construir la v2. Las reglas de trabajo están en `CLAUDE.md`.

## Problema

La v1 responde a "¿el servicio contesta ahora?". No ve un trabajo nocturno que falla en silencio.
Lo observable es su ausencia, y solo si se sabe cuándo debía haber terminado.

## Trabajo declarado

| Campo | Ejemplo | Uso |
|---|---|---|
| `id` | `dump-documentos` | Identificador estable: minúsculas, números y guiones; empieza por letra o número; 63 como mucho |
| `schedule` | `0 2 * * *` | Cron, en Europe/Madrid |
| `grace` | `PT2H` | Tolerancia tras la hora prevista, 7 días como mucho |
| `max_runtime` | `PT1H` | Máximo entre `start` y el final |
| `min_bytes` | `50MB` | Tamaño mínimo |
| `anomaly` | `0.5` | Desviación máxima respecto a la mediana reciente (entrega 2.4) |

Plazo = siguiente ejecución prevista tras el último éxito + `grace`. Sin éxitos, ver el inicio de vigilancia.
El cron se escribe con 5 campos; Vigía añade el de segundos que pide Spring.

Límite conocido: el plazo cuenta desde la hora en que llega el éxito. Si una copia se atasca y acaba
después de la hora prevista de la siguiente, cuenta como la siguiente. Se revisa con `max_runtime`.

Cambio de hora: si el minuto o la hora del cron llevan `*`, el trabajo se espera en las dos horas
repetidas de octubre y no se espera en la que falta en marzo. Si los dos son fijos, en octubre se
espera una vez, en la primera, y en marzo a las 03:00. Es la regla del cron de Debian.

## Estados

| Evento | Transición | Motivo de la alerta |
|---|---|---|
| Plazo vencido sin `success` | UP a DOWN | Ejecución no recibida |
| `fail` | UP a DOWN | El que envía el trabajo |
| `start` sin final tras `max_runtime` | UP a DOWN | Ejecución atascada |
| `success` con tamaño anómalo | UP a DOWN | Tamaño fuera de rango |
| `success` válido | DOWN a UP | Recuperado |

En los check-ins no hay `PENDING_DOWN`: la tolerancia ya va en el plazo. Los checks HTTP y ping
de la v1 no cambian.

## API (entrega 2.1)

| Método | Ruta | Uso |
|---|---|---|
| POST | `/api/v1/checkins/{id}/start` | Inicio, devuelve `run_id` |
| POST | `/api/v1/checkins/{id}` | Éxito, con metadatos JSON |
| POST | `/api/v1/checkins/{id}/fail` | Fallo, con motivo |

Token por trabajo en `Authorization`. Solo red interna, con TLS.

## Persistencia (entrega 2.0)

- PostgreSQL y migraciones con Flyway.
- Tabla de ejecuciones, en la que solo se añade, y tabla de estado por check.
- Al arrancar se recalculan los plazos desde el último éxito guardado.

La 2.0 va en cuatro pasos y no se divide más. La conexión es el último, para que nunca haya una vigilancia a
medias:

| Paso | Contenido |
|---|---|
| Memoria de los checks | El estado de HTTP y ping sobrevive a un reinicio. Hecho |
| Plazos y vigilante | Ejecuciones, plazos y vigilante de un trabajo. Hecho |
| Base caída | El 🟢 de HTTP y ping espera a guardarse, aviso si la base cae con Vigía en marcha y aviso de `REPEATED_DIFFERENT`. Hecho |
| Encender | Trabajos en el YAML, `retireMissing`, aviso de los retirados y de los que no se pueden comprobar, y conexión al arranque. Hecho: cierra la 2.0 en el código |

### Inicio de vigilancia y éxitos futuros

El plazo cuenta desde lo más reciente: el último éxito válido o el **inicio de vigilancia**, que es
cuando Vigía vio el trabajo por primera vez. Está vencido si ya es la hora del plazo o más tarde.

El inicio se guarda en `job_watch`, con una marca `retired`. Así se distinguen los dos casos:

| Caso | Marca | Inicio de vigilancia |
|---|---|---|
| Reinicio: el trabajo sigue declarado | No está retirado | No se mueve, haya tenido éxitos o esté vencido |
| Vigilado de nuevo: se quitó del YAML y ha vuelto | Está retirado | Pasa a ser la hora actual y se quita la marca |

Aparte, un inicio que quedó en el futuro se corrige a la hora actual.

Al arrancar, antes de comprobar nada, se retiran los que no están en el YAML (ver "Trabajos retirados").
Vigía tiene que arrancar al menos una vez sin el trabajo: si se quita y se repone sin arrancar entre
medias, cuenta como reinicio. Cambiar el `id` lo convierte en otro trabajo.

Un éxito fechado más de 5 minutos en el futuro se descarta para siempre: se apunta en
`job_run_discarded` y la ejecución original no se toca. Si solo se ignorase mientras es futuro, volvería
a contar al llegar esa fecha. Si el reloj va atrasado, se pueden descartar éxitos buenos y dar una alerta
falsa hasta el siguiente; se prefiere al silencio.

Límite conocido, aceptado por Luis el 2026-12-31: el descarte se hace al comprobar el trabajo. Si llega un éxito futuro y Vigía no comprueba
nada hasta después de esa fecha, ya no se distingue de uno bueno y puede retrasar la alerta hasta el plazo
siguiente. Hace falta que el reloj se adelante y que Vigía esté parado todo ese tiempo.

Si la base falla no hay respuesta, ni "en plazo" ni "vencido".

### Vigilante de un trabajo

Decidido por Luis el 2026-12-31:

- **Recuperarse exige dos cosas:** un éxito posterior al último que se conocía al caer, y estar en plazo. Por eso
  `job_state` guarda ese éxito. Cambiar el horario o atrasar el reloj no da un 🟢. Si ese éxito se descarta por
  futuro, la referencia baja al último válido.
- **Un 🟢 espera a estar guardado.** Si saliera sin guardar y Vigía se reiniciase, la base seguiría en DOWN y la
  caída siguiente no avisaría. Un 🔴 sale siempre y nunca lo retiene un 🟢 en espera.
- **Retirar un trabajo limpia su estado** en la misma sentencia: si vuelve, empieza sin DOWN ni alertas viejas.
- Si la base no responde al leer, el estado no cambia y no hay alerta del trabajo. Si dura, avisa la pasada (ver "Trabajos
  conectados y trabajos que no se pueden comprobar").

Límites conocidos:

- Si un 🔴 se envía sin poder guardarlo y Vigía se reinicia, puede repetirse o faltar su 🟢.
- Si Vigía muere entre enviar y guardar, el aviso se repite.
- Tras corregir un reloj adelantado, si llega un éxito antes de la primera pasada, recupera el siguiente.
- Si se cae y se recupera con un éxito que ya no está en plazo cuando Vigía lo mira, sigue siendo el mismo
  incidente: no hay segunda alerta.

### Recuperación sin guardar en los checks HTTP y ping

Igual que en los trabajos: el 🟢 espera a estar guardado y un 🔴 nunca espera. Si saliera sin guardar y Vigía se
reiniciase, la base seguiría en DOWN y la caída siguiente no avisaría. Los límites son los mismos que los del
vigilante de un trabajo cuando no se puede guardar.

Con la base caída, estos 🟢 se retrasan hasta que vuelva. Si tampoco se guardó el 🔴 y Vigía se reinicia, ese 🟢 no
sale nunca: se prefiere a perder el aviso de una caída.

### Aviso de base caída

Decidido el 2026-12-31 por Claude con permiso de Luis. Revisado y aceptado por Luis ese mismo día.

Cada 30 s, una sonda actualiza la hora en `database_probe`, una tabla suya de una
sola fila. Escribe en vez de leer, porque una base puede responder y no dejar guardar. Si no cambia exactamente
una fila, es un fallo.

- **Decide solo la sonda.** Tres fallos seguidos dan un 🔴 y el primer acierto, el 🟢. Antes contaban también los
  fallos al guardar los checks, y las dos señales se contradecían: salían avisos falsos o repetidos.
- **Va en su propio hilo**, así que una base colgada no quita sitio a los checks. Cada hilo tiene su conexión.
- **Permisos mínimos:** `vigia_app` solo puede actualizar esa hora. No puede leer la tabla, ni añadir ni borrar filas.
- **Límite de 5 s por sonda**, menor que el del socket (10 s). Así PostgreSQL cancela la sentencia. Si solo se cierra
  el socket, una fila bloqueada deja una sesión ocupada en cada pasada hasta agotar las conexiones de la base.

Límites conocidos:

- El estado del aviso vive en memoria, porque no se puede guardar en la base caída. Si Vigía se reinicia, puede
  repetirse el 🔴 o faltar su 🟢.
- Si la base funciona pero falla solo la tabla o la fila de un check, no hay aviso de base: queda en el log.
- El 🟢 de la base puede salir antes que los 🟢 de los checks que esperaban a guardarse.
- Con la base colgada, cada guardado espera hasta que vence su conexión. El 🔴 de un servicio puede tardar unos 6 s
  más, y hasta 36 s si caen ocho a la vez. Ya pasaba antes de este aviso.
- Si la red se congela, PostgreSQL corta la consulta, pero la sesión inactiva puede quedar abierta hasta que lo
  note. Se puede acotar en el servidor con `tcp_keepalives_*`. Con la base en la misma máquina es poco probable.
- Parar Vigía con la sonda bloqueada puede dejar una sesión esperando, 5 s como mucho.

### Límite de cada consulta

Decidido por Luis el 2026-12-31. PostgreSQL corta a los 5 s cada consulta de `vigia_app`, antes de que venza el socket
(10 s). Si solo se cierra el socket, la sesión sigue esperando una fila bloqueada. Se acumulaba una por pasada hasta
agotar las conexiones, y Vigía no podía reconectar al reiniciar.

- **Un solo sitio:** `connection-init-sql` en `application.properties`. Se ejecuta al abrir cada conexión, así que
  `VIGIA_DB_URL` no puede quitarlo. Puesto como `options` del pool, unas `options` en la URL lo borraban sin avisar.
- **Las migraciones no lo tienen:** van con `vigia_owner` por otra conexión, y cortarlas a medias sería peor. A cambio,
  una migración que espera un bloqueo deja una sesión en cada reintento del arranque. Por eso, la que altere una tabla
  existente empieza con su propio `SET LOCAL lock_timeout`, que limita la espera y no la duración.
- La sonda conserva además su límite propio de 5 s, que ya tenía su test.

### Resultados contradictorios

Decidido el 2026-12-31 por Claude con permiso de Luis. Revisado y aceptado por Luis ese mismo día.

Si una ejecución (`run_id`) llega dos veces con resultados distintos, vale el primero. Un fallo seguido de un éxito no
mueve el plazo ni recupera el trabajo. La contradicción queda en el log y sale un ⚠️ por Telegram.

- Quien recibe solo lo apunta. **Lo envía el vigilante del trabajo** en su siguiente pasada, con el mismo guardado y
  reintento que sus otros avisos, aunque la base no responda.
- El ⚠️ no adelanta un 🟢 que espera a estar guardado, y **no sale hasta que no queda otro aviso por enviar**. El mensaje
  tiene un tope de tamaño: con Telegram caído, muchos ⚠️ seguidos expulsaban un 🔴 pendiente.
- Cada ejecución avisa una vez, aunque se repita. Se recuerdan las últimas 100, para que la memoria no crezca.

Hecho, sin conectar: no recibe nada hasta la API de la 2.1.

Límites conocidos:

- Tras un reinicio, o después de otras 100 contradicciones, la misma puede avisar otra vez.
- Mientras el ⚠️ espera a la siguiente pasada, o a que salga otro aviso, solo está en memoria. Si Vigía se para, no
  sale. Queda en el log, y el resultado que vale ya está guardado.
- Recoger un ⚠️ añade un guardado a esa pasada. Con la base colgada, un 🔴 de la misma pasada puede tardar otros 10 s.

### Trabajos en el YAML

La sección `jobs` del `checks.yml` es opcional. Cada trabajo lleva `id`, `schedule` y `grace`, los tres entre comillas
si YAML pudiera tomarlos por otra cosa (`010` u `on`). Hay una plantilla en `checks.example.yml`.

- Sin sección o con `jobs: []` no hay trabajos. `jobs:` sin valor es un error, para no confundirlo con un olvido.
- En la raíz solo valen `checks` y `jobs`, y en un trabajo solo sus tres claves. Otra clave es un error: un `grase` mal
  escrito pasaría desapercibido.
- Una clave repetida es un error en cualquier nivel. Antes ganaba la última en silencio.
- Hasta la API de la 2.1, Vigía no arranca si hay trabajos: nadie podría avisar de sus ejecuciones y todos darían
  falsa alarma.

Aprobado por Luis el 2026-12-31. Decidido por Claude el 2026-12-31 y el 2027-01-01, pendiente de que Luis lo revise:

- `jobs` dentro de un check es un error: con la sangría de más, los trabajos se perderían sin aviso.
- `<<` no se admite en la raíz ni en un trabajo, porque podía tapar unos trabajos con otros. En un check, sí.
- Un nombre de check escrito como lista (`name: [web]`) deja de valer.
- Los errores salen recortados y sin caracteres invisibles, y un id no válido nunca se copia.

**Límite conocido:** las demás claves extra de un check se ignoran, como en la v1. Un `Jobs:` o `trabajos:` mal escrito
y además con sangría de más no da error.

### Trabajos retirados

Al arrancar, con el YAML ya validado entero, Vigía retira los trabajos guardados que no están en él y manda un ⚠️ con
la lista. Sin sección `jobs` los retira todos. Cada uno sale también en el log. Con un YAML inválido no toca la base.

La retirada y el aviso pendiente se guardan en la misma sentencia, en `job_watch.unreported_retirement` (V6). La marca
se borra después de enviar el aviso, así que un corte no lo pierde; si Vigía muere entre enviar y borrar, se repite.
Nombra 20 trabajos como mucho, dice siempre cuántos son y se intenta cada minuto.

Retirado y repuesto antes de poder avisar:

- El aviso sale igual, con la hora de la retirada y "ya se vigila otra vez".
- Si pasa varias veces, sale **solo la retirada más reciente**. Las anteriores quedan en el log.
- Una retirada más nueva que la avisada no se borra: la marca se quita solo si conserva la hora que se leyó.

**Volver a la versión anterior con la base en V6:** arranca, probado el 2027-01-01 con el código del commit 9838bf0.
Flyway solo avisa en el log de que la base es más nueva. No hay que deshacer la migración. Mientras funcione esa
versión, las retiradas no se avisan.

Un arranque con el YAML equivocado retira trabajos de verdad: el ⚠️ es la señal. Al reponerlos empiezan de cero.

Aprobado por Luis el 2026-12-31. Decidido por Claude el 2027-01-01, pendiente de que Luis lo revise: el tope de 20 y el
texto "ya se vigila otra vez".

### Trabajos conectados y trabajos que no se pueden comprobar

Todos los trabajos comparten un hilo, distinto del de los checks y del de la sonda. Cada minuto, una pasada los comprueba
de uno en uno. El pool tiene cuatro conexiones, una por hilo.

Si un trabajo pasa **más de 15 minutos** sin una lectura buena, sale un ⚠️, aunque la sonda de la base vaya bien.

- **Decide la pasada, al terminar**, con una sola señal: cuándo se leyó bien cada trabajo por última vez. Así una base
  caída da un aviso para todos y no uno por trabajo.
- **Se mide tiempo transcurrido**, no la hora del sistema: un salto del reloj no lo adelanta ni lo retrasa. Si nunca se
  leyó, cuenta desde el arranque.
- El ⚠️ nombra solo los que se suman, 20 como mucho, y dice siempre cuántos son. El 🟢 sale cuando no queda ninguno.

**Opción `--vigia.jobs-without-api=true`:** quita el bloqueo de arranque con trabajos, solo para pruebas. Desactivada por
defecto, solo la activa el valor `true` y deja una línea en el log en cada arranque. **Se quita en la 2.1.**

Límites conocidos:

- Si la base cae a mitad de una pasada, los trabajos ya leídos vencen una pasada después: pueden salir dos ⚠️.
- Con la base colgada, cada trabajo puede esperar varios segundos y la pasada se alarga. También con Telegram colgado:
  10 s por cada trabajo con un aviso pendiente. Con muchos trabajos, los avisos salen más tarde, pero no se pierden.
- El aviso vive en memoria. Tras un reinicio se cuentan otra vez los 15 minutos: puede repetirse el ⚠️ o faltar su 🟢.

Aprobado por Luis el 2026-12-31. Decidido por Claude el 2027-01-01, pendiente de que Luis lo revise: los textos, callar
las recuperaciones parciales y que solo `true` active la opción.

### Antes de instalar la 2.0

1. **Validar el `checks.yml` real con el jar nuevo**, sin tocar la base ni Telegram. El puerto 1 no lo usa nadie:

   ```bash
   timeout 20 env -u VIGIA_TG_TOKEN -u VIGIA_TG_CHAT java -jar vigia-nuevo.jar \
     --vigia.config=/opt/vigia/checks.yml --spring.datasource.url=jdbc:postgresql://127.0.0.1:1/validar
   ```

   Si llega a "base de datos no disponible", el archivo vale. Si no, sale el error con su motivo. La 2.0 es más estricta
   que la v1: rechaza claves desconocidas en la raíz y claves repetidas. No debe tener trabajos todavía.
2. **Copia del jar y del `checks.yml`:** `cp -p /opt/vigia/vigia.jar /opt/vigia/vigia-anterior.jar`, y lo mismo con el YAML.
3. **Base de datos.** Si aún no existe, prepararla como dice `deploy/env.example`. Si existe, parar Vigía y copiarla:
   `(umask 077; sudo -u postgres pg_dump -Fc vigia > vigia-antes.dump) && pg_restore -f /dev/null vigia-antes.dump`.
   Lo segundo la recorre entera, así que una copia cortada da error. Después, `echo $?` tiene que dar 0. Estos dos
   comandos no se han probado aquí: no hay cliente de PostgreSQL en el equipo de desarrollo.
4. **Instalar:** cambiar el jar y `systemctl restart vigia`.
5. **Qué mirar tras arrancar:** `systemctl status vigia` en marcha, `journalctl -u vigia -n 50` con "Vigía en marcha", el
   número de checks esperado y "0 trabajos", sin `ERROR`. A los 10 minutos, que siga igual y que `NRestarts` sea 0 en
   `systemctl show vigia -p NRestarts`. Si se puede, parar un servicio de prueba y ver su 🔴 y su 🟢.

**Volver atrás:** parar Vigía, reponer `vigia-anterior.jar` y el YAML, y arrancar. La base no se toca: una versión con
base arranca sobre la V6, y la v1 no usa base. La copia solo hace falta si se dañan los datos.

### Pendiente para la 2.1

- Conectar `RunReceiver`, que recibe las ejecuciones, con la API. Al hacerlo, quitar el bloqueo de arranque con trabajos
  y la opción `jobs-without-api`.
- Validar el id del trabajo antes de llegar a la base: longitud, formato, carácter NUL y Unicode mal
  formado.
- Limitar la frecuencia por cliente y decidir cómo se purga `job_run`: `vigia_app` no puede borrar.
- El límite de frecuencia tiene que cubrir también las repeticiones: repetir en rueda más de 100 contradicciones
  volvería a avisar de cada una y llenaría el log.
- Un fallo al guardar una ejecución se responde con un error genérico: el mensaje de la base puede llevar datos.
- `REPEATED_DIFFERENT` solo se devuelve con el token de ese trabajo ya validado. Si no, revelaría que existe.
- Un aviso atrasado no puede contar como el de hoy. Propuesta: aceptar solo un `run_id` emitido por
  `start` para ese trabajo, con caducidad.

## Alertas

Hasta la 2.5, por Telegram como en la v1. En la 2.5, la alerta se guarda en la misma transacción
que el cambio de estado y se envía a Alertmanager con reintentos (patrón outbox).

Con el heartbeat, revisar `-XX:+ExitOnOutOfMemoryError`: es una opción de la JVM, no exige más código.
Hasta entonces, si falta memoria, Vigía sigue vigilando.

Con el outbox, resolver también esto: una alerta que Telegram rechaza siempre atasca las siguientes
de ese check, porque se reintenta sin fin y ocupa el único envío de cada pasada.

## Después: v3, la app

Panel, avisos propios y tickets leídos por un modelo local. **No forma parte de la v2.** No se
prepara nada para ella todavía.
