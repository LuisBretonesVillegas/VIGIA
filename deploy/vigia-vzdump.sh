#!/bin/bash
# Apunta cómo va una copia de vzdump y avisa a Vigía al empezar y al acabar. Lo
# llama la plantilla vigia-vzdump-hook.example, que es la que ejecuta vzdump.
# Uso: vigia-vzdump.sh ID MINIMO_DE_MAQUINAS PID_DE_VZDUMP FASE [MODO VMID]
#
# Aquí no se usa la red: el aviso lo manda otro proceso, ya fuera de vzdump.

# vzdump vacía el entorno: bash pone un PATH, pero sin exportarlo
export PATH
VIGIA_RUN=${VIGIA_RUN:-/run/vigia}
self=$(readlink -f -- "$0")

# El emisor: vigia-vzdump.sh --send ID RUTA RUN_ID HORA_DE_FIN
if [ "${1-}" = --send ]; then
	exec > >(logger -t vigia-vzdump) 2>&1
	. "${self%/*}/vigia-job.sh" || exit 1
	job=$2 run_id=$4 finished_at=$5
	report "$3"
	exit
fi

set -u
umask 077
id=$1 min_guests=$2 vzdump=$3 phase=${4-}
# el id va en rutas y en la URL
[[ $id =~ ^[a-z0-9][a-z0-9-]{0,62}$ && $vzdump =~ ^[0-9]+$ ]] || exit 64

# job-init no: vzdump la ejecuta antes de coger su cerrojo, así que puede llegar
# en mitad de otra copia
case $phase in
job-start | backup-start | backup-end | backup-abort | log-end | job-end | job-abort) ;;
*) exit 0 ;;
esac

# Los apuntes son de este vzdump, no del trabajo: un PID con su hora de arranque
# no se repite. El nombre del proceso puede llevar espacios y paréntesis
stat=$(< "/proc/$vzdump/stat") || exit 1
read -ra fields <<< "${stat##*) }"
notes=$VIGIA_RUN/$id.$vzdump-${fields[19]}

# send RUTA RUN_ID. En otra sesión y sin nada heredado: vzdump no lo espera, y
# parar la copia no lo corta.
send() {
	setsid -f /bin/bash "$self" --send "$id" "$1" "$2" "$(date +%s)" < /dev/null > /dev/null 2>&1
}

# Con un apunte perdido no se puede saber si la copia es buena: sin apuntes, el
# final es un fallo.
note() {
	printf '%s\n' "$1" >> "$notes" || rm -f -- "$notes"
}

case $phase in
job-start)
	mkdir -p -m 700 -- "$VIGIA_RUN"
	# con el cerrojo de vzdump cogido, los de otro son de una copia cortada
	rm -f -- "$VIGIA_RUN/$id".*
	run_id=$(< /proc/sys/kernel/random/uuid)
	note "$run_id"
	send /start "$run_id"
	;;
backup-start | backup-end | backup-abort | log-end)
	[ ! -f "$notes" ] || note "$phase"
	;;
job-end | job-abort)
	lines=()
	[ ! -f "$notes" ] || mapfile -t lines < "$notes"
	rm -f -- "$notes"
	run_id=${lines[0]-}
	[[ $run_id =~ ^[0-9a-f-]{36}$ ]] || { run_id=$(< /proc/sys/kernel/random/uuid); phase=job-abort; }
	starts=0 ends=0 logs=0 aborts=0
	for line in "${lines[@]:1}"; do
		case $line in
		backup-start) ((starts += 1)) ;;
		backup-end) ((ends += 1)) ;;
		log-end) ((logs += 1)) ;;
		*) ((aborts += 1)) ;;
		esac
	done
	# job-end llega también con máquinas fallidas. Una buena pasa por backup-start,
	# backup-end y log-end: así se nota aunque se pierda algún apunte de la mala
	if [[ $phase = job-end && $min_guests =~ ^[1-9][0-9]{0,4}$ ]] &&
		((aborts == 0 && starts == ends && ends == logs && ends >= min_guests)); then
		send "" "$run_id"
	else
		send /fail "$run_id"
	fi
	;;
esac
