# Vigía v2: diseño

Contrato para construir la v2. Las reglas de trabajo están en `CLAUDE.md`.

## Problema

La v1 responde a "¿el servicio contesta ahora?". No ve un trabajo nocturno que falla en silencio.
Lo observable es su ausencia, y solo si se sabe cuándo debía haber terminado.

## Trabajo declarado

| Campo | Ejemplo | Uso |
|---|---|---|
| `id` | `dump-documentos` | Identificador estable |
| `schedule` | `0 2 * * *` | Cron, en Europe/Madrid |
| `grace` | `PT2H` | Tolerancia tras la hora prevista |
| `max_runtime` | `PT1H` | Máximo entre `start` y el final |
| `min_bytes` | `50MB` | Tamaño mínimo |
| `anomaly` | `0.5` | Desviación máxima respecto a la mediana reciente (entrega 2.4) |

Plazo = siguiente ejecución prevista tras el último éxito + `grace`.
Ojo: el cron de Spring usa 6 campos y el de la tabla 5. Hay que decidir y probar la conversión.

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
