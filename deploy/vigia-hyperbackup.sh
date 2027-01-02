#!/bin/bash
# Lee en un NAS Synology el registro de Hyper Backup y avisa a Vigía de cómo ha
# acabado la copia. No copia nada: se ejecuta cada 5 minutos, como root, en el
# Programador de tareas de DSM.
# Uso: vigia-hyperbackup.sh ID PREFIJO
#
# PREFIJO es cómo empiezan en el registro las líneas de la tarea, entre comillas:
#   vigia-hyperbackup.sh hyperbackup-nas1 '[WebDAV][Hetzner offsite]'
# El mismo archivo sirve en cada NAS, con su ID, su prefijo y su ID.header.
#
# La hora de las líneas no se usa: el reloj del NAS ha vuelto al año 2000. Una
# línea es nueva si no estaba en la lectura anterior y esa lectura es reciente.
# Si no se puede saber, no avisa, y Vigía alerta al vencer el plazo. Eso cubre una
# copia perdida, no un error que llegue después de un éxito ya avisado.
#
# Termina con: 0 nada pendiente; 1 no se puede leer el registro o guardar el
# estado; 2 el aviso no ha llegado; 64 mal llamado; 75 ya hay otra en marcha.

here=${BASH_SOURCE[0]%/*}
[ "$here" != "${BASH_SOURCE[0]}" ] || here=.
. "$here/vigia-job.sh" || exit 64

# un solo intento por pasada: la siguiente es el reintento
VIGIA_RETRY_FOR=0
VIGIA_PROC=${VIGIA_PROC:-/proc}
log=${VIGIA_HYPERBACKUP_LOG:-/var/log/synolog/synobackup.log}
max_gap=600
# Vigía rechaza un final de hace más de 15 minutos
max_age=900

job=${1-}
prefix=${2-}
prefix="${prefix% } "
if (($# != 2)) || [[ ! $job =~ ^[a-z0-9][a-z0-9-]{0,62}$ || $prefix != \[?*\]\[?*\]' ' ]]; then
	printf "Uso: %s ID '[TIPO][TAREA]'\n" "${0##*/}" >&2
	exit 64
fi
state=$VIGIA_HOME/$job.state

# El archivo abierto, aunque lo roten a mitad, hasta donde llegaba al empezar.
first_bytes() {
	head -c "$1" < "/proc/$$/fd/8"
}

# Lee líneas completas y escribe FAIL, SUCCESS o nada. Manda el fallo.
classify() {
	local line level text result=
	local entry=$'^([a-z]+)\t[^\t]*\t[^\t]*\t(.*)$'
	# solo los textos vistos: otro podría decir que se han omitido archivos
	local good='^Backup task finished successfully\. \[[0-9]+ files scanned\]( \[[0-9]+ (new files|files modified|files unchanged)\]){1,3}$'
	while IFS= read -r line; do
		[[ $line =~ $entry ]] || continue
		level=${BASH_REMATCH[1]} text=${BASH_REMATCH[2]}
		[[ $text == "$prefix"* ]] || continue
		text=${text#"$prefix"}
		if [ "$level" = err ]; then
			result=FAIL
		elif [ "$level" = info ] && [[ -z $result && $text =~ $good ]]; then
			result=SUCCESS
		fi
	done
	printf '%s' "$result"
}

# El cambio es atómico. Sin sync: tras un corte de luz el arranque es otro y el
# estado ya no vale.
save() {
	printf '%s\n' "$end $sum $boot $now${run_id:+ $run_id $outcome $seen}" > "$state.new" &&
		mv -f -- "$state.new" "$state" && return 0
	say "no se puede guardar el estado"
	return 1
}

exec 9> "$VIGIA_HOME/$job.lock" || { say "no se puede crear el cerrojo"; exit 1; }
flock -n 9 || { say "ya hay otra ejecución en marcha: esta no hace nada"; exit 75; }

# antes de leer el registro: así la lectura nunca parece más reciente
read -r now _ < "$VIGIA_PROC/uptime" && read -r boot < "$VIGIA_PROC/sys/kernel/random/boot_id" ||
	{ say "no se sabe cuándo arrancó el equipo"; exit 1; }
now=${now%%.*}

[ -f "$log" ] && exec 8< "$log" || { say "no se puede leer el registro de Hyper Backup"; exit 1; }
# hasta el último salto de línea: una línea a medias se deja para la siguiente
size=$(wc -c < "/proc/$$/fd/8") && last=$(first_bytes "$size" | tail -n 1 | wc -lc) ||
	{ say "no se puede leer el registro de Hyper Backup"; exit 1; }
read -r newlines partial <<< "$last"
end=$size
((newlines > 0)) || end=$((size - partial))
sum=$(first_bytes "$end" | sha256sum) || { say "no se puede leer el registro de Hyper Backup"; exit 1; }
sum=${sum%% *}

number='(0|[1-9][0-9]{0,14})'
uuid='[0-9a-f-]{36}'
run_id='' outcome='' seen='' result='' fresh=
if [ -f "$state" ] && [[ $(< "$state") =~ ^$number\ ([0-9a-f]{64})\ ($uuid)\ $number(\ ($uuid)\ (SUCCESS|FAIL)\ $number)?$ ]]; then
	old=("${BASH_REMATCH[@]}")
	start=${old[1]}
	if [ "${old[3]}" = "$boot" ] && ((now >= old[4] && now - old[4] <= max_gap && start <= end)) &&
		[ "$(first_bytes "$start" | sha256sum)" = "${old[2]}  -" ]; then
		fresh=yes
		run_id=${old[6]} outcome=${old[7]} seen=${old[8]}
		result=$(first_bytes "$end" | tail -c "+$((start + 1))" | classify) ||
			{ say "no se puede leer el registro de Hyper Backup"; exit 1; }
	fi
fi
[ -n "$fresh" ] || say "sin una lectura anterior que sirva: se empieza desde el final del registro"

exit_code=0
if [ -n "$result" ]; then
	read -r run_id < "$VIGIA_PROC/sys/kernel/random/uuid" || { say "no se puede crear el run_id"; exit 1; }
	outcome=$result seen=$now
elif [ -n "$run_id" ] && ((now - seen >= max_age)); then
	say "se abandona un aviso que no ha llegado en 15 minutos"
	run_id='' exit_code=2
fi
# antes de enviar: si se corta, la siguiente pasada repite el mismo run_id
save || exit 1
[ -n "$run_id" ] || exit "$exit_code"

# la hora en que se vio el final, aunque desde entonces haya saltado el reloj
finished_at=$(($(date +%s) - (now - seen)))
path=
[ "$outcome" = SUCCESS ] || path=/fail
report "$path" || exit 2
say "aviso enviado: $outcome"
run_id=
save
