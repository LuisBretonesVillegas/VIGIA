#!/bin/bash
# Volcado de una base de MariaDB que avisa a Vigía de cómo ha ido.
# Uso: vigia-dump-mariadb.sh ID CARPETA MINIMO_DE_BYTES BASE
#
# La conexión va en $VIGIA_HOME/ID.cnf (permisos 600), nunca en los argumentos:
#   [client]
#   host=127.0.0.1
#   user=copias
#   password=...

. "$(dirname -- "$(readlink -f -- "$0")")/vigia-job.sh" || exit 64

database=${4-}

dump() {
	[[ $database =~ ^[A-Za-z0-9_][A-Za-z0-9_-]*$ ]] || { say "el nombre de la base no vale"; return 1; }
	# --defaults-file va primero y evita leer otra configuración. Una línea mal
	# escrita de ese archivo sale en el error, y puede ser la contraseña: se tapa.
	# pipefail hace que un fallo de mariadb-dump cuente aunque gzip acabe bien
	mariadb-dump --defaults-file="$VIGIA_HOME/$job.cnf" --single-transaction --routines --events \
		--triggers --comments "$database" \
		2> >(sed -u -E "s/((unknown|ambiguous) (variable|option|suffix)).*/\1 (oculto: revisa $job.cnf)/I" >&2) |
		gzip > "$1"
}

verify() {
	gzip -t -- "$1" && gzip -dc -- "$1" | tail -n 1 | grep -q '^-- Dump completed'
}

vigia_job "${1-}" "${2-}" "${3-}" sql.gz
