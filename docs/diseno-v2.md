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
| `max_runtime` | `PT1H` | Opcional. Máximo entre `start` y el final, 7 días como mucho |
| `anomaly` | `"0.5"` | Opcional. Caída máxima del tamaño respecto a su referencia (entrega 2.4) |
| `size_since` | `"2027-01-10"` | Opcional. Solo cuentan los tamaños desde ese día (entrega 2.4) |

Plazo = siguiente ejecución prevista tras el último éxito + `grace`. Sin éxitos, ver el inicio de vigilancia.
El cron se escribe con 5 campos; Vigía añade el de segundos que pide Spring.

Límite conocido: el plazo cuenta desde la hora en que llega el éxito. Si una copia se atasca y acaba
después de la hora prevista de la siguiente, cuenta como la siguiente. Con `max_runtime` ya ha salido antes el 🔴 del atasco.

Cambio de hora: si el minuto o la hora del cron llevan `*`, el trabajo se espera en las dos horas
repetidas de octubre y no se espera en la que falta en marzo. Si los dos son fijos, en octubre se
espera una vez, en la primera, y en marzo a las 03:00. Es la regla del cron de Debian.

## Estados

| Evento | Transición | Motivo de la alerta |
|---|---|---|
| Plazo vencido sin `success` | UP a DOWN | Ejecución no recibida |
| `fail` | UP a DOWN | El trabajo ha avisado de que falló |
| `start` sin final tras `max_runtime` | UP a DOWN | Ejecución atascada |
| `success` con tamaño anómalo | UP a DOWN | Tamaño fuera de rango |
| `success` válido | DOWN a UP | Recuperado |

`start` y `max_runtime`, en la entrega 2.2. El tamaño anómalo, en la 2.4. El mínimo de bytes lo exige el script, no Vigía.

En los check-ins no hay `PENDING_DOWN`: la tolerancia ya va en el plazo. Los checks HTTP y ping
de la v1 no cambian.

## API (entrega 2.1)

Plan aprobado el 2027-01-01. Las decisiones de esta sección son **por Claude con permiso de Luis, pendientes de que lo
revise**. Esta sección basta para construir la entrega sin haber visto la conversación en que se decidió.

### Pasos de la 2.1

No se divide más. Cada commit lleva tests primero, suite completa y `seguridad` antes de hacerlo.

| Paso | Commits | Estado |
|---|---|---|
| Sacar la clave | 1. Modo `--vigia.migrate` y migración V7. 2. Vigía valida la versión sin `vigia_owner`; unidad y `env.example` | Hecho |
| El fallo avisa | 3. Un `fail` da 🔴 en la pasada siguiente | Hecho |
| Abrir la puerta | 4. Tokens en el YAML. 5. Servidor TLS, contrato y límites, sin conectar. 6. Conectarlo y quitar el bloqueo | Hecho |
| Volcados | 7. Script común de aviso y volcados de PostgreSQL y MariaDB. 8. Guía y cierre | Hecho |

`rompedor` da una sola vuelta, **al final del commit 6**: el riesgo está en la API. Da otra solo si encuentra algo grave.
Al segundo fallo grave en el mismo sitio, se para y se simplifica. Los volcados se prueban con uno roto a propósito.

**La 2.1 queda cerrada en el código el 2027-01-02.** Un test arranca Vigía entera, con su API y una base de verdad: un volcado cortado a
propósito da un 🔴 y el siguiente bueno un 🟢, en PostgreSQL y en MariaDB. Queda para Luis:

- **Instalarla y repetir esa prueba con los programas reales**, pasos G, H e I de "Conectar los trabajos". Los tests usan dobles de
  `pg_dump`, `pg_restore` y `mariadb-dump`. Tampoco se han probado el Java del LXC ni las unidades de systemd.
- Revisar las decisiones marcadas como pendientes en esta sección y el aplazamiento de abajo.

### Aplazado, y choca con `CLAUDE.md`

**Aplazamiento decidido por Claude, pendiente de que Luis lo revise**, porque `CLAUDE.md` los pide:

| Qué | Cuándo | Por qué |
|---|---|---|
| Bytes, duración, sha256 y código de salida, y `min_bytes` | Resuelto en la 2.4 | Solo se envían los bytes. Lo demás no lo usa nadie |
| Motivo del fallo | Sin fecha | Es texto ajeno que acabaría en Telegram. El 🔴 dice que el trabajo avisó de que falló |
| Purga de `job_run` | Aplazada otra vez en la 2.4 | Una copia diaria son 365 filas al año. Purgar daría a Vigía permiso para borrar historial |

### Servidor

- **`HttpsServer` del JDK**, sin dependencias nuevas. Descartado Spring Web: trae Tomcat y JSON para dos rutas.
- Probado el 2027-01-01 con el JDK 25 y `sun.net.httpserver.maxReqTime=5`: corta cabeceras, cuerpos y saludos TLS a medias
  en 5 o 6 s, y las conexiones mudas en unos 10 s. Con la cola llena cierra la conexión y sigue funcionando. Falta
  probarlo con el Java del LXC.
- Esas propiedades del JDK se leen una sola vez: se fijan en el código, antes de usar el servidor.
- **Sin dirección por defecto.** Necesita `vigia.api.address`, `vigia.api.cert` y `vigia.api.key`; `vigia.api.port` es
  8443 si no se indica. La dirección es una IPv4 escrita con números, privada o de loopback. Nunca `0.0.0.0` ni un nombre.
- **TLS siempre**, sin opción de HTTP: en claro, quien escuche la red roba el token y da por buena una copia rota. El
  certificado es propio, en PEM, y se lee con `PemSslStoreBundle` de Spring Boot. Descartado Caddy delante: el tramo
  entre Caddy y Vigía iría en claro si están en contenedores distintos.
- Al arrancar se comprueba que la clave es la de ese certificado. Uno caducado arranca y lo dice el log: no arrancar
  dejaría también los checks sin vigilar.

| Configuración | Qué hace Vigía |
|---|---|
| Sin trabajos y sin API | Arranca y no abre ningún puerto |
| API a medias, o certificado que no vale | No arranca y dice qué falta |
| Trabajos sin API, o un trabajo sin `token_sha256` | No arranca y dice qué falta |
| API completa | Arranca y escucha solo en esa dirección |

Todo esto se comprueba antes de esperar a la base. Ningún mensaje copia un hash ni el contenido de la clave.

### Tokens

- Uno por trabajo, de 256 bits al azar. En el YAML solo va su SHA-256, en `token_sha256`: 64 cifras hexadecimales en
  minúscula. Dos trabajos con el mismo hash son un error. Basta SHA-256 porque el token es aleatorio, no una contraseña.
- Se compara con `MessageDigest.isEqual`. Si el trabajo no existe o su id no vale, se compara con un hash falso. Trabajo
  inexistente, token malo, token de otro trabajo y cabecera ausente dan **el mismo 401**, con cuerpo vacío.
- Se genera en el equipo de la copia, con `id` y la carpeta `/root/.vigia` (permisos 700) ya creados. El token no sale por
  pantalla, en el historial ni en `ps`. La segunda orden enseña el hash, que es lo que va al YAML:

  ```bash
  (umask 077; printf 'Authorization: Bearer %s\n' "$(openssl rand -hex 32)" > /root/.vigia/$id.header)
  sed 's/^Authorization: Bearer //' /root/.vigia/$id.header | tr -d '\n' | sha256sum
  ```
- **Rotar:** crear otro archivo, cambiar el hash, reiniciar Vigía y sustituir el archivo, lejos de la hora de la copia.
  Descartado aceptar dos hashes a la vez: un token viejo podría quedarse olvidado.

Límite conocido: el token y su hash tienen la misma forma. Si alguien pega el token en `token_sha256`, Vigía no lo nota al
arrancar: los avisos dan 401 y sale 🔴. La guía lo advierte en su paso D.

### Contrato

| Método | Ruta | Uso |
|---|---|---|
| POST | `/api/v1/checkins/{id}` | Terminó bien |
| POST | `/api/v1/checkins/{id}/fail` | Terminó mal |
| POST | `/api/v1/checkins/{id}/start` | Ha empezado. Su cuerpo es solo `run_id=<uuid>`: ver la entrega 2.2 |

Cabecera `Authorization: Bearer <token>`. Cuerpo `run_id=<uuid>&finished_at=<segundos Unix>`: los dos campos son
obligatorios, una vez cada uno. Desde la 2.4, el éxito admite además `&bytes=<número>` al final. Descartado JSON: exige otra librería.

| Código | Significado |
|---|---|
| 204 | Guardado, o repetido con el mismo resultado |
| 400 / 413 | Cuerpo mal formado / de más de 1 KB |
| 401 | Token malo o trabajo inexistente |
| 404 / 405 | Otra ruta / otro método |
| 409 | El mismo `run_id` con otro resultado: vale el primero |
| 422 | `finished_at` de hace más de 15 minutos o más de 5 en el futuro, o falta `bytes` en un trabajo con `anomaly` |
| 429 | Demasiadas peticiones, con `Retry-After` |
| 503 | No se ha guardado: reintentar. Sin detalles de la base |

- **Orden:** límite por IP, ruta y método, token, límite por trabajo, cuerpo, hora y guardar. El 409 y el 422 solo salen
  con el token ya validado: antes revelarían que el trabajo existe.
- **Idempotencia:** el script crea el `run_id` una vez y lo repite en cada reintento.
- **Aviso atrasado:** `finished_at` evita que el aviso de ayer cuente como el de hoy. Un reloj mal puesto da 🔴, no
  silencio. Descartado un `run_id` emitido por `start`: exige otra tabla y otra llamada.
- **El aviso nunca estropea la copia:** `curl` lleva `--cacert` (nunca `-k`), `-H @archivo`, tiempo máximo y unos 10
  minutos de reintentos, menos que los 15 del margen. Si no lo consigue, el volcado se conserva, lo dice en stderr y el
  script termina distinto de 0.

### Límites de la API

- 5 s para recibir la petición, 30 s para responderla, cabeceras de 8 KB, 32 conexiones, 4 hilos propios y una cola de 16.
  Cada respuesta cierra su conexión. Los 30 s cuentan la espera del guardado: con 5, el 503 no llegaría a salir.
- 30 peticiones por minuto por IP, antes de mirar el token, y 10 por trabajo, después. Cuentan las repeticiones. La
  memoria de IP tiene un tope. Los 401 dejan una línea de log por minuto como mucho, con cuántos han sido.
- **Un solo guardado a la vez**, con su conexión: el pool pasa de 4 a 5. Si sigue ocupado a los 5 s, responde 503.
- El error de la base va al log con `DatabaseErrors.describe`, nunca a la respuesta.
- **Al parar**, no empieza ningún guardado nuevo y el que esté a medias termina y responde, con 20 s como mucho.

Límites conocidos:

- Un equipo de la red puede saturar la API. Causa falsos 🔴, nunca un silencio, y no frena los checks.
- Un aviso reintentado justo después de la siguiente hora prevista cuenta como el de esa hora.
- Si el certificado caduca, los trabajos no pueden avisar y sale 🔴.
- Un cuerpo de más de unos 64 KB se corta sin que el 413 llegue siempre. No se guarda.
- Las peticiones que el JDK no entiende reciben su propio 400, sin pasar por el límite por IP. No llegan al token.
- El límite cuenta por minutos fijos: entre el final de uno y el principio de otro caben dos tandas seguidas.
- Con 1024 IP distintas en un minuto, una nueva recibe un 429 hasta el siguiente. Es el tope de la memoria.

### Avisos que llegan cambiados de orden (commit 5)

Decidido por Claude el 2027-01-02, pendiente de que Luis lo revise. Una ejecución acaba bien y recibe un 503, la siguiente
falla y se guarda, y después entra el reintento de la primera: ese éxito viejo no puede tapar el fallo.

- **Manda la hora de fin**, que se guarda en `job_run.finished_at` (V8). Solo se compara con las del mismo trabajo, que salen
  del mismo reloj. Por eso da igual que ese reloj y el de Vigía difieran: una copia buena posterior recupera siempre.
- **Un éxito que terminó antes que un fallo ya guardado, o en el mismo segundo, se guarda y se descarta** en la misma
  sentencia, en `job_run_discarded`, que ya existía. Responde 204: reintentarlo no cambiaría nada. Queda en el log.
- **Al revés, igual:** un fallo viejo que llega después de una copia buena posterior no cuenta. Si no, daría un 🔴 que esa
  copia ya no podría quitar. Con la misma hora, manda el fallo.
- El plazo sigue contando desde la hora de llegada.
- **Descartado:** comparar con la hora de llegada del fallo (son dos relojes, y unos segundos de diferencia impedirían
  recuperarse o dejarían pasar el éxito viejo), ordenar todo por `finished_at` (el plazo dependería de un reloj ajeno) y
  rechazar el éxito viejo con un error (el script reintentaría 10 minutos para nada).

Límite conocido: si el reloj del equipo de la copia se atrasa entre dos ejecuciones más de lo que las separa, se toman por
cambiadas de orden. Con copias diarias no pasa. Si se relanza a mano justo después de corregir el reloj, una copia buena
puede no recuperar o un fallo puede no avisar hasta la ejecución siguiente.
Lo mismo pasa si se atrasa el reloj de Vigía, porque entre los avisos que cuentan manda la hora de llegada.

### Conectar (commit 6)

- `VigiaRunner` abre la API al final, y `destroy()` la cierra antes de parar a los vigilantes. Cada aviso pasa por el
  `RunReceiver` de su trabajo, con el mismo `JobTask` que lo vigila.
- **La API se abre cuando el inicio de vigilancia de cada trabajo ya está guardado.** Un `fail` anterior a ese inicio no
  cuenta, así que uno que llegase antes de la primera pasada de un trabajo nuevo se perdería.
  Por eso ese inicio se guarda al arrancar, junto con las retiradas, y no en la primera pasada.
- **Si la API no se puede abrir** (puerto ocupado, dirección que aún no existe), Vigía vigila igual, manda un 🔴 y lo reintenta
  cada minuto. Al abrirla, un 🟢. Descartado no arrancar: systemd lo reiniciaría sin fin y los checks quedarían sin vigilar,
  en silencio. Ese 🔴 vive en memoria, como el de la base.
  Límite conocido: si falla a medio abrir, ya con el puerto cogido (sin memoria o sin hilos), el JDK no lo suelta y los
  reintentos no sirven: el 🔴 se queda hasta reiniciar Vigía. Los checks y los plazos siguen.
- El bloqueo de arranque y `--vigia.jobs-without-api` ya no existen: con trabajos, hace falta la API.

### Volcados (commits 7 y 8)

Tres archivos en `deploy/`: `vigia-job.sh`, la parte común, y `vigia-dump-postgres.sh` y `vigia-dump-mariadb.sh`, que la cargan.

- **Un volcado es bueno si** el programa termina con 0 (también dentro de la tubería), llega al mínimo de bytes y se lee
  entero: `pg_restore --file=/dev/null` en PostgreSQL, y en MariaDB `gzip -t` y la línea final `Dump completed`.
- Se escribe con otro nombre y se renombra al final. Cada volcado tiene su propio nombre, así que nunca pisa otro.
- **Todo sale por un solo sitio**, que da por malo el volcado mientras no se demuestre lo contrario. Un error, una señal o el
  disco lleno acaban en `/fail`. De un volcado malo solo se borra el archivo a medias de esa ejecución.
- **Sin aviso no hay éxito:** reintenta unos 10 minutos con el mismo `run_id` y la misma hora de fin, y termina con 2 aunque
  el volcado sea bueno. El plan decía salir con el código de la copia; lo cambió el encargo del 2027-01-02, para que systemd
  o cron también lo noten.

Decidido por Claude el 2027-01-02, pendiente de que Luis lo revise:

- **Dos a la vez:** la segunda se retira con 75 y **no avisa**. Descartado un `/fail`: llegaría con una hora posterior al final
  de la primera y taparía su éxito.
- **Una señal durante el aviso no lo corta.** El éxito puede haber llegado ya, y un `/fail` con el mismo `run_id` no valdría.
- **`--capath /dev/null`:** con solo `--cacert`, el curl de Debian acepta también los certificados del sistema.
- El mínimo de bytes es obligatorio: un volcado de una base vacía está completo y se lee bien.
- La conexión va en un archivo por trabajo. Descartado `PGPASSWORD`: las variables de un proceso se pueden leer en `/proc`.

Límites conocidos:

- Con `kill -9` o un corte de luz no hay `/fail`: avisa el plazo. Puede quedar un archivo oculto `.ID.partial.*`, que se borra a mano.
- Que un volcado se lea entero no demuestra que se restaure bien. Eso solo lo dice una restauración de prueba.
- El volcado de PostgreSQL no lleva los roles ni sus claves, que son del servidor y no de la base.
- Si la carpeta es un punto de montaje y el disco no está montado, el volcado se guarda en el disco del sistema.
- **Pendiente, borrar los volcados viejos:** el plan no lo incluye. Hasta entonces se acumulan y se borran a mano.
- **Sin probar con los programas reales:** en el equipo de desarrollo no hay `pg_dump`, `pg_restore` ni `mariadb-dump`. Los tests
  usan dobles, con bash, curl y gzip de verdad. El disco lleno se imita con un límite de tamaño de archivo.

### La clave de `vigia_owner`, fuera de Vigía

El proceso que escucha en la red no puede cambiar tablas. Migrar es otra orden del mismo jar.

- **`--vigia.migrate`** migra y termina. No vigila, no lee el YAML ni usa Telegram. Solo escribe cuántas migraciones ha
  aplicado o un error sin la URL ni la clave. Termina distinto de 0 ante cualquier fallo.
- `VIGIA_DB_URL` tiene que ser `jdbc:postgresql://servidor:puerto/base` (el puerto es opcional). Otra forma se rechaza sin
  copiarla: con un puerto mal escrito, el driver lo copiaba en su log.
- Lo lanza Luis en cada actualización con `systemctl start vigia-migrate`. Esa unidad no arranca sola. Su clave va en
  `/etc/vigia/migrate.env` (root, 600) y usa otro usuario (`DynamicUser`, por probar en el LXC). Descartado migrar en cada
  arranque con `ExecStartPre`: la clave se usaría siempre.
- **Vigía solo valida la versión**, como `vigia_app`, con `validate` de Flyway. La V7 le da lectura del historial.

| Base | Qué hace Vigía |
|---|---|
| En su versión, o más nueva | Arranca |
| Vacía, atrasada o con migraciones distintas | No vigila. Reintenta cada 10 s y al minuto manda un 🔴 con la orden que hay que ejecutar. Al migrar, sigue sola |
| No responde | Igual, con el aviso de base caída |
| `VIGIA_DB_MIGRATION_PASSWORD` sigue en su entorno | No arranca y dice de dónde quitarla |

Cada causa avisa una vez como mucho. Si la base estaba caída y vuelve atrasada, sale también el aviso con la orden.
`systemctl start vigia-migrate` se corta a los 10 minutos. La unidad no se ha probado con systemd: se hará al instalar.

Límites conocidos:

- Vigía solo rechaza esa variable. Si en `/etc/vigia/env` se pone `vigia_owner` en `VIGIA_DB_USER` o en `SPRING_FLYWAY_USER`, lo
  usaría. Las plantillas no lo hacen.
- Si a `vigia_app` le falta permiso para conectar, el 🔴 también manda migrar y eso no lo arregla: revisar los `GRANT` de
  `deploy/env.example`.

### Un `fail` avisa

Hasta ahora un `fail` se guardaba y el 🔴 esperaba al plazo.

- **Un solo estado por trabajo.** Cae si el plazo vence o si hay un `fail` posterior al último éxito y al inicio de
  vigilancia. Las dos cosas seguidas son un incidente y dan un 🔴. Solo recupera un éxito posterior, y en plazo.
- **Se decide leyendo la base en cada pasada**, no al recibir el aviso. Así un `fail` no se pierde si la base va lenta,
  si falla la lectura o si Vigía se reinicia.
- Un `fail` con fecha de más de 5 minutos en el futuro cuenta en la pasada que lo ve y después se descarta: si no, ningún
  éxito sería posterior y el trabajo no se recuperaría nunca.
  Ese descarte es la última consulta de la pasada: si algo falla antes, la siguiente vuelve a ver el `fail`.
- El texto dice la hora del `fail` y no la del plazo, aunque los dos se vean a la vez.

Límites conocidos:

- Con un reloj adelantado más de 5 minutos, un `fail` puede descartarse sin dar 🔴: si Vigía se para entre descartarlo y guardar
  el estado, si se pierde la respuesta de la base al descartar, o si llega a mitad de la pasada. Queda el 🔴 del plazo.
- Quien tenga el token de un trabajo puede alternar `fail` y éxito y causar un aviso por minuto, solo de ese trabajo.
- Si un `fail` y un éxito llegan entre dos pasadas, no hay 🔴. Lo último que se sabe es que terminó bien.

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
- **Las migraciones no lo tienen:** van con `vigia_owner` en otra orden (`--vigia.migrate`), y cortarlas a medias sería peor.
  Solo las corta el socket a los 10 s sin respuesta, y la sesión puede quedarse esperando un bloqueo. Por eso, la que
  altere una tabla existente empieza con su propio `SET LOCAL lock_timeout`, que limita la espera y no la duración.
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

Límites conocidos:

- Tras un reinicio, o después de otras 100 contradicciones, la misma puede avisar otra vez.
- Mientras el ⚠️ espera a la siguiente pasada, o a que salga otro aviso, solo está en memoria. Si Vigía se para, no
  sale. Queda en el log, y el resultado que vale ya está guardado.
- Recoger un ⚠️ añade un guardado a esa pasada. Con la base colgada, un 🔴 de la misma pasada puede tardar otros 10 s.

### Trabajos en el YAML

La sección `jobs` del `checks.yml` es opcional. Cada trabajo lleva `id`, `schedule`, `grace` y `token_sha256`, entre
comillas si YAML pudiera tomarlos por otra cosa (`010`, `on` o un hash solo con cifras). Hay una plantilla en `checks.example.yml`.

- Sin sección o con `jobs: []` no hay trabajos. `jobs:` sin valor es un error, para no confundirlo con un olvido.
- En la raíz solo valen `checks` y `jobs`, y en un trabajo solo sus cuatro claves. Otra clave es un error: un `grase` mal
  escrito pasaría desapercibido.
- Una clave repetida es un error en cualquier nivel. Antes ganaba la última en silencio.
- Con trabajos y sin la API configurada, Vigía no arranca: nadie podría avisar y todos darían falsa alarma.

Aprobado por Luis el 2026-12-31. Decidido por Claude el 2026-12-31 y el 2027-01-01, pendiente de que Luis lo revise:

- `jobs` dentro de un check es un error: con la sangría de más, los trabajos se perderían sin aviso.
- `<<` no se admite en la raíz ni en un trabajo, porque podía tapar unos trabajos con otros. En un check, sí.
- Un nombre de check escrito como lista (`name: [web]`) deja de valer.
- Los errores salen recortados y sin caracteres invisibles, y un id no válido nunca se copia. Cualquier texto con 32 o más
  cifras hexadecimales seguidas sale como "(hash oculto)", aunque esté en otra clave o en un check.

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
de uno en uno. El pool tiene seis conexiones: una por cada hilo que usa la base y otra para la API, que guarda de uno en uno.

Si un trabajo pasa **más de 15 minutos** sin una lectura buena, sale un ⚠️, aunque la sonda de la base vaya bien.

- **Decide la pasada, al terminar**, con una sola señal: cuándo se leyó bien cada trabajo por última vez. Así una base
  caída da un aviso para todos y no uno por trabajo.
- **Se mide tiempo transcurrido**, no la hora del sistema: un salto del reloj no lo adelanta ni lo retrasa. Si nunca se
  leyó, cuenta desde el arranque.
- El ⚠️ nombra solo los que se suman, 20 como mucho, y dice siempre cuántos son. El 🟢 sale cuando no queda ninguno.

Límites conocidos:

- Si la base cae a mitad de una pasada, los trabajos ya leídos vencen una pasada después: pueden salir dos ⚠️.
- Con la base colgada, cada trabajo puede esperar varios segundos y la pasada se alarga. También con Telegram colgado:
  10 s por cada trabajo con un aviso pendiente. Con muchos trabajos, los avisos salen más tarde, pero no se pierden.
- El aviso vive en memoria. Tras un reinicio se cuentan otra vez los 15 minutos: puede repetirse el ⚠️ o faltar su 🟢.

Aprobado por Luis el 2026-12-31. Decidido por Claude el 2027-01-01, pendiente de que Luis lo revise: los textos y callar
las recuperaciones parciales.

### Antes de instalar

Guía única. Vale para pasar **de la v1 directamente a la 2.1**: la 2.0 no está instalada. No se instala hasta cerrar la
2.1. Los pasos de la API están en "Conectar los trabajos".

1. **Java del LXC:** `java -version` tiene que dar 21 o más, y `java --list-modules | grep jdk.httpserver`, una línea.
2. **Validar el `checks.yml` real con el jar nuevo**, sin trabajos, sin tocar la base ni Telegram. El puerto 1 no lo usa
   nadie:

   ```bash
   timeout 20 env -u VIGIA_TG_TOKEN -u VIGIA_TG_CHAT java -jar vigia-nuevo.jar \
     --vigia.config=/opt/vigia/checks.yml --spring.datasource.url=jdbc:postgresql://127.0.0.1:1/validar
   ```

   Si llega a "base de datos no disponible", el archivo vale. Si no, sale el error con su motivo. La v2 es más estricta
   que la v1: rechaza claves desconocidas en la raíz y claves repetidas.
3. **Parar y copiar lo que hay:** `systemctl stop vigia`, `cp -p /opt/vigia/vigia.jar /opt/vigia/vigia-anterior.jar`, y lo
   mismo con el YAML y con `/etc/vigia/env`.
4. **Base de datos.**
   - Viniendo de la v1 no existe: crear los roles y la base vacía como dice `deploy/env.example`.
   - Si ya existe, copiarla:
     `(umask 077; sudo -u postgres pg_dump -Fc vigia > vigia-antes.dump) && pg_restore -f /dev/null vigia-antes.dump`.
     Después, `echo $?` tiene que dar 0. No se ha probado aquí: no hay cliente de PostgreSQL en el equipo de desarrollo.
5. **Claves, en dos archivos** (root, 600), con las plantillas de `deploy/`: la de `vigia_app` en `/etc/vigia/env` y la de
   `vigia_owner` **solo** en `/etc/vigia/migrate.env`.
6. **Instalar:** cambiar el jar, copiar `vigia.service` y `vigia-migrate.service` a `/etc/systemd/system/` y ejecutar
   `systemctl daemon-reload`.
   **El jar y su carpeta son de root:** `chown root:root /opt/vigia /opt/vigia/vigia.jar`, con permisos 755 y 644. Si `vigia`
   pudiera cambiar el jar, recibiría la clave de `vigia_owner` al migrar. Comprobarlo: `sudo -u vigia test -w /opt/vigia` y
   lo mismo con el jar tienen que fallar los dos.
7. **Migrar:** `systemctl start vigia-migrate`. Si falla, `journalctl -u vigia-migrate -n 20` dice por qué. No seguir
   hasta que termine bien.
8. **Arrancar sin trabajos:** `systemctl start vigia`. Mirar que `systemctl status vigia` esté en marcha y que
   `journalctl -u vigia -n 50` diga "Vigía en marcha", con el número de checks esperado, "0 trabajos" y sin `ERROR`. A los
   10 minutos, que siga igual y que `systemctl show vigia -p NRestarts` dé 0. Si se puede, parar un servicio de prueba y
   ver su 🔴 y su 🟢.
9. **La API y el primer trabajo:** sigue en "Conectar los trabajos". No seguir hasta que el paso 8 esté bien.
10. **Latido, métricas y espejo: apagados al instalar.** En `/etc/vigia/env` sus líneas siguen comentadas. Se encienden después, de uno en uno y en ese orden, con las guías de la 2.5.
    Una dirección de latido mal escrita impide arrancar, y entonces no se vigila nada; métricas o espejo mal puestos solo se apagan, con un `ERROR` en el log. Antes de cada cambio,
    `cp -p /etc/vigia/env /etc/vigia/env.anterior`, y después, mirar `systemctl is-active vigia` y el log. Si no dice `active`, reponer la copia y reiniciar.

**Actualizar más adelante:** los mismos pasos. El 5 ya está hecho.

**Volver atrás:** parar Vigía, reponer el jar, el YAML y `/etc/vigia/env` anteriores, y arrancar. La base no se toca: la v1
no la usa, y una versión con base arranca aunque la base sea más nueva. La copia solo hace falta si se dañan los datos.

### Conectar los trabajos

De uno en uno, y cada paso se comprueba antes del siguiente. `IP_DE_VIGIA` es la IP fija del LXC. Todo se ejecuta como root.

**A. Certificado, en el LXC de Vigía.** Vale 2 años:

```bash
cd /etc/vigia
(umask 077; openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 730 \
  -subj /CN=vigia -addext subjectAltName=IP:IP_DE_VIGIA -keyout api.key -out api.crt)
chown root:vigia api.key && chmod 640 api.key && chmod 644 api.crt
openssl x509 -in api.crt -noout -enddate -ext subjectAltName
sudo -u vigia test -r /etc/vigia/api.key && echo "vigia la lee"
```

- La última orden tiene que decir "vigia la lee". Si no, `/etc/vigia` no deja pasar a `vigia`: `chmod 755 /etc/vigia`, y comprobar que
  `env` y `migrate.env` siguen en 600 y de root.
- `api.key` no sale de este equipo. `api.crt` no es secreto: es lo que se copia a los equipos de las copias.
- **Apuntar en el calendario la fecha de `notAfter`, un mes antes.** Vigía solo avisa de la caducidad en su log, al arrancar.
  Para mirarlo: `openssl x509 -in /etc/vigia/api.crt -noout -checkend 2592000` (30 días).

**B. Abrir la API, aún sin trabajos.** Añadir a `/etc/vigia/env` y reiniciar con `systemctl restart vigia`:

```
VIGIA_API_ADDRESS=IP_DE_VIGIA
VIGIA_API_CERT=/etc/vigia/api.crt
VIGIA_API_KEY=/etc/vigia/api.key
```

`journalctl -u vigia -n 50` tiene que decir "API abierta en IP_DE_VIGIA:8443". Si sale el 🔴 de que no puede abrir su API, esa IP no es
la del LXC o el puerto está ocupado. El router no debe tener ninguna redirección hacia ese puerto.

**C. Preparar el equipo de la copia.** Hacen falta `bash`, `curl`, `openssl`, `gzip`, `flock` y el cliente de la base:
`pg_dump` y `pg_restore` (de la versión del servidor o más nuevos), o `mariadb-dump`.

1. La hora tiene que estar sincronizada (`timedatectl`): Vigía rechaza un aviso con más de 15 minutos de retraso o 5 de adelanto.
2. Copiar los scripts: `install -o root -g root -m 755 vigia-dump-*.sh /usr/local/sbin/` y
   `install -o root -g root -m 644 vigia-job.sh /usr/local/sbin/`. Van juntos en la misma carpeta.
3. `install -d -m 700 /root/.vigia`, copiar ahí `api.crt` y `echo https://IP_DE_VIGIA:8443 > /root/.vigia/url`.
4. La carpeta de los volcados, de root y solo suya: `install -d -o root -g root -m 700 /ruta/volcados`. Si otro usuario pudiera
   escribir en ella, podría cambiar un volcado o hacer que root escribiera en otro archivo.
5. Comprobar la red y el certificado: la primera orden tiene que dar 401, y la segunda un error de certificado (60):

   ```bash
   curl -q -s -o /dev/null -w '%{http_code}\n' --cacert /root/.vigia/api.crt --capath /dev/null -X POST \
     https://IP_DE_VIGIA:8443/api/v1/checkins/prueba
   curl -q -s -o /dev/null https://IP_DE_VIGIA:8443/; echo $?
   ```

**D. Token del trabajo.** En el equipo de la copia, con las dos órdenes de la sección "Tokens", después de `id=dump-documentos`. La
segunda enseña el hash.

> **En el YAML va el hash, nunca el token.** Los dos tienen 64 cifras y Vigía no los distingue. Si se pega el token, los avisos
> dan 401, sale 🔴 y el token queda escrito donde no debe: hay que crear otro. El token solo está en `ID.header`.

**E. Declarar el trabajo.** Añadirlo a `checks.yml` con el formato de `checks.example.yml`. El `schedule` es la hora de Madrid a la que se
lanzará de verdad, y `grace` cubre lo que tarda el volcado más 15 minutos. Guardar antes una copia del YAML: con un error, Vigía no
arranca y los checks quedan sin vigilar. Reiniciar y ver "1 trabajos" en el log. Comprobar el token
desde el equipo de la copia, sin guardar nada en Vigía:

```bash
curl -q -s -o /dev/null -w '%{http_code}\n' --cacert /root/.vigia/api.crt --capath /dev/null \
  -H @/root/.vigia/$id.header --data comprobar https://IP_DE_VIGIA:8443/api/v1/checkins/$id
```

**400 es lo correcto:** el token vale y el cuerpo no. Con 401, el hash o el `id` no son los suyos.

**F. Conexión con la base.** Con `(umask 077; nano /root/.vigia/$id.pg)`, o `$id.cnf` en MariaDB, y el contenido que dice la cabecera
de cada script. Mejor un usuario solo para copias:

- PostgreSQL: con permiso de conexión y el rol `pg_read_all_data`.
- MariaDB (permisos sin probar): `SELECT, SHOW VIEW, TRIGGER, EVENT, LOCK TABLES` sobre esa base. Para incluir las rutinas de otros usuarios hace falta además
  `SHOW CREATE ROUTINE` (desde la 11.3) o `SELECT` sobre `mysql.proc`. Sin él, mirar que no falte ninguna en el volcado.

**G. Provocar un fallo y ver su 🔴.** Un mínimo imposible hace que el volcado sea malo sin romper nada:

```bash
vigia-dump-postgres.sh $id /ruta/volcados 999999999999999; echo $?       # en MariaDB, la base al final
```

Tiene que dar 1, no dejar ningún archivo nuevo (`ls -la /ruta/volcados`) y en un minuto llegar **un** 🔴 "ha avisado de que falló".

**H. El volcado bueno y su 🟢.** La misma orden con un mínimo real, por ejemplo la mitad de lo que suele ocupar. Tiene que dar 0, dejar
el archivo y en un minuto llegar **un** 🟢. Si da 2, el volcado es bueno pero no ha avisado: el motivo está en la salida.

**I. Lo que no se ha podido probar en el equipo de desarrollo**, con los programas reales. Con `f` en el volcado del paso H:

| Qué | Orden | Tiene que dar |
|---|---|---|
| Un volcado de PostgreSQL cortado se detecta | `head -c -100 "$f" > /root/cortado; pg_restore --file=/dev/null /root/cortado; echo $?` | Distinto de 0 |
| La última línea de MariaDB es la esperada | `gzip -dc "$f" \| tail -n 1` | `-- Dump completed on ...` |
| Una contraseña mala falla y no se escribe | Cambiarla en `.pg` o `.cnf` y repetir H | 1, 🔴 y la clave no sale |
| La contraseña no está en los argumentos | Durante un volcado, `ps -ef \| grep dump` | Solo la ruta de su archivo |
| Disco lleno | `mkdir /root/lleno && mount -t tmpfs -o size=64k tmpfs /root/lleno`, y lanzar H con esa carpeta | 1 y 🔴 |
| Se restaura de verdad | Restaurarlo en una base nueva y vacía, nunca en la real | Están los datos |

Después de cada 🔴, repetir H para ver su 🟢. Al acabar, `umount /root/lleno`, y borrar esa carpeta y `/root/cortado`.

**J. Programarlo**, con cron o un timer de systemd, a la hora del `schedule`. `timedatectl` tiene que decir Europe/Madrid. En cron, con
la ruta completa: `/usr/local/sbin/vigia-dump-postgres.sh ID CARPETA MINIMO`. Con systemd, `TimeoutStopSec=11min`: si no, al apagar el equipo se
pierde un aviso a medias (saldría 🔴 por el plazo). A la mañana siguiente, comprobar que hay un volcado nuevo y ningún 🔴.
Solo entonces, el trabajo siguiente, desde el paso C en otro equipo o desde el D en el mismo.

**Renovar el certificado**, sin que se pierda ningún aviso. Probado en local que curl acepta los dos a la vez:

1. En el LXC, repetir A con otros nombres: `api-nuevo.key` y `api-nuevo.crt`.
2. En cada equipo de copias, **añadirlo** al viejo: `cat api-nuevo.crt >> /root/.vigia/api.crt`.
3. En el LXC, lejos de la hora de las copias, `mv` de los dos nuevos sobre `api.key` y `api.crt`, y reiniciar Vigía.
4. Repetir en cada equipo la comprobación del paso E: 400. Entonces dejar en su `api.crt` solo el nuevo.

Si la clave se hubiera filtrado, no dejar los dos: sustituir el certificado en todos los equipos en el momento.

**Quitar un trabajo:** primero su cron, después su entrada del YAML, y reiniciar. Sale un ⚠️ que lo nombra. Por último, borrar su
`.header` y su `.pg` o `.cnf`.

## Copias de Proxmox y rsync (entrega 2.2)

Plan aprobado el 2027-01-02 por el Claude de Windows con permiso de Luis. Todas las decisiones de esta sección son **por Claude con
permiso de Luis, pendientes de que lo revise**. Esta sección basta para seguir sin haber visto la conversación en que se decidió.

### Pasos de la 2.2

No se divide más. Cada commit lleva los tests primero, la suite completa y `seguridad` APTO.

| Paso | Commits | Estado |
|---|---|---|
| Ejecución atascada | 1. V9, `max_runtime` y motor. 2. Ruta `/start` | Hecho |
| Parte común | 3. Separar `vigia-job.sh` sin cambiar los volcados | Hecho |
| vzdump | 4. Hook y emisor | Hecho |
| rsync y cierre | 5. Script de rsync. 6. Guía y cierre | Hecho |

`rompedor` da **una sola vuelta en toda la entrega, al final del commit 5**, centrada en el hook, el emisor y rsync con borrado. Da otra solo
si encuentra algo grave. Al segundo fallo grave en el mismo sitio, se simplifica.

**La 2.2 queda cerrada en el código el 2027-01-02**, no en la realidad. El plazo vencido simulado lo prueban los tests con un reloj falso. Queda para Luis:

- **El plazo vencido real** (paso U de la guía) y todo lo de "Lo que no se puede probar aquí".
- Revisar las decisiones de esta sección, contestar si alguna copia usa rsync por SSH y hacer el cambio propuesto en `CLAUDE.md`.

### Fuentes

Leídas el 2027-01-02. Los números de línea son de `master` ese día. No se sabe qué versión de Proxmox tiene Luis.

- [`PVE/VZDump.pm`](https://github.com/proxmox/pve-manager/blob/master/PVE/VZDump.pm) y
  [`PVE/API2/VZDump.pm`](https://github.com/proxmox/pve-manager/blob/master/PVE/API2/VZDump.pm) (pve-manager, `d16ed476`). En la rama
  `stable-8`, `run_hook_script` es idéntica, y las fases y el orden del cerrojo son los mismos.
- [`PVE/Cmd.pm`](https://github.com/proxmox/pve-common/blob/master/src/PVE/Cmd.pm) (pve-common, `a1c4b90a`): cómo se ejecuta el hook.
- [`vzdump.adoc`](https://github.com/proxmox/pve-docs/blob/master/vzdump.adoc): la documentación solo dice que el hook existe.
- rsync: [manual](https://github.com/RsyncProject/rsync/blob/master/rsync.1.md),
  [`generator.c`](https://github.com/RsyncProject/rsync/blob/master/generator.c) y
  [`cleanup.c`](https://github.com/RsyncProject/rsync/blob/master/cleanup.c) (`0fd40bae`).

### `start` y `max_runtime`

- **Tabla** `job_start (job_id, run_id, received_at)`, V9, con clave `(job_id, run_id)` y solo SELECT e INSERT. No cabe en `job_run`: su clave es
  la misma y chocaría con el final.
- **Llamada:** `POST /api/v1/checkins/{id}/start`, con el mismo token. El cuerpo es solo `run_id=<uuid>`: manda el reloj de Vigía. Da 204
  también si se repite. Su límite de 10 por minuto es propio, para que los `start` no gasten el de los finales.
- **Regla única:** cuenta el último `start` posterior al inicio de vigilancia. Está abierto si su `run_id` no tiene final y no ha llegado
  después ningún éxito que cuente. Abierto durante `max_runtime` o más, es un atasco.

| Caso | Resultado |
|---|---|
| Final sin `start` | Vale igual. El `start` nunca es obligatorio |
| `start` repetido | 204, y conserva la primera hora |
| Dos `start` seguidos | Manda el último. El plazo sigue contando |
| `start` después de su final | 204 y sin efecto: ese `run_id` ya tiene final |
| Reinicio de Vigía a mitad | Se recalcula desde la hora guardada. Si venció con Vigía caída, un solo 🔴 |
| Atasco, y después plazo vencido o `fail` | Un solo 🔴: es el mismo estado DOWN |
| Atasco que acaba bien, tarde | 🟢. Otro `start` sin éxito no recupera |
| `start` con fecha futura (más de 5 minutos) | No cuenta |

- **Un `start` no puede ocultar ninguna alerta de las que ya había.** No entra en el cálculo del plazo ni en el de los fallos, y la tabla
  solo se lee si no hay ni fallo ni plazo vencido. Si esa lectura falla, todo lo demás sigue igual (también la recuperación) y a los 15 minutos
  sale el aviso de que no se puede comprobar ese trabajo.
- **`max_runtime`** es opcional, mayor que 0 y de 7 días como mucho. Sin él, los `start` se guardan y no alertan. Tiene que ser lo que tarda la
  copia más larga más 15 minutos (un final puede reintentarse 10), y menos que el intervalo entre copias.
- **¿Hacía falta?** Casi no: el plazo ya detecta cualquier atasco, pero más tarde. Cierra un hueco: una copia atascada que acaba después de la
  hora siguiente cuenta como la siguiente. Por eso va en su forma mínima, sin hora del cliente y sin tocar el cálculo del plazo.

Límites conocidos:

- Un éxito viejo que se reintenta justo después de un `start` nuevo lo cierra. Queda el plazo.
- El límite de 30 por minuto por IP es común: un cliente en bucle con `start` retrasa los finales de ese equipo, como con cualquier otra petición.
  Los scripts reintentan, y si un final se pierde queda el plazo.

### Parte común de los scripts

`vigia-job.sh` separa lo general (identificador, cerrojo, señales, ejecución y aviso) de lo propio del volcado. `vigia_job` conserva argumentos,
códigos y mensajes: `DumpScriptsTest` y `DumpScriptsAlertTest` pasan sin tocarlos. Los volcados no envían `start`.

El `start` de rsync sale en segundo plano y sin heredar el cerrojo, para no retrasar la copia ni bloquear la siguiente.

### vzdump: qué hace Proxmox

- **Fases del trabajo:** `job-init`, `job-start`, `job-end` y `job-abort`. **De cada máquina:** `backup-start`, `pre-stop`, `pre-restart`,
  `post-restart`, `backup-end`, `backup-abort` y `log-end`. Las del trabajo reciben solo la fase; las otras, además, el modo y el VMID.
- **Si el hook termina distinto de 0:** en `job-init` o `job-start` no se copia nada. En las fases de una máquina falla esa máquina, incluso en
  `backup-end`, con el archivo ya hecho. En `job-end` falla el trabajo. Solo `backup-abort` y `log-end` se quedan en aviso (1343 y 1382).
- **Si el hook falta o no es ejecutable,** es el mismo error (805 y 806): borrarlo sin quitarlo del trabajo para todas las copias.
- **Si el hook se cuelga,** vzdump espera sin límite: llama a `run_command` sin `timeout` (97) y lee hasta que se cierra la salida. Un proceso de
  fondo que herede esa salida lo bloquea igual, aunque el hook ya haya terminado.
- **`job-end` llega aunque falle una máquina** (1439 a 1445) y no dice que ha fallado. Cada máquina que falla pasa por `backup-abort`, y todas
  por `log-end`. Una interrupción acaba en `job-abort`.
- **El entorno llega vacío** (`local %ENV`, en `run_hook_script`): ni `PATH`. El hook no recibe el nombre del trabajo.
- **El cerrojo** (`/var/run/vzdump.lock`) es único para todo el nodo, y `job-init` se ejecuta **antes** de cogerlo: está en `new()`, y
  `API2/VZDump.pm` llama a `new()` (137), a `getlock` (140) y a `exec_backup` (154), por ese orden. Por tanto:
  - El `job-init` de una copia que espera puede llegar en mitad de otra. **No se usa.**
  - De `job-start` a `job-end` o `job-abort` nunca se mezclan dos copias del mismo nodo.
  - Un almacenamiento que no se activa, o un cerrojo que no llega, falla sin `job-start` ni `job-abort`. Avisa el plazo.

### vzdump: diseño

- **Dos archivos.** `vigia-vzdump-hook.example` es la plantilla de lo que llama vzdump: uno por trabajo, con su `id` y su mínimo de máquinas.
  Ejecuta `vigia-vzdump.sh` con la salida cerrada y un tope de 5 segundos, y **termina siempre con 0**, aunque `vigia-vzdump.sh` falte, esté roto
  o se cuelgue. El plan decía un enlace con el `id` en su nombre: así un error de nuestro código no llega a vzdump.
- **El hook no usa la red.** Apunta la fase en `/run/vigia` y lanza el emisor con `setsid`, fuera de vzdump. El emisor reintenta unos 10 minutos.
- **Solo se atienden** `job-start`, `backup-start`, `backup-end`, `backup-abort`, `log-end`, `job-end` y `job-abort`. Las demás salen al momento.
- **Los apuntes son de un proceso, no de un trabajo.** El archivo lleva el PID de vzdump y su hora de arranque, que no se repiten juntos. Una fase
  solo escribe en los de su propio vzdump, y `job-start` borra los de ese trabajo que dejó otro: con el cerrojo cogido, ya están muertos. Así
  ni una copia que espera, ni una manual, ni una cortada con `kill -9` cuentan en otra.
- **La copia es buena solo si** llega `job-end`, no hay ningún `backup-abort`, hay tantos `backup-start` como `backup-end` y como `log-end`, y se
  alcanza el mínimo de máquinas. Ese mínimo tiene que ser el número exacto: detecta que alguien las quitó del trabajo, o que una falló antes
  de `backup-start` y además se perdieron sus dos avisos. Si faltan los apuntes o no se pudo escribir uno, `/fail`.
- El `start` sale en `job-start`, no en `job-init`: el tiempo de espera del cerrojo no cuenta como copia.
- El hook se pone **en el trabajo, nunca en `/etc/vzdump.conf`**: ahí, una copia manual de una sola máquina lo usaría también.
- En un clúster, cada nodo necesita su propio `id`.
- El emisor escribe lo que pasa en el registro del sistema: `journalctl -t vigia-vzdump`.
- El hook se pone con `pvesh` (paso O de la guía). Solo puede `root@pam` (`API2/Backup.pm`, 43). Hacen falta `curl`, `setsid`, `timeout` y `logger` en el nodo, y `/root/.vigia` como en la 2.1.

Límites conocidos: si se corta la luz o se mata vzdump con `kill -9`, avisan `max_runtime` o el plazo. Un hook bloqueado en el
núcleo (disco del sistema colgado) no lo corta ni KILL: ahí no hay tope. Que vzdump diga que acabó bien no
demuestra que la copia se restaure. Un emisor cortado al apagar el equipo pierde el aviso, y sale 🔴 por el plazo.

### rsync: diseño (commit 5)

`vigia-rsync.sh ID ORIGEN DESTINO [MAXIMO_DE_BORRADOS]`, sobre la parte común. Ante la duda, no copia y avisa con `/fail`.

- **Marcas.** Luis crea `.vigia-origen` en el origen y `.vigia-destino` en el destino, con el `id` del trabajo dentro. Si falta una o no coincide, no
  copia: así se nota un disco sin montar o el disco equivocado. Tienen nombres distintos para que cambiar las dos rutas de orden, que copiaría lo
  viejo encima de lo nuevo, también se rechace. Ni se copian ni se borran, y el script no las crea nunca.
- **Origen vacío:** si no hay ningún archivo sin contar las marcas, aunque haya carpetas, no copia. Una carpeta puede ser el destino de un trabajo y el
  origen de otro, y llevar las dos.
- **Las carpetas se abren una vez y se usan abiertas** (`/proc/PID/fd/7` y `8`), no por su ruta. Lo que se comprueba es lo que se copia: si se
  desmonta a mitad, rsync no pasa a ver la carpeta vacía de debajo, ni escribe en ella. Un `umount` normal da "ocupado" mientras dura la copia.
- **Sin borrar por defecto.** Para borrar hay que dar un máximo, y el orden es este:
  1. Comprobar las marcas y que haya datos.
  2. Ensayo con `-n`, que cuenta los borrados. Si pasan del máximo, no copia nada. Tampoco si entre ellos hay una marca: es la
     carpeta de otro trabajo.
  3. Copiar **sin** `--delete`.
  4. Comprobarlo todo otra vez y repetir el recuento.
  5. Solo borrar: `--delete --delete-delay --existing --ignore-existing --max-delete`. Nunca `--ignore-errors`.
  6. Comprobar otra vez las carpetas y forzar la escritura en el disco con `sync -f`.
- **Cambio respecto al plan:** el plan copiaba y borraba en la misma llamada. Un 24 no frena `--delete` (`generator.c`, 365), así que un origen que
  se vaciara durante una copia de horas podría borrar hasta el máximo. Aparte, el borrado solo llega tras una copia completa y un recuento nuevo.
- **`rompedor`, dos vueltas.** La primera encontró tres fallos graves en rsync y ninguno en vzdump: la marca del destino contaba como dato, un origen
  montado dentro del destino se borraba, y un 24 en el ensayo sumaba los borrados dos veces. La segunda, que ese mismo montaje aún pisaba datos sin
  máximo. Se simplificó a una sola comprobación, probada después con montajes de verdad en los dos sentidos.
- **Códigos:** solo 0 es bueno. 23 es siempre un fallo. Con 24 (archivos que desaparecen) repite una vez, y otro 24 es un fallo. Al borrar no se
  repite. Si hay también un error real, rsync da 23 (`cleanup.c`, 236). 25 (límite de borrados), 30 y el resto son fallos.
- **Rutas:** completas y locales o montadas. Rechaza cualquier argumento de más: no se admiten opciones de rsync, y una ruta con espacios
  sin comillas se nota.
- **Una dentro de otra, o la misma:** se busca la carpeta de verdad (`find -samefile`) dentro de la otra, en los dos sentidos. Comparar las rutas
  no veía un montaje "bind". Cuesta recorrer las dos carpetas una vez más.
- **`-a` y nada más:** no conserva enlaces duros, ACL ni atributos extendidos.
- El `start` sale al empezar, con las marcas ya comprobadas. Si la copia acaba antes de que llegue, se corta: el final basta.

Límites conocidos:

- Es un espejo, no un histórico. Un archivo dañado en el origen sustituye al bueno del destino.
- rsync compara tamaño y fecha, no el contenido: un archivo cambiado sin que cambien los dos no se copia.
- Las marcas protegen la carpeta donde están. Si dentro del origen hay **otro** disco montado y falta, sus archivos cuentan como borrados: con
  máximo, lo frena solo ese máximo. Un trabajo por disco.
- No montar nada **dentro** del destino: lo que haya ahí se trata como copia y, con máximo, se puede borrar hasta ese máximo.
- Si el origen contiene `/root/.vigia`, los tokens acaban en la copia, y quien la lea puede falsificar avisos. No copiar `/root` con este script.
- Entre el segundo recuento y el borrado pasan unos segundos. Si el origen se vacía justo ahí, se borra hasta el máximo.
- Si una carpeta con datos del destino pasa a ser un archivo en el origen, rsync no la quita y sale 🔴 cada vez, hasta borrarla a mano.
- Aunque no se dé un máximo, si el origen trae una carpeta donde el destino tiene un archivo o un enlace, rsync lo cambia.
- Un archivo que se está escribiendo mientras se copia puede quedar a medias y rsync dar 0. Las bases de datos van con sus volcados, no con rsync.
- Se copia antes de borrar: con el destino casi lleno puede fallar aunque borrar hiciera sitio. Sale 🔴 y no se pierde nada.
- Un corte con `kill -9` puede dejar en el destino un archivo temporal oculto de rsync. Los definitivos no quedan a medias.

> **Pregunta para Luis:** ¿alguna copia usa rsync por SSH? Si es así, hay que ampliar el diseño: hoy no se admite.

### Descartado

- Avisar por la red dentro del hook: una Vigía lenta alargaría la copia.
- Lanzar vzdump desde un script propio: es más simple, pero saca el horario de Proxmox y pone nuestro código al mando de la copia.
- `mountpoint` en vez de marcas: no sirve con subcarpetas ni detecta el disco equivocado.
- Solo `--max-delete`: cuando frena, ya ha borrado hasta el máximo.
- `--backup-dir` para guardar lo borrado y lo pisado: protegería más, pero llena el disco y hay que limpiarlo. Se puede añadir si Luis lo quiere.

### Lo que no se puede probar aquí

No hay Proxmox ni rsync en el equipo de desarrollo: los tests usan dobles, escritos a partir de las fuentes de arriba. Sin probar, y con qué paso de la
guía se prueba:

| Qué | Paso |
|---|---|
| Migrar a la V9 la base real, e instalar el jar antes que los scripts | K |
| Que el vzdump de Luis llama al hook como el que se leyó, y que `pvesh` lo pone y lo quita | M y O |
| Que la copia tarda lo mismo con Vigía parada, y que una copia manual no se mezcla | O |
| Las líneas `*deleting` del ensayo, de las que depende el recuento, y que `--existing --ignore-existing` solo borra | Q, "Ensayo de rsync" |
| El 25 de `--max-delete`, y que rsync acepta las carpetas abiertas (`/proc/PID/fd`) | Q |
| El 24 con archivos que desaparecen de verdad, y el disco lleno | Sin paso: depende del momento. En los dos casos el script avisa |
| Un destino por NFS o SMB: dueños, permisos y fechas pueden dar 23 | R |
| **Un plazo vencido real.** Hasta entonces, la 2.2 queda cerrada solo en el código | U |

### Conectar las copias de Proxmox y rsync

Con la 2.1 instalada y los pasos A a I de "Conectar los trabajos" hechos. Un trabajo cada vez, y cada paso se comprueba antes del
siguiente. Todo como root. **Nada de esto se ha probado con Proxmox ni con rsync de verdad**: por eso se empieza siempre con algo de prueba.

**K. Actualizar Vigía, antes que los scripts.** Los pasos 2 a 8 de "Antes de instalar" con el jar nuevo, que incluyen migrar a la V9. Los scripts
usan `/start`, que la versión anterior no conoce. Comprobar: "Vigía en marcha" y los mismos checks y trabajos que antes.

**L. Token y trabajo.** Pasos C (3 y 5), D y E en el equipo de la copia: el nodo de Proxmox, o el que ejecuta rsync. Cada trabajo y cada nodo del clúster
llevan su propio `id`. En el YAML:

- `schedule`: la hora de Madrid a la que empieza. En Proxmox, la del trabajo, cada día que se ejecuta: `0 2 * * 6` si solo es el sábado.
- `grace`: la copia más larga, más 15 minutos, más lo que pueda esperar a que termine otra copia del nodo.
- `max_runtime`, opcional: la copia más larga más 15 minutos, y menos que el tiempo entre dos copias.

Comprobar con la orden del paso E: 400.

#### Proxmox

**M. Comparar la versión.** `pveversion`, y mirar que su código es como el que se leyó:

```bash
command -v curl setsid timeout logger flock
grep -n -A25 'sub run_hook_script' /usr/share/perl5/PVE/VZDump.pm
grep -n "run_hook_script(\|getlock" /usr/share/perl5/PVE/VZDump.pm /usr/share/perl5/PVE/API2/VZDump.pm
```

La primera tiene que dar cinco rutas. En la segunda, el hook recibe la fase, y el modo y el VMID. En la tercera están las fases de "qué hace Proxmox", y `getlock` va
entre `new` y `exec_backup`. Si algo no coincide, parar aquí.

**N. Instalar los scripts y el hook**, sin ponerlo aún en ningún trabajo:

```bash
install -o root -g root -m 755 vigia-vzdump.sh /usr/local/sbin/
install -o root -g root -m 644 vigia-job.sh /usr/local/sbin/
install -o root -g root -m 755 vigia-vzdump-hook.example /usr/local/sbin/vigia-hook-ID
nano /usr/local/sbin/vigia-hook-ID        # id, y min_guests: el número exacto de máquinas del trabajo
/usr/local/sbin/vigia-hook-ID job-init; echo $?
```

Tiene que dar 0 y no escribir nada.

**O. Un trabajo de prueba**, creado en la web con una máquina pequeña y a una hora dentro de unos minutos. Con `min_guests=1` en su hook y su
propio `id`:

```bash
pvesh get /cluster/backup                                       # el id del trabajo de Proxmox
pvesh set /cluster/backup/TRABAJO --script /usr/local/sbin/vigia-hook-ID
pvesh get /cluster/backup/TRABAJO                               # tiene que salir script
```

Esperar a su hora, sin usar "Ejecutar ahora": no se sabe si pasa el hook. Después de cada copia, mirar la tarea en Proxmox y `journalctl -t vigia-vzdump`:

| Qué se hace | Tiene que pasar |
|---|---|
| La copia normal | La tarea acaba bien, `journalctl` no dice nada y en Vigía, silencio (🟢 si estaba caído) |
| Con Vigía parada (`systemctl stop vigia`) | La copia acaba bien y **tarda lo mismo**. El aviso se reintenta 10 minutos |
| `min_guests=2` en el hook, con una sola máquina | La copia acaba bien y sale **un** 🔴. Dejarlo después en 1 |
| Parar la tarea a mitad desde la web | Sale 🔴 si no lo estaba ya |
| Dos máquinas de prueba, y una que falle | 🔴, aunque la otra esté bien. Con la que falle bloqueada: `qm set VMID --lock backup`, y al acabar `qm unlock VMID` |
| Una copia manual de otra máquina mientras corre la de prueba | Cada una cuenta lo suyo: ningún 🔴 |

Después de cada 🔴, una copia normal para ver su 🟢.

**P. El trabajo real**, con otro `id`, otro hook y su número exacto de máquinas. Al día siguiente, la tarea bien y ningún 🔴. Quien añada o quite una
máquina del trabajo cambia también `min_guests`.

**Para quitarlo, en este orden:** `pvesh set /cluster/backup/TRABAJO --delete script`, comprobar que ya no sale, y solo entonces borrar el hook. Al revés,
Proxmox deja de hacer esa copia.

#### rsync

**Q. Instalar y probar con carpetas de prueba.** `command -v rsync curl flock` tiene que dar tres rutas, y `rsync --version`, 3.1 o más.

```bash
install -o root -g root -m 755 vigia-rsync.sh /usr/local/sbin/
install -o root -g root -m 644 vigia-job.sh /usr/local/sbin/
mkdir -p "/root/prueba/mis datos" /root/prueba/copia && cd /root/prueba
echo uno > "mis datos/uno"; echo dos > "mis datos/dos"
echo $id > "mis datos/.vigia-origen"; echo $id > copia/.vigia-destino
probar() { vigia-rsync.sh $id "/root/prueba/mis datos" /root/prueba/copia "$@"; echo "código $?"; ls -A copia; }
```

En este orden. El código y el contenido de `copia` salen por pantalla:

| Qué | Orden | Tiene que dar |
|---|---|---|
| Copia normal | `probar` | 0, con `uno` y `dos`, y sin `.vigia-origen` |
| Sin máximo no borra | `rm "mis datos/dos"; probar` | 0, y `dos` sigue en `copia` |
| Ensayo de rsync | `rsync -a -n -i --delete --existing --ignore-existing --exclude=/.vigia-origen --exclude=/.vigia-destino "mis datos/" copia/` | `*deleting   dos`, y `dos` sigue ahí |
| Demasiados borrados | `touch copia/tres; probar 1` | 1, "se borrarían 2 archivos y el máximo es 1", y siguen los dos. 🔴 |
| Borrado permitido | `probar 2` | 0, y solo quedan `uno` y la marca. 🟢 |
| Sin marca | `mv "mis datos/.vigia-origen" /root/prueba/marca; probar 9` | 1, y `uno` sigue. Devolver la marca |
| Origen vacío | `mv "mis datos/uno" /root/prueba/; probar 9` | 1, "el origen está vacío", y `uno` sigue en `copia`. Devolverlo |
| Rutas al revés | `vigia-rsync.sh $id /root/prueba/copia "/root/prueba/mis datos"; echo $?` | 1, y nada cambia |
| El tope de rsync | `touch copia/a copia/b; rsync -a --delete --max-delete=1 --exclude='/.vigia-*' "mis datos/" copia/; echo $?` | 25, y queda uno de los dos |
| Desmontar a mitad | Con un disco de prueba como origen y varios GB, `umount` mientras copia | "target is busy" |

Al acabar, `probar 9` para ver el 🟢, y borrar `/root/prueba`.

**R. La copia real, primero sin borrar.** Con el disco montado y mirando que es él (`findmnt -T /ruta`), crear las dos marcas **a mano**, una sola vez:

```bash
echo $id > /ruta/origen/.vigia-origen
echo $id > /ruta/destino/.vigia-destino
vigia-rsync.sh $id /ruta/origen /ruta/destino; echo $?
```

Tiene que dar 0. Comprobar las marcas desmontando el destino, si se puede: la misma orden da 1 y no escribe nada en la carpeta vacía.
No sirve para copiar `/root` (se llevaría los tokens) ni con otro disco montado dentro del origen o del destino: un trabajo por disco. **Nunca crear una marca porque el script diga que falta:** primero, averiguar por qué no está.

**S. Permitir borrados, solo si hace falta.** El máximo, algo más que lo que se borra un día normal. Antes, ver la lista con la orden "Ensayo de rsync" de la
tabla y las rutas reales. Cuando un día se borre más a propósito, sale 🔴: se revisa la lista y se lanza una vez a mano con un máximo mayor.

**T. Programarlo** como en el paso J, entrecomillando las rutas con espacios.

#### Para cerrar la 2.2 de verdad

**U. Un plazo vencido real.** Quitar del cron una sola ejecución del trabajo de prueba y esperar a su hora más `grace`. Tiene que salir **un** 🔴 "no ha llegado el aviso de que
terminó bien", y ninguno más al reiniciar Vigía. Al volver a ejecutarlo, un 🟢.

### Cambio propuesto en `CLAUDE.md`, para que lo haga Luis

En "Pasa a DOWN si", cambiar "un `start` supera `max_runtime`" por "un `start` supera `max_runtime` (opcional)". Nada más.

## Tamaños anómalos e informe semanal (entrega 2.4)

Plan aprobado el 2027-01-02 por el Claude de Windows con permiso de Luis, que también decidió dejar la 2.3 para el final. Todas las
decisiones de esta sección son **por Claude con permiso de Luis, pendientes de que lo revise**. Esta sección basta para seguir sin haber
visto la conversación en que se decidió.

### Pasos de la 2.4

No se divide más. Cada commit lleva los tests primero, la suite completa y `seguridad` APTO (el 5 solo cambia documentación).

| Paso | Commits | Estado |
|---|---|---|
| El tamaño llega | 1. V10 (`job_run.bytes`) y API. 2. Los volcados lo envían | Hecho |
| Tamaño anómalo | 3. `anomaly` y `size_since` en el YAML, cálculo y 🔴 | Hecho |
| Informe semanal | 4. V11 (`weekly_report`), texto y envío | Hecho |
| Guía y cierre | 5. Solo documentación | Hecho |

`rompedor` da **una sola vuelta, al final del commit 4**. Da otra solo si encuentra algo grave. Al segundo fallo grave en el mismo sitio,
se simplifica.

**La 2.4 queda cerrada en el código el 2027-01-02.** Un test arranca Vigía entera: un volcado completo que ha perdido casi todos sus datos da un 🔴 y el
siguiente bueno un 🟢. Queda para Luis instalarla (pasos V a Z) y revisar estas decisiones.

`rompedor` encontró un fallo grave: al reponer un trabajo retirado se juzgaba una copia de antes y se repetía el 🔴. Corregido, con su test. La segunda vuelta,
solo sobre los arreglos, no encontró nada grave.

### Metadatos: solo el tamaño

- El éxito lleva un campo opcional más, al final: `run_id=<uuid>&finished_at=<segundos>&bytes=<número>`. `/fail` y `/start` no lo admiten (400).
- **Fuera:** la duración (del atasco se ocupa `max_runtime`), el sha256 (nadie lo compararía) y el código de salida (ya lo dice `/fail`).
- **Script viejo con Vigía nueva:** vale igual. Pero si el trabajo tiene `anomaly`, un éxito sin `bytes` recibe un 422 y no se guarda: el
  script termina con 2 y sale 🔴 por el plazo. Aceptarlo sería creer que se vigila el tamaño.
- **Script nuevo con Vigía vieja:** 400. La copia se conserva, el script termina con 2 y sale un 🔴 falso por el plazo, nunca un silencio.
- **Orden de instalación:** Vigía, después los scripts y, al final, `anomaly` en el YAML. Para volver atrás, al revés.
- Si se repite un `run_id` con otro tamaño, vale el primero, como con todo lo demás.

### Tamaño anómalo

- **`min_bytes` no va al YAML.** El script de cada volcado ya exige un mínimo y avisa con `/fail`. Dos mínimos en dos sitios acabarían siendo
  distintos.
- **Referencia:** la mediana de 5 copias seguidas más alta que ha habido desde `size_since`. Sube sola y nunca baja sola. Se calcula en cada
  pasada con los éxitos no descartados anteriores a la última copia, por orden de llegada. No se guarda nada más y un reinicio no la cambia.
- **Empieza con 5 copias anteriores.** Hasta entonces solo protege el mínimo del script.
- **Encoger es un 🔴:** `anomaly: "0.5"` es la caída máxima. Si la última copia ocupa menos del 50 % de la referencia, el trabajo cae. Justo el
  50 % vale. Con `"0.3"`, el mínimo aceptado es el 70 %.
- **El 🔴 dice** el tamaño recibido, la referencia y el mínimo aceptado.
- **Crecer no alerta:** suele ser normal. Lo dice el informe semanal si pasa del doble de la referencia.
- **Una copia anómala** cuenta para el plazo, pero no recupera el trabajo. Entra en la lista, sin poder bajar la referencia: por muchas copias
  cortadas que lleguen seguidas, no se dan por normales. El archivo no se borra.
- **Un trabajo retirado y repuesto** empieza de cero también aquí: no cuentan sus copias anteriores.
- **Una bajada lenta** acaba saltando, porque se compara siempre con el nivel más alto.
- **Si el cambio era bueno:** `size_since: "2027-01-10"` (un día, en Madrid). Solo cuentan las copias desde ese día, y se vuelve a aprender con 5.
  Una fecha futura, o sin `anomaly`, es un error al arrancar. El 🟢 llega con la copia siguiente, o al arrancar si después del 🔴 ya ha llegado otra.
- **Un solo 🔴:** mismo estado DOWN que el fallo, el plazo y el atasco. Si no se pueden leer los tamaños, esos 🔴 salen igual, el 🟢 espera y a los
  15 minutos sale el aviso de que no se puede comprobar ese trabajo.
- **vzdump y rsync no lo usan.** En vzdump la suma cambia al añadir máquinas, y ya se exige su número exacto. En rsync lo copiado cada día
  varía, y ya hay marcas y máximo de borrados. Con `anomaly` darían siempre 422.

Límites conocidos:

- Si falta menos de lo que permite `anomaly`, no se nota.
- **Un pico de tres copias grandes en cinco seguidas sube la referencia para siempre.** Las normales que vengan después dan 🔴 hasta poner
  `size_since`.
- Si entre dos pasadas llegan una copia anómala y otra buena, no hay 🔴.
- Quien tenga el token de un trabajo puede mentir sobre su tamaño. Ya podía mandar un éxito falso: no gana nada nuevo.
- Los tamaños se leen enteros en cada pasada. Quien tenga el token puede mandar 14 400 éxitos al día: tras meses sin que nadie lo vea, gastaría
  memoria. Descartado leer solo los últimos: bajaría la referencia y serviría para callar el 🔴. Es otro motivo para mirar cuántas filas hay.

### Informe semanal

- **Lunes a las 09:00 de Madrid**, también sin trabajos. El cambio de hora es en domingo: esa hora existe siempre y una sola vez.
- **V11, `weekly_report`:** una fila con el último lunes ya atendido. `vigia_app` solo puede leerla y cambiar esa hora. Nace con la hora de la
  migración, así que el primer informe sale el lunes siguiente.
- **Ni se pierde ni se repite:** se envía y después se apunta. Si falla el envío, se reintenta cada minuto con el texto rehecho. Si falla solo el
  apunte, se reintenta el apunte y no se vuelve a enviar. Si Vigía estaba parada, sale uno solo al volver. Si muere entre enviar y apuntar,
  se repite: mejor que perderlo.
- **De un trabajo solo dice "bien" si** está declarado, su vigilante lo ha leído bien en la última pasada, no está caído, su plazo no ha vencido, y desde que
  se vigila ha mandado algún éxito y el último es de hace 7 días o menos. Si no, dice cuál es y por qué. Un trabajo retirado no aparece ni se cuenta.
- **El estado lo da el vigilante de cada trabajo**, en memoria, con lo que acaba de leer. El informe espera a la primera pasada. Descartado que
  lea él los trabajos: esa lectura también descarta ejecuciones con fecha futura y, desde otro hilo, podría tapar un `fail`.
- **Sin base no hay informe.** Espera, y del problema avisa el 🔴 de la base. Nunca sale un "todo bien" sin haberla leído.
- **No frena ni tapa alertas:** mensaje, hilo y conexión propios. El pool pasa de 5 a 6.
- Cada informe dice cuándo será el siguiente.
- **Si algún trabajo no se pudo leer,** espera hasta 15 minutos a que una pasada lo lea. Después sale, y dice cuál es.
- **Habla de avisos, no de copias buenas:** una copia demasiado pequeña también llegó como un éxito, y llamarla buena contradiría su 🔴.

Límites conocidos:

- Que falte el informe lo tiene que notar Luis. El aviso automático es el heartbeat de la 2.5.
- Si el reloj se adelanta unos días, sale un informe y se corrige después, el del lunes real puede no salir. El siguiente, sí.
- Si el plazo vence entre la última pasada y el informe, un éxito de ese mismo minuto puede salir como "plazo vencido". No manda ningún 🔴.
- Los checks caídos son los últimos guardados. Si Vigía vuelve un lunes, el informe puede salir antes de comprobarlos: su 🔴 llega después.
- Si la pasada de los trabajos se atasca, su última lectura vale hasta 15 minutos. Después, todos salen como "no se ha podido leer".

### Purga: aplazada

`job_run` crece 365 filas al año por cada trabajo diario, y `job_start` otras tantas como mucho. Con 20 trabajos son 7300 al año. Purgar borraría
además la referencia de tamaño. **Revisarla si `job_run` pasa de 100 000 filas** (unos 13 años a ese ritmo) o si hay trabajos cada pocos minutos.
Se haría con una orden aparte de `vigia_owner`: `vigia_app` no recibe DELETE.

### Descartado en la 2.4

- Dar por bueno un tamaño tras varias copias iguales: aceptaría un fallo que se repite cada noche.
- La mediana de las últimas copias sin más: baja con una bajada lenta, y con varias copias cortadas seguidas.
- Una orden o una ruta para aceptar el cambio: otra puerta que proteger, cuando basta con el YAML.
- Poner el informe en el hilo de los trabajos: con Telegram colgado, retrasaría un 🔴.

### Lo que no se puede probar aquí

| Qué | Paso |
|---|---|
| Migrar la base real a la V11 y que los scripts viejos sigan avisando | V |
| El tamaño de un volcado de verdad, y cuánto varía de un día a otro | W y X |
| Un 🔴 por tamaño con `pg_dump` o `mariadb-dump` reales | Y |
| Que el informe llegue a Telegram un lunes | Z |

### Conectar los tamaños y el informe

Con los pasos anteriores hechos. Cada paso se comprueba antes del siguiente.

**V. Actualizar Vigía, antes que los scripts.** Los pasos 2 a 8 de "Antes de instalar", con `systemctl start vigia-migrate`, que ahora llega a la V11.
Lanzar después un volcado con el script que ya estaba: tiene que dar 0. Si diese 2, parar aquí.

**W. Actualizar los scripts** en cada equipo de copias, con la orden `install` del paso C. Lanzar un volcado y comparar:

```bash
stat -c %s /ruta/volcados/ARCHIVO_NUEVO                                  # en el equipo de la copia
sudo -u postgres psql vigia -c "SELECT job_id, received_at, bytes FROM job_run ORDER BY received_at DESC LIMIT 5"   # en el LXC
```

Los dos números tienen que ser iguales. Si el script da 2 y dice "Vigía responde 400", Vigía sigue siendo la anterior.

**X. Vigilar el tamaño de un volcado.** Dejar pasar unos días con el paso W y mirar cuánto cambian los `bytes`. Después, en su trabajo del YAML, `anomaly: "0.5"`, y
reiniciar. No ponerlo en vzdump ni en rsync: no envían el tamaño, recibirían un 422 y saldría 🔴. Hasta tener 5 copias con tamaño no compara nada, y el
informe del lunes dice cuántas lleva.

**Y. Provocar el 🔴**, con un trabajo y una **base de prueba**, nunca con una real. Con su token, su `anomaly: "0.5"` y un mínimo del script muy bajo:

1. Crear en ella una tabla grande que se comprima mal. En PostgreSQL: `CREATE TABLE relleno AS SELECT gen_random_uuid() AS x FROM generate_series(1, 200000);`
2. Lanzar el volcado 5 veces. Tienen que dar 0.
3. `TRUNCATE relleno;` y lanzarlo otra vez. El script da 0, porque el volcado está completo, y en un minuto llega **un** 🔴 con los tres tamaños.
4. Llenarla otra vez (`INSERT INTO relleno SELECT gen_random_uuid() FROM generate_series(1, 200000);`) y repetir el volcado: **un** 🟢.
5. Vaciarla de nuevo y lanzar el volcado: 🔴. **Al día siguiente**, poner `size_since` con la fecha de ese día, reiniciar y
   repetir el volcado: 🟢. El mismo día no sirve, porque aún contarían las copias grandes.

**Z. El informe.** El primer lunes después de instalar, a las 09:00, llega uno. Reiniciar Vigía después: no llega otro. **Si un lunes no llega, no significa que
todo vaya bien:** mirar `systemctl status vigia` y `journalctl -u vigia -n 50`.

#### Qué hacer con un 🔴 por tamaño

El mensaje trae lo recibido, la referencia y el mínimo aceptado. **No borrar ninguna copia anterior hasta saber qué ha pasado.**

| Qué se ve | Qué significa | Qué hacer |
|---|---|---|
| Lo recibido es mucho menor que los días anteriores | Faltan datos en la copia, o se han borrado en la base | Restaurarla en una base vacía y mirar qué falta |
| Lo recibido es como siempre, y la referencia, mucho mayor | **Un pico:** tres copias grandes en cinco seguidas subieron la referencia, y no baja sola | Comprobar con la consulta que hubo un pico, y poner `size_since` |
| Ha ido bajando poco a poco hasta pasar el mínimo | Una bajada lenta | Averiguar por qué. Si es normal, `size_since` |

La lista de tamaños de un trabajo, en el LXC:

```bash
sudo -u postgres psql vigia -c "SELECT received_at AT TIME ZONE 'Europe/Madrid' AS hora, bytes FROM job_run \
  WHERE job_id = 'ID' AND outcome = 'SUCCESS' ORDER BY received_at DESC LIMIT 30"
```

**Cómo poner `size_since`:** el primer día, en Madrid, cuyas copias ya son todas del tamaño nuevo. Con un pico, el día siguiente al último grande. No puede ser un día futuro. Reiniciar
Vigía. El 🟢 llega con la copia siguiente, o al momento si después del 🔴 ya llegó otra. Si no se pone, el 🔴 no se repite, pero el trabajo sigue caído
y **el siguiente fallo no avisaría**: no dejarlo así.

#### Volver atrás

Quitar `anomaly` y `size_since` del YAML, reponer los scripts anteriores y, al final, el jar. En ese orden: una Vigía anterior rechaza esas claves al arrancar y los
avisos con tamaño. La base no se toca: arranca aunque sea más nueva.

### Cambios de la 2.4 propuestos en `CLAUDE.md`, para que los haga Luis

- En "Señales", cambiar "`success` (bytes, duración, sha256, código de salida) y `fail` (motivo)" por "`success` (bytes, opcional) y `fail`".
- En "Pasa a DOWN si", cambiar "el tamaño se desvía demasiado de la mediana reciente" por "el tamaño baja demasiado respecto a su referencia".

## Entrega sin frenar, latido, métricas y espejo de Alertmanager (entrega 2.5)

Plan aprobado el 2027-01-02 por el Claude de Windows con permiso de Luis. Todas las decisiones de esta sección son **por Claude con permiso de
Luis, pendientes de que lo revise**. Esta sección basta para seguir sin haber visto la conversación en que se decidió.

### Pasos de la 2.5

No se divide más. Cada commit lleva los tests primero, la suite completa y `seguridad` APTO.

| Paso | Commits | Estado |
|---|---|---|
| 1. Entrega sin frenar | 1. Un hilo por check. 2. Una alerta que Telegram rechaza no atasca a las demás | Hecho |
| 2. Latido y memoria | 3. Latido hacia un servicio externo. 4. `-XX:+ExitOnOutOfMemoryError` en la unidad | Hecho |
| 3. Métricas | 5. `GET /metrics` en la API que ya existe | Hecho |
| 4. Espejo de Alertmanager y cierre | 6. Espejo. 7. Guía y cierre | Hecho en el código. Faltan las pruebas a mano |

`rompedor` da una vuelta **al final del paso 1**, porque toca todos los avisos, y otra **al final del paso 4**, sobre los pasos 2 a 4. Al segundo fallo
grave en el mismo sitio, se simplifica.

**Paso 1, hecho el 2027-01-02.** `rompedor` encontró un fallo grave: con la base lenta, una caída general dejaba avisos enviados sin borrar y se repetían al reiniciar. Corregido
en un commit propio, con su test. La segunda vuelta, solo sobre el arreglo, no encontró nada.

**Paso 2, hecho el 2027-01-02.** El latido queda apagado hasta que Luis lo configure.

**Pasos 3 y 4, hechos el 2027-01-02.** Métricas y espejo quedan apagados hasta que Luis los configure. `rompedor` encontró dos fallos graves, corregidos con su test: un trabajo sin
ninguna copia contaba como "bien" y podía cerrar una caída en el espejo, y una CA del espejo borrada impedía arrancar. En la segunda vuelta, el primer arreglo aún daba por bueno un
trabajo repuesto en el YAML cuya última ejecución falló. Se simplificó: solo está bien si ha terminado bien desde que se vigila.

### Quién avisa: Telegram directo

**Telegram directo sigue siendo el que avisa, siempre e igual que en la 2.4.** Alertmanager es un espejo: recibe el estado, y que falle o se reinicie no cambia
ningún aviso. La alerta ya se guarda en la misma fila y en la misma sentencia que el estado (`pending_alert`), y se reintenta en cada pasada hasta que
Telegram responde 200. Eso es el outbox: no hace falta ninguna tabla.

**Descartado por ahora: Alertmanager como canal principal.** Aceptar una alerta no es entregarla: responde 200 antes de notificar. Cubrirlo exigía cinco columnas
más (V12), un respaldo a los 3 minutos y un recordatorio a las 36 h: más estado y más sitios donde perder una alerta, para un servicio que Luis aún no tiene.

**Lo que se pierde, y lo decide Luis:** Alertmanager no es todavía el único enrutador, que es lo que él quería. Sus silencios y agrupaciones no afectan a lo que
Vigía manda por Telegram. Queda **pendiente de que lo decida**, con Alertmanager ya instalado.

### Entrega sin frenar (paso 1)

**Un hilo por check.** Antes eran dos para todos: con Telegram colgado, cada envío ocupaba uno 10 s y los demás checks esperaban. Ahora un envío lento solo retrasa al
check que avisa. Su pasada sigue siendo la misma, en un solo hilo: guardar, enviar, borrar lo pendiente. Por eso no cambia ninguna garantía: el orden dentro
del check, que no se repita, que una recuperación espere a guardarse y que una caída no espere.

- **Dos checks avisando a la vez**, como con los dos hilos: guardar, enviar y borrar van en un solo turno, por orden de llegada. Un check sin nada que avisar no espera turno. Así la
  base no necesita más conexiones y, si Vigía se corta, hay dos avisos como mucho enviados y sin borrar, que se repetirían. No limita el ritmo: si Telegram responde 429, se
  reintenta en la pasada siguiente. Con dos colas separadas, una para enviar y otra para guardar, `rompedor` repitió 8 avisos de 11 con la base lenta.
- **Descartado un hilo de entrega aparte:** lo pendiente lo tocarían dos hilos, y habría que proteger con cerrojos justo lo que no puede perderse ni repetirse.
- **Límite:** con Telegram colgado y 11 checks caídos, el último espera unos 50 s su turno, como antes; con la base colgada también, hasta unos 100 s. Los sanos no esperan.
- Los trabajos ya iban en otro hilo, uno detrás de otro. Con Telegram colgado, cada trabajo que avisa retrasa 10 s a los siguientes. Con plazos de horas no importa.

**Un texto que Telegram rechaza (HTTP 400)** se sustituye en el momento por uno mínimo: las señales 🔴 y 🟢, el nombre solo con letras, números y `. _ -`, y "mira el log".

- Si el mínimo entra, el problema era el texto: se da por entregado y el original queda entero en el log.
- Si también lo rechaza, el problema es el chat (un chat mal puesto también da 400): se conserva el original y se reintenta entero.
- Cualquier otro código, o un fallo de red, no prueba nada: se reintenta como siempre. Así no se cambia un aviso bueno por uno pobre.

### Latido (paso 2)

Si caen Vigía, el host o la luz, nadie puede avisar desde casa. Vigía llama cada minuto a un servicio externo, y es ese servicio quien avisa si deja de recibir llamadas.

- **Apagado si no se configura.** `VIGIA_HEARTBEAT_URL`, solo por variable de entorno. Es un secreto: quien la tenga puede fingir que Vigía vive. No sale en ningún log ni error.
- Solo HTTPS, sin usuario en la URL y sin seguir redirecciones. Una URL que no vale impide arrancar, y el error no la enseña.
- Un GET sin cuerpo, con `User-Agent: heartbeat`. No envía ningún dato de Luis, pero el servicio ve la IP pública de casa.

Solo late si Vigía está vigilando de verdad. Cuenta pasadas **terminadas bien**, no hilos vivos: un hilo colgado también está vivo.

| Condición | Margen |
|---|---|
| Cada check ha terminado una pasada, con el servicio en pie o caído | Su intervalo + 5 min |
| La sonda de la base ha acertado | 2 min |
| Todos los trabajos se han leído, y las demás tareas han terminado su pasada | 5 min |
| La API está abierta, si está configurada | 5 min |
| Ningún aviso lleva sin entregarse, ni una recuperación esperando a guardarse | 30 min |
| Vigía lleva en marcha | 3 min: así un bucle de reinicios no parece salud |

Cuando deja de latir, el log dice por qué, una vez por motivo.

**Falta de memoria.** Con `-XX:+ExitOnOutOfMemoryError`, la JVM termina con el código 3 a la primera falta de memoria, sin ejecutar nada más, y systemd la levanta a los 10 s
(`Restart=on-failure`). Compensa: un proceso sin memoria puede seguir en marcha sin vigilar, y lo pendiente está guardado. Se pierden los fallos que llevaba contados
cada check y el estado del aviso de base. No cubre la falta de hilos del sistema, que lanza el mismo error por otro camino: eso lo nota el latido.

### Métricas (paso 3)

- `GET /metrics` en la API HTTPS de siempre, con su propio token: `vigia.metrics.token_sha256`. Sin puerto nuevo. Sin configurar, 404 como cualquier otra ruta. Con token malo o de
  un trabajo, 401 vacío. El token de las métricas no sirve para avisar por un trabajo.
- A mano, en el formato de texto 0.0.4: unas pocas líneas. Descartados Actuator y Micrometer, que son dependencias. Prometheus 3 exige el `Content-Type`:
  `text/plain; version=0.0.4`. En los valores de etiqueta se escapan `\`, `"` y el salto de línea.
- Salen de memoria, sin tocar la base. Mismo límite por IP.
- Por trabajo: estado, último éxito y plazo. Por check: estado. Generales: base accesible, avisos sin entregar y última pasada buena de cada tarea. La etiqueta es `vigia_job`, porque
  `job` la usa Prometheus.
- **Tres estados: 1 bien, 0 caído, -1 no se sabe.** Es -1 antes de la primera pasada, sin lectura de la base, tras un fallo interno, con una recuperación sin guardar, con fallos que aún
  no llegan al umbral y si la tarea calla más de lo que le deja el latido. Ante la duda, nunca 1. Un trabajo caído que solo se lee a medias sigue en 0.
- La última pasada buena se da en segundos transcurridos y no como fecha: así un salto del reloj no la cambia. Es `+Inf` si no ha habido ninguna.
- **Una lectura a la vez.** La segunda recibe 503. Así unas métricas colgadas ocupan un hilo de la API y quedan tres para los avisos.
- **Un trabajo en plazo sin ninguna copia desde que se vigila es -1:** nuevo, repuesto en el YAML o con la base rehecha. El espejo no lo da por resuelto hasta que llegue una.
- **Mal configuradas, se apagan y Vigía sigue vigilando:** el mismo hash que un trabajo, un hash mal escrito o métricas sin API. El log lo dice con un `ERROR` que no enseña el valor.
- Los nombres de los trabajos los ve quien tenga el token y, después, quien entre en Prometheus.

### Espejo de Alertmanager (paso 4)

Cada minuto, en su propio hilo, se envía el estado actual de cada check y trabajo, desde memoria. Sin migración y sin apuntar qué se ha confirmado. Apagado si no se configura.

| Estado | `startsAt` | `endsAt` |
|---|---|---|
| Caído | ahora | ahora + 30 días |
| Bien, o retirado del YAML | ahora - 5 min | ahora - 5 min |
| No se sabe (el -1 de las métricas) | No se envía nada | |

Por eso una caída ya enviada sigue abierta mientras Vigía no sepa más. El estado se mira justo antes de cada envío, y las caídas van primero.

Comprobado en el código de la v0.35.1:

| Hecho | Fuente |
|---|---|
| Sin `endsAt`, caduca en ahora + `resolve_timeout` (5 min) y se da por resuelta. Por eso se envía siempre | `api/v2/api.go`, `docs/alerts_api.md` |
| **Con `endsAt` y sin `startsAt`, pone `startsAt` = `endsAt`.** Una caída quedaría en el futuro: se envían siempre los dos | `api/v2/api.go` |
| Un `startsAt` que cambia no crea otro incidente: la identidad son las etiquetas, y al juntar dos envíos gana el inicio más antiguo | `alert/alert.go` (`Merge`), `notify/notify.go` (`hashAlert`) |
| Una resuelta que nunca se notificó no avisa **si va sola en su grupo** | `notify/dedup_stage.go` (`needsUpdate`, sin entrada previa) |
| **Si comparte grupo con otra que sigue caída, sí avisa** de la resuelta. La guía exige `group_by: [alertname, vigia_name]` | `notify/dedup_stage.go` (`IsResolvedSubset`) |
| Una resuelta con `endsAt` en el futuro no cierra: gana el `endsAt` lejano anterior. De ahí los 5 min de margen si los relojes no coinciden | `alert/alert.go` (`Merge`) |
| No se puede acortar el `endsAt` de una alerta activa: gana el más lejano | `alert/alert.go` (`Merge`) |
| Al reiniciar olvida las alertas, pero guarda en disco lo ya notificado | `provider/mem`, `nflog` |

- **Retirados del YAML:** como no se puede acortar el `endsAt`, se envían como resueltos. Sus nombres salen de las filas que `check_state` y `job_state` conservan: no hace falta guardar nada.
  Solo quedaría una alerta abierta, 30 días como mucho, si se rehace la base o si se quita del YAML algo cuya caída nunca se pudo guardar.
- **Etiquetas fijas:** `alertname` (`VigiaCheck` o `VigiaJob`), `vigia_name` y `source="vigia"`. El motivo no va en una etiqueta: cambiaría la identidad.
- **Un envío por alerta**, para que una que Alertmanager rechace no afecte a las demás. Si no responde, se deja el resto para el minuto siguiente.
- Los avisos sueltos (informe, retirados, contradicciones, base, API, fallo interno) no van al espejo: no tienen recuperación o no son un check ni un trabajo.
- HTTPS, o HTTP solo en loopback. CA propia y usuario y clave opcionales: sin clave, cualquiera en la red puede silenciar.
- **Mal configurado, se apaga y Vigía sigue vigilando**, con un `ERROR` en el log. Descartado no arrancar: bastaría con que se borrase el archivo de la CA para que el siguiente reinicio
  dejara todo sin vigilar. El latido sí impide arrancar, como se decidió en el paso 2.
- **Avisos dobles:** la guía explicará un receptor sin destino para `source="vigia"`, o uno que vaya a otro canal. Si va al mismo chat, cada aviso llega dos veces.

### Lo que no se puede probar aquí

| Qué | Orden |
|---|---|
| Instalar el jar sin configurar nada nuevo: una caída y una recuperación llegan como siempre | 1 |
| El latido contra un servicio real: que avise al parar Vigía y al apagar el host | 2 |
| La opción de memoria con el Java del LXC. Apuntar `java -version` y tenerlo al día: los topes que evitan que otro agote la memoria son suyos | 3 |
| Prometheus leyendo `/metrics` con su token y la CA | 4 |
| Alertmanager de verdad: caída, recuperación y reinicio a mitad. Aquí se prueba con uno simulado, que junta las alertas como la v0.35.1 pero no notifica | 5 |

### Encender el latido (lo hace Luis)

1. Crear una cuenta en un servicio de latidos y un check con **periodo 5 min y margen 10 min**. El aviso tiene que llegar por un canal que no dependa de casa ni del bot de Vigía:
   correo en el móvil, por ejemplo.
2. Poner la dirección en `/etc/vigia/env` (`VIGIA_HEARTBEAT_URL=...`) y reiniciar Vigía. A los 3 o 4 min, el servicio recibe la primera llamada.
3. `systemctl stop vigia` y esperar 15 min: llega el aviso. Arrancarla y ver la recuperación.
4. Cuando se pueda, repetir con el host apagado.

Con la base caída llegan dos avisos: el de Telegram y, más tarde, el externo.

**Para apagarlo:** quitar la línea, reiniciar y pausar el check en el servicio.

### Encender las métricas (lo hace Luis)

Necesita la API abierta (pasos A y B de "Conectar los trabajos"). Como root:

1. **Token, en el equipo de Prometheus.** La segunda orden enseña el hash:

   ```bash
   (umask 077; openssl rand -hex 32 | tr -d '\n' > /etc/prometheus/vigia.token)
   sha256sum < /etc/prometheus/vigia.token
   chown prometheus: /etc/prometheus/vigia.token
   ```
2. **Copiar `api.crt`** del LXC a `/etc/prometheus/vigia.crt`. No es secreto.
3. **En Vigía**, guardar una copia de `/etc/vigia/env`, añadir `VIGIA_METRICS_TOKEN_SHA256=<el hash>` y reiniciar. Va el hash, nunca el token: Vigía no los distingue, y con el token daría 401.
4. **Comprobarlo** desde el equipo de Prometheus. Tiene que dar 200; sin la cabecera, 401:

   ```bash
   (umask 077; printf 'Authorization: Bearer %s\n' "$(cat /etc/prometheus/vigia.token)" > /root/vigia-metricas.header)
   curl -q -s -w '%{http_code}\n' --cacert /etc/prometheus/vigia.crt --capath /dev/null \
     -H @/root/vigia-metricas.header https://IP_DE_VIGIA:8443/metrics
   rm /root/vigia-metricas.header
   ```
5. **En `prometheus.yml`:**

   ```yaml
   rule_files: [vigia.rules.yml]
   scrape_configs:
     - job_name: vigia
       scheme: https
       scrape_interval: 60s
       authorization: {credentials_file: /etc/prometheus/vigia.token}
       tls_config: {ca_file: /etc/prometheus/vigia.crt}
       static_configs: [{targets: ["IP_DE_VIGIA:8443"]}]
   ```

   Con 60 s basta: Vigía mira los trabajos una vez por minuto. Leer cada 2 s o menos gastaría las 30 peticiones por minuto de esa IP, y si desde ella también avisa un trabajo, su aviso
   se rechazaría.

Al renovar el certificado de la API, hay que copiarlo también aquí, con el mismo método de añadir el nuevo al viejo.

**Para apagarlas:** quitar la línea y reiniciar. `/metrics` vuelve a dar 404. **Si se filtra el token:** crear otro. Solo deja ver nombres y estados.

### No confiar solo en el espejo

El espejo puede fallar sin que nadie lo note: su fallo solo sale en el log. Por eso Telegram sigue avisando, y estas reglas de Prometheus miran a Vigía por otro camino. `vigia.rules.yml`:

```yaml
groups:
  - name: vigia
    rules:
      - alert: VigiaNoResponde
        expr: up{job="vigia"} == 0 or absent(up{job="vigia"})
        for: 5m
      - alert: VigiaNoSabe
        expr: vigia_check_state == -1 or (vigia_job_state == -1 unless on(vigia_job) vigia_job_deadline_timestamp_seconds) or vigia_database_state < 1
        for: 30m
      - alert: VigiaTareaParada
        expr: vigia_task_seconds_since_good_pass > 600
        for: 5m
      - alert: VigiaNoEntrega
        expr: vigia_tasks_with_undelivered_alerts > 0
        for: 30m
      - alert: VigiaSigueCaido
        expr: vigia_check_state == 0 or vigia_job_state == 0
        for: 1h
```

- `VigiaNoSabe` no salta por un trabajo nuevo que aún no ha hecho su primera copia: se distingue porque tiene plazo.
- Comprobar los archivos con `promtool check config` y `promtool check rules`. Aquí no se han podido pasar: no hay Prometheus en el equipo de desarrollo.
- Estas alertas no llevan `source="vigia"`, así que siguen la ruta general de Alertmanager y sí notifican. `VigiaSigueCaido` es un recordatorio: si molesta, se quita.
- **También dependen de Alertmanager.** Si cae él, quedan Telegram, que avisa de las caídas, y el latido, que avisa si Vigía deja de vigilar. Ninguno de los dos se apaga por tener espejo.

### Encender el espejo (lo hace Luis)

1. **Proteger Alertmanager.** Sin clave, cualquiera en la red puede silenciar. En su `--web.config.file`, TLS y usuario con la clave en bcrypt. Prometheus necesitará la misma clave en
   `alertmanager_config`:

   ```yaml
   tls_server_config: {cert_file: alertmanager.crt, key_file: alertmanager.key}
   basic_auth_users: {vigia: "<hash bcrypt>"}
   ```
2. **Ruta y agrupación, antes de encender nada en Vigía.** En `alertmanager.yml`, como primera ruta:

   ```yaml
   route:
     receiver: general
     routes:
       - matchers: ['source="vigia"']
         receiver: vigia-solo-ver
         group_by: [alertname, vigia_name]
         repeat_interval: 24h
   receivers:
     - name: general          # el que ya haya, con su destino
     - name: vigia-solo-ver   # sin destino: se ve en la web y no notifica
   ```

   **`group_by` tiene que ser justo ese.** Cada minuto se envía como resuelto todo lo que está bien. Si compartiera grupo con algo caído, saldrían avisos de recuperación de cosas que nunca
   cayeron. Comprobar con `amtool check-config` y `amtool config routes test source=vigia`: tiene que decir `vigia-solo-ver`.
3. **En Vigía**, copiar la CA de Alertmanager a `/etc/vigia/alertmanager-ca.crt` (permisos 644), guardar una copia de `/etc/vigia/env`, añadir las líneas `VIGIA_ALERTMANAGER_*` de
   `deploy/env.example` y reiniciar. El log tiene que decir "espejo de Alertmanager al día". Después solo escribe cuando algo cambia.

**Para apagarlo:** quitar sus líneas y reiniciar. Lo que estuviera caído queda abierto en Alertmanager hasta 30 días: si molesta, silenciarlo
o reiniciar Alertmanager.

**Avisos dobles.** Telegram directo avisa siempre. Hay dos formas de que no llegue todo dos veces:

| Receptor de `source="vigia"` | Qué llega |
|---|---|
| Sin destino, como arriba. **Recomendado** | Telegram de Vigía. Alertmanager solo enseña el estado |
| Otro canal, por ejemplo correo | Telegram de Vigía y, aparte, el correo como segunda vía |
| El mismo chat de Telegram | Cada caída y cada recuperación, dos veces. Evitarlo |

Un silencio en Alertmanager no calla el Telegram de Vigía.

### Pruebas a mano, en orden

Cada una, solo si la anterior ha salido bien. Después de cada cambio, `systemctl is-active vigia` y el log sin `ERROR`.

| # | Qué | Tiene que pasar |
|---|---|---|
| 1 | Jar nuevo sin configurar nada nuevo. Parar y arrancar un servicio de prueba | Un 🔴 y un 🟢 por Telegram, como siempre |
| 2 | Encender el latido y parar Vigía 15 min | Avisa el servicio externo |
| 3 | Encender las métricas. `curl` con su token, sin él y con el de un trabajo | 200, 401 y 401 |
| 4 | El token de métricas contra `/api/v1/checkins/ID` | 401 |
| 5 | Prometheus: `up{job="vigia"}`, `vigia_check_state` y `vigia_job_state` | Todo a 1, salvo un trabajo sin su primera copia, que da -1 |
| 6 | Encender el espejo con todo en pie | Alertmanager no enseña nada ni notifica |
| 7 | Parar el servicio de prueba | 🔴 por Telegram y `VigiaCheck` activa al minuto |
| 8 | Con él caído, reiniciar Vigía | La alerta sigue activa todo el rato. Ningún 🟢 |
| 9 | Con él caído, reiniciar Alertmanager | La alerta vuelve en un minuto |
| 10 | Arrancar el servicio | 🟢 y la alerta desaparece en un minuto |
| 11 | Parar Alertmanager y repetir 7 y 10 | Telegram avisa igual. En el log de Vigía, "sin respuesta" |
| 12 | Con un check caído, parar PostgreSQL 5 min | 🔴 de la base por Telegram. Nada se resuelve en Alertmanager |

### Límites de las métricas y del espejo

- El espejo va hasta un minuto por detrás, más si Alertmanager tarda: 5 s como mucho por envío, y a la primera falta de respuesta deja el resto para el minuto siguiente.
- Si los relojes se separan más de 5 minutos, las recuperaciones no cierran la alerta. Si el de Vigía se atrasa más de 30 días, una caída llegaría ya resuelta.
- Un "bien" que Alertmanager procese tarde, después de una caída nueva, la cerraría hasta el envío siguiente, un minuto como mucho.
- Lo que no se sabe no se refresca: si Alertmanager se reinicia mientras la base está caída, olvida los trabajos caídos hasta que Vigía vuelva a leerlos.
- Cuántos trabajos tienen avisos sin entregar no se ve: todos cuentan como una tarea.
- Un trabajo repuesto, o con la base rehecha, da -1 hasta su próxima copia buena: con un cron mensual, hasta un mes. Si no llega, vence y pasa a 0 y a 🔴.
- **Las métricas necesitan la API, y la API sí impide arrancar** si falta su certificado o su clave, aunque no haya trabajos. Es una decisión de la 2.1, pendiente de que Luis la revise.
- Los avisos sueltos (informe, base, API, retirados) solo llegan por Telegram.
- Vigía no vigila a Alertmanager ni a Prometheus.
- Sin `VIGIA_TG_TOKEN` o `VIGIA_TG_CHAT`, los avisos van solo al log y el latido sigue: nada externo lo nota. Pendiente de decidir si eso debe parar el latido.

### Para cerrar la 2.5 de verdad

Queda hecha en el código. Faltan las pruebas a mano, y que Luis decida si Alertmanager será el único enrutador y revise las decisiones de esta sección. Propuesta para `CLAUDE.md`, que cambia Luis:
la fila de la 2.5 dice "Outbox hacia Alertmanager" y "La alerta llega aunque Alertmanager haya caído". Lo hecho es avisar por Telegram directo y copiar el estado en Alertmanager.

## Hyper Backup (entrega 2.3)

**Estado: paso 1 hecho el 2027-01-02. Pasos 2 y 3 cerrados el mismo día, con un límite conocido: en un orden raro, un error se puede perder en silencio.
Cerrada solo en el código: nada está instalado ni probado en el NAS.**

Plan aprobado el 2027-01-02 por el Claude de Windows con permiso de Luis. Todas las decisiones de esta sección son **por Claude con permiso de
Luis, pendientes de que lo revise**. Esta sección basta para construir la entrega sin haber visto la conversación en que se decidió.

Objetivo: que Vigía se entere de si la copia externa diaria de Hyper Backup, hecha en un NAS Synology, ha terminado bien.

### Pasos de la 2.3

Tres como mucho. Cada commit lleva los tests primero, la suite completa y `seguridad` APTO (el 3 solo cambia documentación).

| Paso | Contenido | Estado |
|---|---|---|
| Antes | Luis ejecuta la sonda y entrega su salida | Hecho a mano el 2027-01-02. Falta la de las 03:33 |
| 1. Lector, estado y aviso | `deploy/vigia-hyperbackup.sh`, con las líneas reales tapadas como datos de los tests | Hecho, con `HyperBackupScriptTest` |
| 2. Romperlo | Contra la API real de Vigía en los tests: reinicio, rotación, truncado, línea a medias, saltos de reloj, Vigía caída, 422 y dos ejecuciones a la vez. Después, `rompedor` | Cerrado con un límite conocido. `HyperBackupAlertTest` y, en `regression/`, `HyperBackupClockLosesNoAlertTest` y `HyperBackupUnansweredHourTest`. `rompedor` encontró tres fallos: dos arreglados y uno aceptado |
| 3. Guía y cierre | Instalar, probar, rotar el token y volver atrás | Hecho: "Conectar Hyper Backup" |

**Por qué se esperó:** el formato, las herramientas y los permisos del NAS deciden el script, y `CLAUDE.md` cierra la 2.3 con "el parser pasa con
líneas reales del log". Construir con un formato supuesto daría tests verdes que no prueban nada.

**Solo en el NAS 1** (corregido por Luis el 2027-01-02): el segundo NAS tiene otra función y no manda nada a Hetzner, así que no lleva este script. El `id` y el prefijo siguen siendo
argumentos, porque no cuestan nada.

### Lo que se sabe

De la sonda ejecutada a mano en el NAS 1 el 2027-01-02 a las 15:49, y de un registro de la misma tarea exportado antes desde DSM. La tarea es diaria, a las 03:30.

- **Sistema:** DSM 7.1.1, build 42962, update 9. La sonda corre como root.
- **Herramientas:** están todas las que busca la sonda. bash 4.4.23 y curl 7.79.1 con OpenSSL 1.1.1t, que admite `--tlsv1.2`, `--tlsv1.3`, `--cacert`, `--capath`, `--noproxy` y
  `--proto`. El script solo usa esas y las que la propia sonda ya ejecutó (`wc`, `date`).
- **Archivo:** `/var/log/synolog/synobackup.log`, `-rw-rw----` con uid 1 y gid 19, 54 KB y 511 líneas. No existe en `/var/log/synology/`.
- **Rotación:** al llegar a 2 MB, con 2 copias y sin `copytruncate`: el archivo pasa a ser otro. A este ritmo, una vez cada varios años.
- **Formato:** nivel, fecha `AAAA/MM/DD HH:MM:SS`, usuario y mensaje, separados por tabuladores. Sin CR. Niveles `info`, `err` y `warning`. Mensajes en inglés.

| Nivel | Texto | Veces |
|---|---|---|
| info | `[WebDAV][Hetzner offsite] Backup task started.` | 158 |
| info | `[WebDAV][Hetzner offsite] Backup task finished successfully.` y los corchetes de abajo | 111 |
| info | `[Hetzner offsite] Trigger version rotation.`, sin el tipo | 111 |
| err | `[WebDAV][Hetzner offsite] Failed to run backup task.` | 48 |
| err | `[WebDAV][Hetzner offsite] Exception occurred while backing up data. (...)`, que acompaña al anterior | 47 |
| err | `[WebDAV][Hetzner offsite] Failed to start backup task.` | 1 |
| info | `[WebDAV][Hetzner offsite] Backup integrity check has started.` | 16 |
| info | `[WebDAV][Hetzner offsite] Backup integrity check is finished. No error was found.` | 16 |
| warning | ` Scheduled backup has been skipped because it collides an undergoing backup task...`, con un espacio delante y sin nombre de tarea | 2 |
| info | La creación de la tarea, sin su prefijo | 1 |

- **Corchetes de un final bueno:** `[N files scanned]` y después `[N files unchanged]` (80 veces), `[N new files] [N files unchanged]` (17), `[N new files] [N files modified] [N files
  unchanged]` (13) o `[N new files]` (1).
- **Orden normal al acabar:** inicio, final bueno, rotación de versiones y, a veces, integridad.
- El reloj del NAS volvió al año 2000: 89 líneas y 5 saltos atrás. **La hora de las líneas no es fiable:** manda su orden.
- Lo normal son unos 8 minutos, pero algunas copias tardaron de 8 a 11 horas.
- Hubo 48 días seguidos sin copia buena por un fallo de DNS, y noches sin ninguna línea.
- Luis no tiene SSH al NAS. Entra en DSM y puede crear una tarea en su Programador que ejecute un script y le enseñe la salida.

### Lo que no se ha podido comprobar

| Qué | Cómo se sabrá |
|---|---|
| Si DSM escribe mientras dura la copia | Sonda a las 03:33. Da igual para el script: solo importa cuándo escribe el final |
| Si el Programador permite repetir cada 5 minutos, y si lanza una ejecución con la anterior en marcha | Lo primero, mirando el desplegable. Lo segundo, sin paso: el script lleva cerrojo |
| El texto de una copia cancelada, de una parcial y de una integridad con errores | No están en el registro. El script calla si no es nivel `err`, y avisa el plazo |
| Si Hyper Backup escribe otros corchetes, por ejemplo con archivos borrados | Al verlos: hasta entonces, esa copia buena no cuenta y sale 🔴 por plazo |
| Qué cambia al pasar a DSM 7.2.2, que Luis tiene pendiente | **Repetir la sonda después de actualizar** |
| Si una actualización de DSM conserva `/root` | Sin paso: si lo borra, sale 🔴 por plazo |
| Los nombres exactos de los menús de DSM | Al crear la tarea |

### Fuentes

- [Log Sending, Synology](https://kb.synology.com/en-ro/DSM/help/LogCenter/logcenter_client?version=7): formatos BSD (RFC 3164) o IETF (RFC 5424), por UDP o TCP.
- [Task Scheduler, Synology, página de DSM 6](https://kb.synology.com/en-global/DSM/help/DSM/AdminCenter/system_taskscheduler?version=6): el resultado de un script se puede enviar por
  correo, siempre o solo si termina distinto de 0.
- [Foro heimnetz.de](https://forum.heimnetz.de/threads/log-von-hyperbackup.2257/latest), no oficial: `synobackup.log` en `/var/log/synology/`.

**De las tres solo se han visto los extractos del buscador:** las páginas de Synology no cargaron su texto. No se encontró documentación oficial del formato de
`synobackup.log`, de sus textos, ni de que Log Center reenvíe lo de Hyper Backup o lo haga con TLS.

### Qué se ejecuta

`deploy/vigia-hyperbackup.sh`, **cada 5 minutos en el Programador de tareas de DSM, como root**. Lee las líneas nuevas, avisa si hay un final y termina.
No cambia nada en Java, la API ni la base. Sigue como root: el registro solo lo leen su dueño y el grupo 19, y `/root` solo root. Si DSM no permite
cada 5 minutos, hay que revisar los 10 minutos de "No repetir un éxito viejo".

Reutiliza `report` y `say` de `vigia-job.sh` con `VIGIA_RETRY_FOR=0`, que hace un solo intento. **Sin `vigia_begin`:** pone una salida que avisa de fallo cada vez que el script
termina sin copia. Necesita, por tanto, su propia validación del `id` y su propio cerrojo.

### Qué cuenta como qué

El prefijo de la tarea (`[WebDAV][Hetzner offsite]`) es un argumento y se compara entero, con el espacio que lo sigue: el script lo pone si falta. Solo cuentan líneas completas, acabadas en salto de línea.

| Línea nueva | Acción |
|---|---|
| Nivel `info`, prefijo exacto, `Backup task finished successfully.` y de 2 a 4 corchetes **de texto conocido** hasta el final de la línea | Éxito |
| Cualquiera de nivel `err` con ese prefijo: `Failed to run`, `Failed to start`, `Exception occurred` o una integridad con errores | Fallo |
| Inicio, rotación de versiones, integridad correcta, copia saltada, otra tarea | Nada |
| Cancelada, parcial, otro idioma u otro formato, sin nivel `err` | Nada: avisa el plazo |
| Archivo ausente o ilegible | Nada, y el script termina distinto de 0: avisa el plazo |

- Si en una misma lectura hay fallo y éxito, **manda el fallo**. Puede dejar un 🔴 de más hasta la copia siguiente, nunca un silencio.
- Los corchetes importan: uno podría decir que se omitieron archivos. Solo valen los cuatro que ha enseñado la sonda, con `files scanned` el primero.
- Una copia de 0 archivos que Hyper Backup da por buena cuenta como buena: el número de archivos queda fuera de la entrega.
- Un error de la rotación de versiones, si lleva el prefijo corto de `Trigger version rotation`, no cuenta: no dice nada de la copia.

### No repetir un éxito viejo

**Nunca se usa la hora de las líneas.** Un final es nuevo si no estaba en la lectura anterior y esa lectura es reciente.

- **Se guarda** en `/root/.vigia/ID.state`, con cambio atómico: bytes leídos, SHA-256 de esos bytes, `boot_id`, segundos desde el arranque (`/proc/uptime`) y el aviso pendiente, con
  su `run_id`, su resultado y los segundos desde el arranque en que se vio.
- **Solo se aceptan líneas nuevas si** el principio del archivo conserva el mismo SHA-256, el arranque es el mismo y la lectura anterior es de hace 10 minutos o menos.
- **En otro caso** (primera vez, reinicio, rotación, truncado, tarea parada) se apunta la posición, se olvida el aviso pendiente y no se avisa. Una copia buena que acabe justo ahí da un 🔴 falso: se prefiere al
  silencio.
- **Hora enviada:** la del NAS al detectar el final, hasta 10 minutos después del real. Al reintentar se calcula como "ahora menos los segundos transcurridos según el arranque", que no
  cambian si salta el reloj.
- **Reintentos:** uno por pasada, con el mismo `run_id`, guardado antes de enviar. Un final nuevo sustituye al pendiente.
  - **Un éxito se abandona a los 15 minutos:** uno viejo no puede contar como nuevo.
  - **Un fallo no se abandona** (decidido el 2027-01-02): se intenta hasta que entra o hasta que llega un final nuevo. La API rechaza lo que acabó hace más de 15 minutos, así que pasados
    10 el script manda la hora del envío: con "hace 10 minutos" no entraba si además el reloj iba atrasado. No tapa un éxito posterior: si el script lo ha visto, el fallo ya no existe; si pudo no verlo (reinicio, rotación, parada), lo olvida.
- **Cada aviso lleva una hora posterior a la del último que Vigía pudo aceptar,** que también se guarda. Cuentan los intentos sin respuesta, porque pudo llegar, y no los rechazados (4xx). Sin eso, si el reloj se atrasaba unos minutos entre un éxito y un error, Vigía los tomaba
  por cambiados de orden: respondía 204 y el error no contaba. Solo corrige hasta 20 minutos, lo que puede separar dos horas aceptadas; con más, manda el reloj.
- **Límite conocido:** a una pasada cada 5 minutos, perder una ya deja la lectura al borde de los 10. Si además acaba ahí la copia, sale un 🔴 falso.
- **Límite conocido:** el plazo no cubre un error que llega después de un éxito ya avisado, como una integridad mala. Si Vigía no lo recibe antes de un reinicio, una rotación o una
  parada de más de 10 minutos, se olvida, y la copia buena siguiente lo deja en silencio.
- **Límite conocido: un error se puede perder en silencio.** Aceptado por Claude con permiso de Luis, pendiente de que lo revise. El orden exacto:
  1. Vigía acepta un éxito con el reloj del NAS 4 minutos adelantado, y el script se guarda esa hora.
  2. Vigía cae. El reloj salta a 30 minutos adelantado y aparece un error: se intenta enviar y no hay respuesta.
  3. Vigía vuelve y el reloj queda 9 minutos atrasado. Llega otro error, que sustituye al pendiente.
  4. La hora del intento sin respuesta ha pisado la del éxito aceptado. Queda a más de 20 minutos de la actual, así que ya no se compara con ella, y el error sale con una hora anterior a la
     del éxito. Vigía responde 204 y no lo cuenta: **no hay 🔴, y el script cree que ha avisado.** La copia buena siguiente lo deja enterrado.

  También pasa si al éxito aceptado se le pierde la respuesta y hay una hora disparatada de por medio: suya, al repetirse, o de un final anterior. **Se acepta porque** exige varios saltos de reloj seguidos con Vigía caída en medio, y
  cada arreglo complica más el script: este fallo lo introdujo uno. **El arreglo sería,** sin probar, guardar por separado la hora aceptada y la dudosa, y comparar con cada una. No cubre por sí
  solo estas variantes.
- **Límite conocido, menor** (aceptado igual): si un final sin respuesta llevaba el reloj unos 24 minutos adelantado, el éxito que llega justo al corregirlo recibe 422 hasta que se abandona:
  🔴 falso al vencer el plazo.
- **Si no se puede guardar el estado** no se envía nada: se repetiría el mismo final en cada pasada. Avisa el plazo.
- **NAS en el año 2000:** el certificado aún no sería válido y `curl` no conectaría. Con un desfase menor, la API da 422 (más de 15 minutos de atraso o más de 5 de adelanto). No llega
  nada y avisa el plazo. No se usa `-k` ni se corrige la hora a escondidas. Luis debe revisar NTP en DSM.

### Token y certificado en el NAS

- En `/root/.vigia` (700): `url`, `api.crt` e `ID.header` (600), como en los demás equipos. Lo leen root, cualquier administrador de DSM, porque puede crear tareas como root, y quien
  tenga el disco sin cifrar. Si se filtra, solo permite falsear este trabajo.
- El script también es de root y está fuera de carpetas compartidas: quien pudiera editarlo sería root. Nada de esto debe acabar dentro de la propia copia a Hetzner.
- **Instalar sin SSH:** Luis sube el script, `vigia-job.sh` y `api.crt` a una carpeta privada. Una tarea única los instala, genera el token en el NAS y solo enseña su hash. Después se
  borran la tarea y la carpeta.
- `curl` solo acepta el certificado de Vigía. El del NAS admite TLS 1.2 y 1.3.

### Plazos de Hyper Backup

`schedule: "30 3 * * *"`, **`grace: PT12H`** y **sin `max_runtime`**, `anomaly` ni `start`.

- 11 horas desde las 03:30 son las 14:30. Con 12 queda una hora de margen, y el silencio avisa a las 15:30 del mismo día.
- Los fallos reconocidos no esperan: avisan en unos minutos. Los 48 días habrían sido un 🔴 la primera noche.
- `max_runtime` tendría que ser de unas 12 horas: avisaría a la vez que el plazo y obligaría a enviar `start`.
- Con `PT2H` el aviso sería antes, pero cada copia larga daría un 🔴 falso.

### Descartado en la 2.3

- **Enviar el registro por syslog:** exige otro receptor sin token por trabajo, y otro equipo de la red podría fingir un éxito.
- **Una ejecución diaria a hora fija:** la copia tarda entre 8 minutos y 11 horas.
- **Entrar por SSH, o leer los correos de DSM:** más credenciales o más piezas.
- **Fuera de la entrega:** tamaño y número de archivos, varias tareas, vigilar la hora del NAS y comprobar que la copia se puede restaurar. Que Hyper Backup diga "bien" no demuestra
  esto último.

### Conectar Hyper Backup (lo hace Luis)

Todo por DSM, sin SSH. **Nada de esto se ha probado en un NAS.** Las tareas se han probado en el equipo de desarrollo con carpetas de mentira, contra la API real de los tests, con bash y
dash. Los nombres de los menús pueden cambiar un poco.

**Cómo se lanza cada tarea de esta guía.** Panel de control > Programador de tareas > Crear > Tarea programada > Script definido por el usuario. Usuario `root`, sin "Habilitado" y sin
enviar detalles por correo. Pegar el texto en la orden, cambiar arriba lo que diga, guardar, seleccionarla y Ejecutar. **El resultado:** seleccionar la tarea, Acción, Ver resultado, Ver detalles. Hoy es
la única forma de verlo: el correo del NAS no funciona, porque el permiso de Gmail ha caducado y DSM no guarda el nuevo. Si no aparece nada, mirar si en la configuración del Programador
hay que activar que guarde los resultados.

**AA. Antes de empezar.** Si algo no se cumple, parar aquí:

| Qué | Tiene que dar |
|---|---|
| Vigía v2 en marcha y otro trabajo ya conectado | Ha dado su 🔴 y su 🟢, y lleva una noche avisando bien |
| Panel de control > Opciones regionales > Hora | Sincronizar con un servidor NTP, zona de Madrid, y la hora igual que la del móvil |
| El desplegable de frecuencia, al crear una tarea | Permite **cada 5 minutos**. Sin confirmar. Si no lo permite, parar: hay que revisar los 10 minutos de "No repetir un éxito viejo" |
| La red | El NAS llega a `IP_DE_VIGIA:8443`. Se comprueba en AE |

Hacer la guía entre las 16:00 y las 02:00, sin ninguna copia en marcha. AF y AG avisan con el trabajo de verdad: de madrugada, el éxito de mentira taparía el resultado de esa noche.

**AB. Subir los archivos.** En el equipo de desarrollo, en la carpeta del proyecto y con el `api.crt` del paso A al lado:

```bash
mkdir vigia-instalar && cp deploy/vigia-hyperbackup.sh deploy/vigia-job.sh api.crt vigia-instalar/
cd vigia-instalar && sha256sum vigia-hyperbackup.sh vigia-job.sh api.crt
```

Da tres líneas: se pegan en AC. Con File Station, subir la carpeta a una que solo vea Luis, como `home`. En sus Propiedades sale la ruta completa, del tipo `/volume1/homes/USUARIO/vigia-instalar`.
**Nunca subir `api.key`.**

**AC. Instalar.** Cambiar `ORIGEN`, `IP` y las tres líneas de las sumas. Se puede repetir: no cambia un token que ya exista.

```sh
# tarea: instalar
ORIGEN=/volume1/homes/USUARIO/vigia-instalar
IP=IP_DE_VIGIA
SUMAS='
PEGAR_AQUI_LAS_TRES_LINEAS
'
ID=hyperbackup-nas1
H=/root/.vigia
set -eu
umask 077
export LC_ALL=C
mkdir -p "$H/bin"
chmod 700 "$H" "$H/bin"
N=$H/nuevo
rm -rf "$N"
mkdir "$N"
trap 'rm -rf "$N"' EXIT
cp "$ORIGEN/vigia-hyperbackup.sh" "$ORIGEN/vigia-job.sh" "$ORIGEN/api.crt" "$N/"
# se comprueba la copia, que ya solo puede cambiar root
[ "$(printf '%s\n' "$SUMAS" | grep -c '^[0-9a-f]\{64\}  ')" = 3 ] || { echo "PARA: faltan las sumas"; exit 1; }
printf '%s\n' "$SUMAS" | grep . > "$N/sumas"
(cd "$N" && sha256sum -c sumas) || { echo "PARA: un archivo no es el que se preparó"; exit 1; }
for f in vigia-hyperbackup.sh vigia-job.sh; do bash -n "$N/$f"; done
openssl x509 -in "$N/api.crt" -noout -enddate -ext subjectAltName
chown 0:0 "$H" "$H/bin" "$N"/*
mv -f "$N/vigia-job.sh" "$N/vigia-hyperbackup.sh" "$H/bin/"
mv -f "$N/api.crt" "$H/api.crt"
printf 'https://%s:8443\n' "$IP" > "$H/url"
T=$H/$ID.header
if [ -e "$T" ]; then
  echo "ya había un token: no se cambia"
else
  printf 'Authorization: Bearer %s\n' "$(openssl rand -hex 32)" > "$N/token"
  grep -q '^Authorization: Bearer [0-9a-f]\{64\}$' "$N/token" || { echo "PARA: no se ha creado el token"; exit 1; }
  mv "$N/token" "$T"
fi
chmod 600 "$H/url" "$H/api.crt" "$T" "$H/bin"/*
echo "hash para el YAML: $(sed 's/^Authorization: Bearer //' "$T" | tr -d '\n' | sha256sum | cut -c 1-64)"
rm -rf "$N"
ls -lanR "$H"
echo "instalado"
```

Tiene que dar: tres `OK`, la fecha de caducidad y la IP de Vigía, el hash, y al final `instalado`. En la lista, todo con `0 0` de dueño y grupo, las carpetas `drwx------` y los archivos
`-rw-------`. Salen `url`, `api.crt`, `hyperbackup-nas1.header` y, en `bin`, los dos scripts. Si no dice `instalado`, no ha terminado: leer la última línea.

**El token no sale en ningún sitio:** DSM guarda estos resultados y podría enviarlos por correo. Lo que enseña es su hash. No añadir `set -x` ni un `cat` de ese archivo.

Después, borrar la carpeta subida, también de la papelera de File Station, y la tarea.

**AD. Declarar el trabajo.** Como el paso E, con su copia previa del YAML. Después, reiniciar Vigía y ver un trabajo más en su log:

```yaml
  - id: hyperbackup-nas1
    schedule: "30 3 * * *"
    grace: PT12H
    token_sha256: "EL_HASH_DE_AC"
```

**AE. Comprobar la conexión y leer el registro a mano.** La primera vez no envía ningún resultado a Vigía:

```sh
# tarea: comprobar
ID=hyperbackup-nas1
TAREA='[WebDAV][Hetzner offsite]'
H=/root/.vigia
REGISTRO=/var/log/synolog/synobackup.log
U=$(head -n 1 "$H/url")
pide() { curl -q -s -o /dev/null -w '%{http_code}' --connect-timeout 10 --max-time 40 --proto '=https' --noproxy '*' "$@"; }
bash --version | head -n 1
for f in "$H"/bin/*.sh; do bash -n "$f" && echo "sintaxis bien: $f"; done
echo "sin token, 401: $(pide --cacert "$H/api.crt" --capath /dev/null -X POST "$U/api/v1/checkins/$ID")"
echo "con token y sin datos, 400: $(pide --cacert "$H/api.crt" --capath /dev/null -H "@$H/$ID.header" --data comprobar "$U/api/v1/checkins/$ID")"
pide "$U/" > /dev/null; echo "sin el certificado de Vigía, 60: $?"
echo "líneas de la tarea en el registro, más de 0: $(grep -cF "$(printf '\t')$TAREA " "$REGISTRO")"
for vez in 1 2; do bash "$H/bin/vigia-hyperbackup.sh" "$ID" "$TAREA"; echo "pasada $vez, 0: $?"; done
```

| Línea | Si no da lo que dice |
|---|---|
| 401 sin token | `000`: no llega a Vigía, o el certificado no es el suyo |
| 400 con token | 401: el hash del YAML o el `id` no son los suyos, o falta reiniciar Vigía |
| 60 sin el certificado | Otro número: parar. `curl` no está comprobando con quién habla |
| Líneas de la tarea | Tiene que ser mayor que 0. Con 0, el nombre no coincide y el script callaría siempre |
| Pasada 1 | 0, y "sin una lectura anterior que sirva": es lo normal la primera vez |
| Pasada 2 | 0, y nada más |

**AF. Provocar un fallo y ver su 🔴.** No toca Hyper Backup, ni su registro, ni lo guardado en Hetzner: el script lee un registro de mentira, en otra carpeta y con otro estado. Prueba el script,
el token, la red y la alerta. **No prueba** que un fallo real escriba esa línea: eso solo se ve con uno real, y no hay una forma segura de provocarlo.

```sh
# tarea: provocar
RESULTADO=fallo
ID=hyperbackup-nas1
TAREA='[WebDAV][Hetzner offsite]'
H=/root/.vigia
set -eu
umask 077
P=$H/prueba
mkdir -p "$P"
for f in url api.crt "$ID.header"; do ln -sf "$H/$f" "$P/$f"; done
pasada() { VIGIA_HOME=$P VIGIA_HYPERBACKUP_LOG=$P/registro bash "$H/bin/vigia-hyperbackup.sh" "$ID" "$TAREA"; }
linea() { printf '%s\t2027/01/01 00:00:00\tprueba\t%s %s\n' "$1" "$TAREA" "$2" >> "$P/registro"; }
linea info 'Backup task started.'
pasada
case $RESULTADO in
fallo) linea err 'Failed to run backup task.' ;;
bueno) linea info 'Backup task finished successfully. [1 files scanned] [1 files unchanged]' ;;
*) echo "PARA: RESULTADO es fallo o bueno"; exit 1 ;;
esac
pasada
echo "enviado: $RESULTADO"
```

Tiene que decir `aviso enviado: FAIL` y `enviado: fallo`, y en un minuto llegar **un** 🔴 "hyperbackup-nas1: ha avisado de que falló". Ejecutarla otra vez: ningún 🔴 más.

**AG. Una copia buena y su 🟢.** La misma tarea con `RESULTADO=bueno`. Tiene que decir `aviso enviado: SUCCESS` y en un minuto llegar **un** 🟢. Cuenta como un éxito de verdad: el plazo
siguiente es el de la noche siguiente, y por eso no se hace de madrugada. Después, una tarea con esto, y borrar las dos:

```sh
# tarea: limpiar
rm -rf /root/.vigia/prueba && ls -lan /root/.vigia
```

**AH. Programarlo.** Una tarea nueva, `vigia-hyperbackup`, usuario `root` y esta vez "Habilitado". Programación: todos los días, primera ejecución a las 00:00, **cada 5 minutos**, última a las 23:55.

```sh
/bin/bash /root/.vigia/bin/vigia-hyperbackup.sh hyperbackup-nas1 '[WebDAV][Hetzner offsite]'
```

- **Sin enviar detalles por correo, tampoco "solo si termina mal":** con Vigía caída sería un correo cada 5 minutos. De avisar se encarga Vigía, por el plazo.
- A los 15 minutos, lanzar la tarea de abajo: tiene que dar **menos de 330**. Si da más, el Programador no la está repitiendo.
- Al día siguiente, mirar si DSM guarda un archivo por pasada en la carpeta de resultados. Son 288 al día: si se acumulan, quitar ahí que los guarde.

```sh
# tarea: mirar
read -r a b c leido resto < /root/.vigia/hyperbackup-nas1.state
read -r ahora resto < /proc/uptime
echo "segundos desde la última lectura: $((${ahora%%.*} - leido))"
```

**AI. La primera noche.** Comparar Hyper Backup con Vigía: copia buena y ningún mensaje es lo correcto. Si a las 15:30 sale un 🔴 por plazo con la copia buena, el script no ha reconocido su
final: mirar el resultado de la tarea y repetir la sonda.

#### Mantenimiento

**Rotar el token**, entre las 16:00 y las 02:00. Primera tarea, que enseña el hash nuevo:

```sh
# tarea: rotar 1
ID=hyperbackup-nas1
H=/root/.vigia
set -eu
umask 077
printf 'Authorization: Bearer %s\n' "$(openssl rand -hex 32)" > "$H/$ID.nuevo"
grep -q '^Authorization: Bearer [0-9a-f]\{64\}$' "$H/$ID.nuevo" || { echo "PARA: no se ha creado"; exit 1; }
echo "hash para el YAML: $(sed 's/^Authorization: Bearer //' "$H/$ID.nuevo" | tr -d '\n' | sha256sum | cut -c 1-64)"
```

Cambiar el hash en el YAML, reiniciar Vigía y lanzar la segunda, que solo cambia el token si Vigía ya acepta el nuevo:

```sh
# tarea: rotar 2
ID=hyperbackup-nas1
H=/root/.vigia
set -eu
r=$(curl -q -s -o /dev/null -w '%{http_code}' --connect-timeout 10 --max-time 40 --proto '=https' --noproxy '*' --cacert "$H/api.crt" --capath /dev/null \
  -H "@$H/$ID.nuevo" --data comprobar "$(head -n 1 "$H/url")/api/v1/checkins/$ID") || true
[ "$r" = 400 ] || { echo "PARA: con el token nuevo da $r y no 400"; exit 1; }
mv -f "$H/$ID.nuevo" "$H/$ID.header"
echo "token cambiado"
```

Si dice PARA, el antiguo sigue en el NAS. Volver a poner el hash anterior en el YAML, o arreglar el nuevo: mientras no coincidan, los avisos dan 401.

**Renovar el certificado.** Son los 4 pasos de "Renovar el certificado", y estas tareas hacen el 2 y el 4 en el NAS. Subir `api-nuevo.crt` como en AB, con su suma:

```sh
# tarea: certificado 1
ORIGEN=/volume1/homes/USUARIO/vigia-instalar
SUMA=PEGAR_AQUI_LA_SUMA
H=/root/.vigia
set -eu
umask 077
cp "$ORIGEN/api-nuevo.crt" "$H/api-nuevo.crt"
echo "$SUMA  $H/api-nuevo.crt" | sha256sum -c - || { rm -f "$H/api-nuevo.crt"; echo "PARA: no es el que se preparó"; exit 1; }
cat "$H/api.crt" "$H/api-nuevo.crt" > "$H/api.los-dos"
mv -f "$H/api.los-dos" "$H/api.crt"
echo "certificados aceptados, 2: $(grep -c 'BEGIN CERTIFICATE' "$H/api.crt")"
```

Con el certificado ya cambiado en el LXC y Vigía reiniciada:

```sh
# tarea: certificado 2
ID=hyperbackup-nas1
H=/root/.vigia
set -eu
r=$(curl -q -s -o /dev/null -w '%{http_code}' --connect-timeout 10 --max-time 40 --proto '=https' --noproxy '*' --cacert "$H/api-nuevo.crt" --capath /dev/null \
  -H "@$H/$ID.header" --data comprobar "$(head -n 1 "$H/url")/api/v1/checkins/$ID") || true
[ "$r" = 400 ] || { echo "PARA: solo con el certificado nuevo da $r y no 400"; exit 1; }
mv -f "$H/api-nuevo.crt" "$H/api.crt"
echo "queda solo el nuevo"
```

**Volver atrás, en este orden:**

1. Deshabilitar o borrar la tarea `vigia-hyperbackup` en DSM. La copia a Hetzner no se entera: el script solo lee.
2. Quitar el trabajo del YAML y reiniciar Vigía. Sale un ⚠️ que lo nombra. Si se deja en el YAML, saldrá 🔴 por el plazo.
3. Borrar lo instalado. En este NAS, `/root/.vigia` es solo de esta guía:

```sh
# tarea: borrar
rm -rf /root/.vigia
[ ! -e /root/.vigia ] && echo "borrado"
```

**Después de actualizar DSM**, y al pasar de la 7.1.1 a la 7.2.2. Actualizar lejos de la hora de la copia:

1. Lanzar la tarea de AE. Si falta `/root/.vigia`, la actualización lo ha borrado: repetir AC y cambiar el hash en el YAML, porque el token será otro.
2. **Repetir la sonda** y comparar con "Lo que se sabe": ruta, permisos, tabuladores, niveles, textos y corchetes. Si algo ha cambiado, el script puede callar: avisará el plazo, pero un
   error posterior a una copia buena no lo vería. Hay que corregir el script antes de fiarse.
3. Mirar que la tarea sigue habilitada y cada 5 minutos, con `mirar`.
4. Comparar la noche siguiente, como en AI.

#### Para cerrar la 2.3 de verdad

Queda sin probar hasta que pase en el NAS:

- **Una noche real buena:** que el script reconozca el final y no haya 🔴 a las 15:30.
- **Un fallo real:** que dé su 🔴 en unos minutos, y la copia siguiente su 🟢. Cuando ocurra, apuntarlo aquí.
- El Programador cada 5 minutos y si guarda todos los resultados, bash 4.4.23 y curl 7.79.1, y las tareas de esta guía en DSM.
- Una rotación del registro, un corte de luz, una copia cancelada o parcial, una integridad con errores y que `/root` sobreviva a una actualización.

### Lo que no se podrá probar aquí

El Programador de DSM, sus versiones de las herramientas, una rotación real, un corte de luz y los textos que nunca hayan ocurrido. Hasta ver una noche real buena y un fallo real, la 2.3
está **cerrada solo en el código**.

### La sonda (la ejecuta Luis)

1. Panel de control > Programador de tareas > Crear > Tarea programada > Script definido por el usuario. Usuario `root`, a las **03:33**, y pegar el texto de abajo.
2. Ejecutarla a mano una vez y dejar que corra esa noche. A las 03:33 la copia suele estar en marcha: si la última línea es `started`, DSM escribe durante la copia.
3. Copiar las dos salidas y borrar la tarea.
4. Mirar si el desplegable de repetición permite cada 5 minutos.

Solo lee: no crea archivos ni usa la red. Tapa nombres, usuarios, rutas y direcciones, y cambia por `*` las palabras que no conoce, así que un texto raro puede pedir una segunda vuelta.
Probada en el equipo de desarrollo con dash, bash y un registro inventado: no cambió ningún archivo ni enseñó ninguno de los datos puestos a propósito. **En DSM no está probada.**
Aunque tape los datos, leer la salida antes de copiarla en ningún archivo del repositorio.

```sh
# Solo lee. No crea archivos, no usa la red y tapa todo texto que no conoce.
TAREA='[WebDAV][Hetzner offsite] '
export TAREA LC_ALL=C
PATH=$PATH:/usr/sbin:/sbin:/usr/local/bin
echo "== 1. Sistema"
grep -hE '^(productversion|buildnumber|smallfixnumber)=' /etc.defaults/VERSION 2>&1
grep -hE '^(language|maillang|codepage)=' /etc/synoinfo.conf 2>/dev/null
echo "uid=$(id -u) fecha=$(date '+%Y-%m-%d %H:%M:%S %z') kernel=$(uname -r)"
read -r up resto < /proc/uptime; echo "segundos encendido: $up"
echo "== 2. Herramientas"
for t in bash curl openssl flock sha256sum awk sed tail head stat mktemp mv sync od; do
  printf '%s: ' "$t"; command -v "$t" || echo NO
done
bash -c 'echo "bash $BASH_VERSION"' 2>&1
curl -q -V 2>&1 | head -n 1
openssl version 2>&1
for t in tlsv1.2 tlsv1.3 cacert capath noproxy proto; do
  if curl -q --"$t" x -V >/dev/null 2>&1 || curl -q --"$t" -V >/dev/null 2>&1; then echo "curl --$t: si"; else echo "curl --$t: NO"; fi
done
[ "$(printf abc | head -c 2 2>/dev/null)" = ab ] && echo "head -c: si" || echo "head -c: NO"
for f in /proc/sys/kernel/random/uuid /proc/sys/kernel/random/boot_id; do
  [ -r "$f" ] && echo "$f: se lee" || echo "$f: NO"
done
ls -ldn /root 2>&1 | awk '{print "/root: " $1, "uid=" $3, "gid=" $4}'
echo "== 3. Archivos del registro (permisos, uid, gid, bytes, fecha, nombre)"
for f in /var/log/synolog/*backup* /var/log/synology/*backup* /var/log/synolog/.*[Bb][Aa][Cc][Kk][Uu][Pp]* /var/log/packages/HyperBackup*; do
  [ -e "$f" ] && ls -ldn "$f" | awk '{print $1, $3, $4, $5, $6, $7, $8, $9}'
done
echo "== 4. Rotacion"
for f in $(grep -rlE 'synobackup|synolog/' /etc/logrotate.conf /etc/logrotate.d /usr/local/etc/logrotate.d /etc.defaults/logrotate.d 2>/dev/null); do
  echo "$f"
  grep -hE '^[[:space:]]*(size|minsize|maxsize|rotate|daily|weekly|monthly|yearly|copytruncate|nocopytruncate|create|nocreate|compress|nocompress|delaycompress|missingok|notifempty|dateext)([[:space:]]|$)' "$f"
done
echo "== 5. Contenido"
L=
for f in /var/log/synolog/synobackup.log /var/log/synology/synobackup.log; do
  if [ -z "$L" ] && [ -f "$f" ] && [ -r "$f" ]; then L=$f; fi
done
tapar='
function campo(x, y) {
  y = tolower(x)
  if (y ~ /^(info|information|warn|warning|err|error|notice|system)$/) return x
  if (x ~ /[^0-9 \/:.,+-]/) return "<texto>"
  gsub(/[0-9]/, "9", x); return x
}
function mensaje(s, o, w) {
  o = ""
  if (index(s, tarea) == 1) { o = "[TIPO][TAREA] "; s = substr(s, length(tarea) + 1) }
  else if (index(s, corta) == 1) { o = "[TAREA] "; s = substr(s, length(corta) + 1) }
  while (s != "") {
    if (match(s, /^[0-9]+/)) o = o "N"
    else if (match(s, /^[^][ \t().,:;0-9]+/)) {
      w = substr(s, 1, RLENGTH)
      o = o ((tolower(w) in ok) ? w : "*")
    } else { match(s, /^./); RLENGTH = 1; o = o substr(s, 1, 1) }
    s = substr(s, RLENGTH + 1)
  }
  return o
}
BEGIN {
  tarea = ENVIRON["TAREA"]; corta = tarea; sub(/^\[[^]]*\]/, "", corta)
  n = split("a abort aborted already an and another any are as at available back backed backing backup be because been being broken but by can cancel canceled cancelled cancelling cannot changed check collides complete completed connect connection copied corrupted could data deleted destination did directories disconnected due during error errors exception exist failed file files finish finished folder folders for found from full has have in incomplete information integrity interrupted invalid is it issue issues manually missing modified new no not occurred of on or paused partial partially please process quota resume resumed retry rotation run running scanned schedule scheduled server skipped some space start started stopped success successful successfully suspended system target task terminated the to trigger unable undergoing unexpected unknown unmodified user version versions warning warnings was were while will with without renamed removed added size total la el de copia seguridad tarea iniciada finalizada correctamente ha se cancelada cancelado parcialmente completada parcial omitida", p, " ")
  for (i = 1; i <= n; i++) ok[p[i]] = 1
}
{
  cr = sub(/\r$/, "") ? " <CR>" : ""
  k = split($0, c, "\t"); o = ""
  if (k >= 4) {
    for (i = 1; i <= 3; i++) o = o campo(c[i]) " | "
    m = c[4]; for (i = 5; i <= k; i++) m = m "\t" c[i]
  } else m = $0
  print "tab=" (k - 1) " " o mensaje(m) cr
}'
if [ -z "$L" ]; then
  echo "NO hay ningun synobackup.log que se pueda leer"
else
  echo "archivo: $L"
  ls -lin "$L" | awk '{print "inodo", $1, "bytes", $6}'
  echo "lineas: $(wc -l < "$L")"
  echo "ultimo byte (012 es fin de linea): $(tail -c 1 "$L" | od -An -b)"
  echo "segundos desde la ultima escritura: $(( $(date +%s) - $(stat -c %Y "$L") ))"
  echo "-- textos distintos, con cuantas veces salen"
  tail -n 5000 "$L" | awk "$tapar" | sort | uniq -c | sort -rn | head -n 80
  echo "-- las 6 ultimas lineas, en orden"
  tail -n 6 "$L" | awk "$tapar"
  echo "-- fechas: lineas por anyo y saltos hacia atras, en el orden del archivo"
  tail -n 5000 "$L" | awk -F '\t' '{
    d = $2; if (d !~ /^[0-9]+[\/-][0-9]+[\/-][0-9]+ [0-9:]+$/) { raras++; next }
    y = substr(d, 1, 4); if (!(y in a)) orden = orden " " y; a[y]++
    if (d < antes) atras++; antes = d
  } END { k = split(orden, q, " "); for (i = 1; i <= k; i++) print q[i] ": " a[q[i]]
    print "saltos atras: " atras + 0 ", fechas con otra forma: " raras + 0 }'
fi
echo "== fin"
```

## Después: v3, la app

Panel, avisos propios y tickets leídos por un modelo local. **No forma parte de la v2.** No se
prepara nada para ella todavía.

## Estado de la v2

A 2027-01-02. **Cerrada en el código no es cerrada de verdad:** nada de la v2 está instalado.

| Entrega | Estado |
|---|---|
| 2.0, 2.1, 2.2, 2.3, 2.4 y 2.5 | Cerradas en el código, con su suite en verde |

**Falta:**

- **Hyper Backup:** repetir la sonda al pasar a DSM 7.2.2. La de las 03:33 es opcional.
- **Instalar:** "Antes de instalar" y después "Conectar los trabajos".
- **Pruebas a mano:** los volcados con los programas reales (pasos G, H e I), Proxmox y rsync (K a U, con el plazo vencido real), tamaños e informe (V a Z), Hyper Backup (AA a AI, con una noche buena y un fallo reales), y las 12 de "Pruebas a mano, en
  orden" de la 2.5.
- **Decisiones de Luis:**
  - Revisar todo lo marcado como "pendiente de que lo revise" en cada sección.
  - Si acepta el límite conocido de la 2.3: un error que se puede perder en silencio.
  - Si alguna copia usa rsync por SSH, que hoy no se admite.
  - Si Alertmanager será el único enrutador o se queda como espejo.
  - Si quedarse sin Telegram configurado debe parar el latido.
  - Cuándo se borran los volcados viejos.
  - Los cambios propuestos en `CLAUDE.md` en la 2.2, la 2.4 y la 2.5.
- **Explicación:** Luis tiene preguntas sin contestar de cada entrega. Sin eso, `CLAUDE.md` no las da por buenas.

**Por dónde seguir:**

1. Luis mira si el Programador del NAS permite cada 5 minutos. No depende de instalar nada.
2. Instalar Vigía sin trabajos y conectar un primer volcado.
3. Conectar Hyper Backup, desde el paso AA, solo cuando Vigía ya esté en marcha y otro trabajo avise bien.
