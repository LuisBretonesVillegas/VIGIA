# Parte común de los trabajos que avisan a Vigía. No se ejecuta: la cargan los
# scripts vigia-*.sh, que tienen que estar en la misma carpeta.
#
# Un trabajo llama a vigia_begin y después a vigia_run con la función que hace y
# comprueba la copia. Define además:
#   keep      la deja como definitiva y da valor a $reported y $unreported, lo que
#             se dice según llegue o no el aviso, y a $bytes si sabe cuánto ocupa;
#             si no puede, no termina con 0
#   discard   borra lo que ha dejado a medias esta ejecución
# Una señal puede llegar en cualquier momento: lo que use discard necesita un
# valor antes de vigia_begin.
# Los volcados ya las tienen al final de este archivo: les basta vigia_job.
#
# En $VIGIA_HOME (/root/.vigia si no se indica, permisos 700):
#   url          https://IP:PUERTO de la API
#   api.crt      el certificado de Vigía, el único que se acepta
#   ID.header    "Authorization: Bearer TOKEN" (permisos 600)
#
# Termina con: 0 copia buena y avisada; 1 copia mala; 2 copia buena, pero el
# aviso no ha llegado; 64 mal llamado; 75 ya hay otra ejecución en marcha;
# 129, 130, 131 o 143 cortado por una señal.

set -uo pipefail
umask 077
export LC_ALL=C
# si se cierra quien lee los mensajes, el trabajo sigue y avisa igual
trap '' PIPE

VIGIA_HOME=${VIGIA_HOME:-/root/.vigia}
# Vigía rechaza un final de hace más de 15 minutos: no pasar de 600
VIGIA_RETRY_FOR=${VIGIA_RETRY_FOR:-600}
VIGIA_RETRY_EVERY=${VIGIA_RETRY_EVERY:-30}
# lo que ocupa la copia, si el trabajo lo sabe. Nunca el del entorno
bytes=

say() {
	printf '%s: %s\n' "$job" "$*" >&2
}

# report RUTA. Un solo run_id y una sola hora de fin en todos los intentos; un
# inicio (/start) no lleva hora, y solo un éxito lleva el tamaño. El token solo lo
# lee curl, de su archivo: no pasa por variables ni argumentos. Deja en $code la
# última respuesta.
report() {
	local url left start=0 now=0 data="run_id=$run_id"
	[ "$1" = /start ] || data+="&finished_at=$finished_at"
	[ -n "$1" ] || [ -z "$bytes" ] || data+="&bytes=$bytes"
	code=
	url=$(head -n 1 -- "$VIGIA_HOME/url")
	if [[ ! $url =~ ^https://[0-9.]+(:[0-9]+)?$ ]]; then
		say "$VIGIA_HOME/url no tiene la forma https://IP:PUERTO; el aviso no ha llegado"
		return 1
	fi
	# segundos desde el arranque: no cambian si se corrige el reloj
	read -r start _ < /proc/uptime
	for ((left = VIGIA_RETRY_FOR / VIGIA_RETRY_EVERY; left >= 0; left--)); do
		# -q va primero: ignora .curlrc, que podría quitar la comprobación. Sin
		# --capath, curl acepta también los certificados del sistema
		code=$(curl -q --silent --show-error --output /dev/null --write-out '%{http_code}' \
			--proto '=https' --noproxy '*' --cacert "$VIGIA_HOME/api.crt" --capath /dev/null \
			--connect-timeout 10 --max-time 40 -H "@$VIGIA_HOME/$job.header" \
			--data "$data" "$url/api/v1/checkins/$job$1")
		case $code in
		204) return 0 ;;
		4[0-9][0-9])
			# repetirlo daría lo mismo, salvo si son demasiadas peticiones
			if [ "$code" != 429 ]; then
				say "Vigía responde $code: el aviso no ha llegado"
				return 1
			fi
			;;
		esac
		read -r now _ < /proc/uptime
		((left > 0 && ${now%%.*} - ${start%%.*} + VIGIA_RETRY_EVERY <= VIGIA_RETRY_FOR)) || break
		sleep "$VIGIA_RETRY_EVERY"
	done
	say "sin respuesta buena (último código: $code): el aviso no ha llegado"
	return 1
}

# Para la copia y todo lo que haya lanzado. Espera 5 segundos como mucho.
stop_work() {
	[ -n "$worker" ] || return 0
	kill -TERM -- "-$worker" 2> /dev/null || return 0
	local i
	for ((i = 0; i < 50; i++)); do
		kill -0 -- "-$worker" 2> /dev/null || return 0
		sleep 0.1
	done
	kill -KILL -- "-$worker" 2> /dev/null
}

# Única salida del script, por el final, por un error o por una señal: mientras
# no se demuestre lo contrario, el resultado es un fallo.
finish() {
	local exit_code=$?
	# desde aquí el resultado no cambia: cortar el aviso solo lo perdería
	trap '' HUP INT QUIT TERM
	trap - EXIT
	if [ -n "$busy" ]; then
		exit 75
	fi
	stop_work
	if [ -n "$verified" ] && keep; then
		if report ""; then
			say "$reported"
			exit 0
		fi
		say "$unreported"
		exit 2
	fi
	discard
	[ -n "$finished_at" ] || finished_at=$(date +%s)
	report /fail
	((exit_code != 0)) || exit_code=1
	exit "$exit_code"
}

# vigia_begin ID ARGUMENTOS. Desde aquí, cualquier salida pasa por finish.
vigia_begin() {
	job=$1
	if [[ ! $job =~ ^[a-z0-9][a-z0-9-]{0,62}$ ]]; then
		printf 'Uso: %s %s\n' "${0##*/}" "$2" >&2
		exit 64
	fi
	worker='' verified='' busy='' finished_at='' reported='' unreported=''
	run_id=$(< /proc/sys/kernel/random/uuid)
	trap finish EXIT
	trap 'exit 129' HUP
	trap 'exit 130' INT
	trap 'exit 131' QUIT
	trap 'exit 143' TERM

	exec 9> "$VIGIA_HOME/$job.lock" || { say "no se puede crear el cerrojo"; exit 1; }
	if ! flock -n 9; then
		# no avisa: el resultado lo dará la que está en marcha, y si no, el plazo
		busy=yes
		say "ya hay otra ejecución en marcha: esta no hace nada"
		exit 75
	fi
}

# vigia_run FUNCION. La copia es buena solo si la función termina con 0.
vigia_run() {
	# en su propio grupo de procesos y de fondo: así una señal se atiende en el
	# momento y se puede parar toda la copia a la vez
	set -m
	"$1" < /dev/null &
	worker=$!
	set +m
	wait "$worker" || exit 1
	finished_at=$(date +%s)
	verified=yes
	exit 0
}

# --- Volcados. El script que carga este archivo define dos funciones:
#   dump ARCHIVO     escribe el volcado en ARCHIVO
#   verify ARCHIVO   termina con 0 solo si el volcado está completo y se lee

work() {
	dump "$partial" || { say "el volcado ha fallado"; return 1; }
	local bytes
	bytes=$(stat -c %s -- "$partial") || return 1
	((bytes >= min_bytes)) || { say "el volcado ocupa $bytes bytes y el mínimo es $min_bytes"; return 1; }
	# con el disco lleno, el error puede salir solo al escribir de verdad
	sync -- "$partial" || { say "el volcado no se ha podido escribir en el disco"; return 1; }
	verify "$partial" || { say "el volcado no está completo o no se puede leer"; return 1; }
}

keep() {
	# -n: nunca encima de otro archivo. sync -f asegura también el nombre
	if bytes=$(stat -c %s -- "$partial") && mv -nT -- "$partial" "$final" &&
		[ ! -e "$partial" ] && sync -f -- "$final"; then
		reported="volcado guardado y avisado: $final"
		unreported="el volcado es bueno y está en $final"
		return 0
	fi
	say "no se ha podido poner su nombre definitivo al volcado"
	return 1
}

discard() {
	# solo lo que ha creado esta ejecución
	[ -z "$partial" ] || rm -f -- "$partial"
}

# vigia_job ID CARPETA MINIMO_DE_BYTES EXTENSION
vigia_job() {
	local dir=$2 extension=$4
	min_bytes=$3
	partial=''
	vigia_begin "$1" 'ID CARPETA MINIMO_DE_BYTES [BASE]'
	[[ $min_bytes =~ ^[1-9][0-9]{0,15}$ ]] || { say "el mínimo de bytes no es un número"; exit 1; }
	# la carpeta no se crea: si falta, puede ser un disco sin montar
	[[ $dir == /* && -d $dir ]] || { say "la carpeta no existe o no es una ruta completa"; exit 1; }
	partial=$(mktemp -- "$dir/.$job.partial.XXXXXXXX") || { say "no se puede escribir en la carpeta"; exit 1; }
	final=$dir/$job-$(date -u +%Y%m%dT%H%M%SZ)-${run_id%%-*}.$extension
	vigia_run work
}
