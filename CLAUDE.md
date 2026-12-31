# CLAUDE.md

Reglas de este proyecto. Se cargan en cada sesión.
Si algo aquí choca con lo que te pido en el chat, gana el chat — pero avísame de que estás
saltándote una regla.

---

## Proyecto

- **Qué es:** Vigía, vigilante del homelab ED50. Su propósito principal desde la v2 es
  comprobar que **los trabajos programados se han hecho y han salido bien**, sobre todo las
  copias de seguridad. Nace de unos backups que fallaron en silencio durante años.
- **De dónde viene:** la v1 solo pregunta por HTTP y ping si un servicio responde. Eso se
  mantiene sin cambios, pero ya no es la razón de ser del proyecto.
- **Qué no es:** un sustituto de Prometheus. Discos, temperatura, memoria y SAI los mira
  Prometheus. Vigía mira si el trabajo se ha hecho.
- **Stack:** Java 21, Spring Boot 4.1.0, Maven con wrapper (`./mvnw`).
- **Entrada principal:** `src/main/java/dev/luisbretones/vigia/VigiaApplication.java`
- **Contexto extra:** @README.md
  El README describe la v1. Si choca con este archivo, manda este archivo.
- **Despliegue:** jar en un LXC Debian como servicio systemd, usuario sin privilegios.
  Más adelante, contenedor en Kubernetes. No adelantes nada de Kubernetes todavía.
  Sigue en Java con Spring Boot (decidido el 2026-12-31). No propongas reescribirlo.

## Vigía v2: check-in con plazo

Cada trabajo avisa a Vigía **solo cuando ha terminado y ha superado sus comprobaciones**.
Si el aviso no llega antes del plazo, Vigía alerta. Lo que se vigila es la ausencia.

- **Plazo** = siguiente ejecución prevista tras el último éxito + tolerancia (`grace`).
  Cron en Europe/Madrid. Siempre con un `java.time.Clock` inyectado, nunca `now()` directo.
- **Señales:** `start`, `success` (bytes, duración, sha256, código de salida) y `fail` (motivo).
- **Pasa a DOWN si:** vence el plazo, llega un `fail`, un `start` supera `max_runtime` o el
  tamaño se desvía demasiado de la mediana reciente.
- **Se conserva la propiedad central:** una alerta por incidente y otra por recuperación.
- **La máquina de estados sigue sin importar nada de Spring.**
- **Idempotencia por `run_id`:** un reintento no duplica la ejecución.
- **Al reiniciar** se recalculan los plazos desde lo guardado. Un plazo vencido durante la
  caída genera una sola alerta.

| Entrega | Contenido | Se cierra cuando |
|---|---|---|
| 2.0 | Persistencia en PostgreSQL con Flyway | Reiniciar no genera ni pierde alertas |
| 2.1 | API de check-in y volcados de PostgreSQL y MariaDB | Detecta un volcado roto a propósito |
| 2.2 | Copias de Proxmox (vzdump) y rsync | Detecta un plazo vencido, simulado y real |
| 2.3 | Hyper Backup | El parser pasa con líneas reales del log |
| 2.4 | Tamaños anómalos e informe semanal | Detecta un volcado truncado |
| 2.5 | Outbox hacia Alertmanager, métricas y heartbeat | La alerta llega aunque Alertmanager haya caído |

**De una en una y en orden.** No empieces una entrega sin cerrar la anterior, ni metas en una
lo que toca en otra. **Fuera de alcance en toda la v2:** alta disponibilidad y la app (panel, tickets
y avisos propios), que será la v3.

Diseño completo en `docs/diseno-v2.md`. Cada entrega se construye con `/entrega 2.x`, que dirige a
`probador`, `constructor`, `rompedor` y `seguridad`.

**Cuándo se lanzan los agentes**, dentro y fuera de `/entrega`:

- Si solo cambia documentación (`README.md`, `docs/`), no se lanzan agentes. `CLAUDE.md`,
  `.claude/`, `deploy/`, el pom y la configuración no cuentan como documentación.
- `rompedor` da una vuelta. Da otra solo si encontró algo grave: alerta perdida, repetida o falsa,
  vigilancia parada, datos corruptos o fuga de un secreto. Si tras la segunda sigue roto, para y
  explícalo. Lo no grave se corrige con su test, sin otra vuelta.
- `seguridad` revisa antes del commit siempre que cambie algo más que documentación, y otra vez si
  después de su revisión cambia algo más que documentación. Con un BLOQUEA no hay commit, tampoco
  fuera de `/entrega`: se arregla y se revisa otra vez.

## Regla de la explicación

Sustituye a la regla de la pizarra de la v1. En la v2 los agentes sí escriben el motor, el
scheduler, la máquina de estados y las alertas, con esta condición: **nada se da por bueno si
Luis no sabe explicarlo.**

- Cambios pequeños, que se puedan leer de una sentada.
- Al cerrar cada cambio, explica en español sencillo qué problema resuelve, cómo funciona,
  qué alternativa se descartó y cómo se deshace.
- Termina con dos o tres preguntas para que Luis compruebe que lo ha entendido.
- Las decisiones de diseño se proponen, no se toman: las decide Luis.

## Seguridad: regla absoluta

Manda sobre plazos, comodidad y funciones nuevas. Es la única regla de este archivo que **no** se
salta porque se pida en el chat: si una petición la rompe, para, explícalo y propón otra forma.
Lo que no se pueda hacer seguro no se hace.

La v1 no aceptaba conexiones. La v2 abre una API, así que cada entrega se revisa con esto:

- Un token por trabajo, en la cabecera `Authorization`. Solo se guarda su hash y se compara en
  tiempo constante. Un token solo sirve para su trabajo.
- Sin token válido no se revela si el trabajo existe.
- Límite de tamaño en las peticiones y de frecuencia por cliente.
- Todo lo que llega es hostil: se valida, no se concatena en SQL ni en comandos, y se limpia
  antes de escribirlo en un log o en un mensaje de Telegram.
- El usuario de la base de datos tiene los permisos mínimos.
- La API es solo de la red interna. Nunca se publica en Internet.

## Comandos

`java` y `mvn` NO están en el PATH. El único JDK instalado es `~/.jdks/temurin-25.0.4`
(el bytecode sale con target 21 vía `java.version` del pom). Prefija siempre `JAVA_HOME`:

| Acción | Comando |
|---|---|
| Tests (todos) | `JAVA_HOME=$HOME/.jdks/temurin-25.0.4 ./mvnw test` |
| Un solo test | `JAVA_HOME=$HOME/.jdks/temurin-25.0.4 ./mvnw test -Dtest=NombreDelTest` |
| Build (jar + tests) | `JAVA_HOME=$HOME/.jdks/temurin-25.0.4 ./mvnw package` |
| Ejecutar en local | `JAVA_HOME=$HOME/.jdks/temurin-25.0.4 ./mvnw spring-boot:run -Dspring-boot.run.arguments=--vigia.config=./checks.yml` |
| Formatear | `JAVA_HOME=$HOME/.jdks/temurin-25.0.4 ./mvnw spotless:apply` |

Formateador: Spotless con el formatter de Eclipse (`spotless:check` corre en `verify`).
Ojo: los formatters palantir/google NO funcionan con el JDK 25 local (usan APIs internas
de javac eliminadas); el de Eclipse sí porque embebe su propio compilador.
Los tipos los comprueba el compilador en `test-compile`. Usa **siempre** estos comandos. No inventes otros, no instales herramientas
nuevas ni añadas dependencias sin preguntarme antes.
Para iterar rápido ejecuta el test concreto, no la suite entera. La suite entera solo antes
de dar algo por terminado.

## Secretos y configuración

- Los servicios vigilados van en un YAML externo pasado con `--vigia.config=/ruta/checks.yml`.
  Nada hardcodeado. El `checks.yml` real no se versiona; en el repo solo `checks.example.yml`.
- Token y chat de Telegram SOLO por variables de entorno `VIGIA_TG_TOKEN` y `VIGIA_TG_CHAT`.
  Nunca en YAML, código, logs, tests ni mensajes de error.
- Este repo acabará siendo público (portfolio). Nada de tokens ni datos sensibles en
  archivos versionados.

---

## Regla de oro

**Nada está hecho hasta que un comando lo demuestra.**

- No digas "listo", "funciona", "arreglado" o "debería funcionar" sin pegar la salida real
  del comando que lo prueba.
- Muestra evidencia: el comando que ejecutaste y lo que devolvió. No afirmes el éxito, enséñalo.
- Si algo no lo puedes verificar con un comando, dilo explícitamente en vez de asumirlo.

---

## Flujo obligatorio

Para cualquier cambio que no sea trivial (más de un archivo, o no sabrías describir el diff
en una frase):

### 1. Explorar
Lee el código relevante antes de tocar nada. Busca patrones ya existentes en el repo y
síguelos. No inventes una arquitectura paralela.
Si la investigación va a requerir leer muchos archivos, **usa un subagente** para no llenarme
el contexto.

### 2. Planear
Escribe el plan antes de escribir código: qué archivos cambian, qué interfaces, qué queda
**fuera de alcance**, y cómo se verificará al final.
Si el plan tiene decisiones ambiguas, pregúntame **antes** de implementar, no después.

### 3. RED — test que falla primero
- Escribe primero **todos** los tests del cambio: el comportamiento deseado, las restricciones,
  los límites y lo que no debe poder pasar (seguridad incluida). Enséñame la lista en español
  sencillo antes de implementar.
- Ejecútalos y **confirma que fallan** por el motivo esperado. Pega la salida.
- Si alguno pasa antes de existir la implementación, el test está mal: bórralo y reescríbelo.
- **NUNCA** escribas implementación antes de tener un test en rojo.

### 4. GREEN — mínimo código para pasar
- Solo lo necesario para poner el test en verde. Nada de "ya que estoy".
- Ejecuta los tests. Todos en verde.

### 5. REFACTOR
- Limpia sin cambiar comportamiento. Tests en verde después de cada paso.

### 6. Rompe tu propio código
Ver la sección **Fase adversarial** más abajo. No te la saltes.

### 7. Revisión
Los cambios que solo tocan documentación (`README.md`, `docs/`) no la necesitan. Para el resto:
Lanza `/code-review`, o un subagente en contexto limpio que solo vea el diff y el plan.
Instrucción para el revisor: **reporta huecos de corrección o requisitos incumplidos, no
preferencias de estilo.**
Un revisor al que le pides fallos siempre encuentra alguno; no persigas todos o acabaremos
con abstracciones y código defensivo de más.

### 8. Commit
Al cerrar un cambio lógico completo, según la sección **Git**. Mensaje descriptivo, en
imperativo, explicando el *porqué* no el *qué*.

---

## Fase adversarial — intenta romperlo

Cuando los tests estén en verde, **cambia de sombrero**: tu trabajo ahora es demostrar que
el código está mal. Usa el subagente `rompedor` o recorre esta lista tú mismo, y por cada
punto que aplique escribe un test que intente romperlo:

**Entradas**
- Vacío, `null`, cadena vacía, lista vacía, `0`, negativos.
- Valores enormes (desbordamiento, off-by-one en los límites).
- Unicode, saltos de línea, espacios al inicio/final, mayúsculas/minúsculas.
- Tipos incorrectos y entradas malformadas (YAML roto incluido).

**Estado y flujo**
- ¿Qué pasa si se llama dos veces? ¿Es idempotente?
- ¿Y si se llama en orden distinto al esperado?
- Condiciones de carrera, concurrencia, reentrada (el scheduler es concurrente).
- Estado a medio escribir cuando algo falla a mitad: ¿queda consistente?

**Entorno**
- Fallo de red, timeout, respuesta 500, respuesta con formato inesperado.
- Archivo inexistente, sin permisos, ruta con espacios.
- Variable de entorno ausente o vacía.

**Seguridad**
- Petición sin token, con token de otro trabajo, repetida, enorme o con campos inesperados.
- Secretos o credenciales en el código, en logs o en mensajes de error.
- Datos sensibles expuestos en trazas de error.

**Calidad del test**
- ¿Este test falla si rompo la implementación a propósito? Compruébalo: introduce el fallo,
  verifica que el test se pone rojo, deshazlo.
- Un test tautológico (`esperado = funcion(x); assert resultado == esperado`) es verde por
  construcción y no prueba nada. Bórralo.

**Cada fallo que encuentres se convierte en un test de regresión permanente** en
`src/test/java/dev/luisbretones/vigia/regression/`. No lo arregles en silencio:
enséñame el test rojo antes de arreglarlo.

---

## Cuando algo se rompe

1. **Reproduce primero.** Escribe un test que falle reproduciendo el bug. Sin test que falle
   no hay arreglo.
2. **Causa raíz, no síntoma.** Explícame por qué falla antes de tocarlo. Nada de parches que
   hagan desaparecer el error sin entenderlo.
3. Arregla con el cambio **más pequeño** posible.
4. Ejecuta el test: rojo → verde. Ejecuta la suite completa: sin regresiones.
5. El test se queda en el repo para siempre.

**Si llevas 3 intentos fallidos con el mismo problema: PARA.** No sigas probando variaciones.
Resume qué has intentado, qué has descartado y cuál es tu mejor hipótesis, y pregúntame.

---

## Prohibido

Estas son las formas de aparentar que algo funciona sin que funcione. **No hagas ninguna:**

-  Modificar, relajar o borrar un test para que pase. Si un test falla, el problema es el código.
-  `@Disabled`, comentar tests o bajar el umbral de cobertura.
-  Hardcodear el valor que espera el test en vez de calcularlo.
- `catch` vacío o tragarse excepciones para que el flujo continúe.
-  Suprimir avisos del compilador (`@SuppressWarnings`) sin explicarme por qué.
-  Mockear precisamente aquello que se está probando.
-  Ampliar el alcance: tocar archivos que no tienen que ver con la tarea.
-  Dejar `TODO`, código muerto, o métodos que devuelven valores falsos "de momento".
-  Commitear `.env`, claves, tokens o credenciales.

Si crees que una de estas está justificada, **para y pregúntame**. No la apliques por tu cuenta.

---

## Git

- Rama única: `main`.
- **Commit** sin preguntar, al cerrar un cambio lógico completo. No uno por cada prompt ni por
  cada archivo tocado.
  - Un commit, una idea: no mezcles una función nueva con un refactor o un arreglo.
  - Solo con la suite en verde. Nada a medias ni que no compile.
  - El test va en el mismo commit que el código que prueba.
  - Revisa el diff antes: sin secretos, sin restos de depuración y sin cambios ajenos.
- Mensajes de commit en inglés y sin firma de Claude (`Co-Authored-By`). La autoría se explica
  en el README.
- **Push solo cuando Luis lo diga.** Que haya commits pendientes no es permiso para subirlos.
- No hagas `git add .` — añade archivos explícitamente.
- No reescribas historia (`rebase`, `--force`, `reset --hard`) sin que te lo pida.

---

## Definición de HECHO

Antes de decirme que has terminado, comprueba y pégame la salida de todo esto:

- [ ] Tests nuevos escritos **antes** de la implementación y vistos en rojo primero
- [ ] Suite completa en verde (`./mvnw test`)
- [ ] Build correcto (`./mvnw package`)
- [ ] Fase adversarial ejecutada, con los tests de regresión que salieron de ella
- [ ] Diff revisado: nada fuera de alcance, sin secretos, sin código muerto
- [ ] Resumen de qué cambiaste, qué decidiste y qué queda pendiente
