#!/bin/bash
# Volcado de una base de PostgreSQL que avisa a Vigía de cómo ha ido.
# Uso: vigia-dump-postgres.sh ID CARPETA MINIMO_DE_BYTES
#
# La conexión va en $VIGIA_HOME/ID.pg (permisos 600), nunca en los argumentos:
#   [vigia]
#   host=127.0.0.1
#   dbname=documentos
#   user=copias
#   password=...
# pg_dump tiene que ser de la misma versión que el servidor o más nuevo.

. "$(dirname -- "$(readlink -f -- "$0")")/vigia-job.sh" || exit 64

dump() {
	# -w: si falta la contraseña falla, en vez de quedarse esperándola
	PGSERVICEFILE=$VIGIA_HOME/$job.pg pg_dump -w --format=custom --file="$1" --dbname=service=vigia
}

verify() {
	# lo lee entero, no solo el índice
	pg_restore --file=/dev/null "$1"
}

vigia_job "${1-}" "${2-}" "${3-}" dump
