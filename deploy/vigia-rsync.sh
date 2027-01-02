#!/bin/bash
# Copia una carpeta en otra con rsync y avisa a Vigía de cómo ha ido.
# Uso: vigia-rsync.sh ID ORIGEN DESTINO [MAXIMO_DE_BORRADOS]
#
# Las dos rutas son completas y locales o ya montadas. Sin el último argumento
# se queda en el destino lo que ya no está en el origen; con él se borra, y si es
# más que ese máximo no copia nada.
#
# Antes de la primera copia, crear una marca en cada carpeta. Dice que es la
# buena y que está montada; sin ella no se copia. No se crean nunca solas:
#   echo ID > ORIGEN/.vigia-origen
#   echo ID > DESTINO/.vigia-destino
#
# Es un espejo, no un histórico: un archivo estropeado en el origen sustituye al
# bueno del destino.

. "$(dirname -- "$(readlink -f -- "$0")")/vigia-job.sh" || exit 64

source_mark=.vigia-origen
target_mark=.vigia-destino

marked() {
	[[ -f $1 && $(head -c 100 -- "$1" 2> /dev/null) == "$job" ]] && return 0
	say "no está la marca de este trabajo en $2: ¿sin montar, o no es esa carpeta?"
	return 1
}

# Las dos carpetas son las de este trabajo, siguen en su sitio y hay algo que
# copiar.
ready() {
	marked "$from/$source_mark" "el origen" && marked "$to/$target_mark" "el destino" || return 1
	[[ $source -ef $from && $target -ef $to ]] || { say "una de las carpetas ya no es la que era"; return 1; }
	# carpetas sin ningún archivo, o solo con marcas, tampoco son datos
	[ -n "$(find "$from/" ! -type d ! -name "$source_mark" ! -name "$target_mark" -print -quit)" ] ||
		{ say "el origen está vacío"; return 1; }
}

# inside A B. A es B o está dentro. Mira la carpeta de verdad, no su ruta: un
# montaje "bind" o un enlace no lo esconden. Si no se puede saber, es que sí.
inside() {
	local found
	found=$(find "$2/" -ignore_readdir_race -type d -samefile "$1/." -print -quit) && [ -z "$found" ] && return 1
	say "el origen y el destino son la misma carpeta, o uno está dentro del otro"
}

mirror() {
	rsync -a --exclude="/$source_mark" --exclude="/$target_mark" "$@" "$from/" "$to/"
}

# patient FUNCION. 24 es que un archivo ha desaparecido mientras rsync lo leía: se
# repite una vez.
patient() {
	local code
	"$1"
	code=$?
	[ "$code" = 24 ] || return "$code"
	say "han desaparecido archivos mientras rsync leía: se repite una vez"
	ready && "$1"
}

# solo borrar: con las dos últimas, rsync no crea ni cambia ningún archivo
prune=(--delete --delete-delay --existing --ignore-existing)

# Un ensayo que cuenta lo que se borraría. rsync escribe los saltos de línea de
# un nombre como \#012: cada línea es un solo archivo. Una marca entre lo que se
# borraría es la carpeta de otro trabajo.
count_deletions() {
	deletions=$(mirror -n -i "${prune[@]}" | awk '
		/^\*deleting / {n++}
		/^\*deleting .*\/\.vigia-(origen|destino)$/ {mark = 1}
		END {print mark ? "marca" : n + 0}')
}

few_deletions() {
	patient count_deletions || { say "el ensayo de borrado ha fallado"; return 1; }
	[ "$deletions" != marca ] || { say "se borraría una carpeta con la marca de un trabajo"; return 1; }
	((deletions <= max)) || { say "se borrarían $deletions archivos y el máximo es $max"; return 1; }
}

copy() {
	# se usan las carpetas abiertas, no sus rutas: si algo se desmonta a mitad,
	# rsync no pasa a ver la carpeta vacía que queda debajo
	exec 7< "$source" 8< "$target" || { say "no se puede abrir el origen o el destino"; return 1; }
	from=/proc/$BASHPID/fd/7 to=/proc/$BASHPID/fd/8
	ready || return 1
	# sin esperar y sin el cerrojo. Si la copia acaba antes, finish lo corta
	report /start 7<&- 8<&- 9>&- &
	! inside "$from" "$to" && ! inside "$to" "$from" || return 1
	[ -z "$max" ] || few_deletions || return 1
	patient mirror || { say "rsync ha fallado (código $?)"; return 1; }
	# borrar va aparte, y solo tras una copia completa: un 24 no frena a --delete,
	# y el origen puede haberse vaciado mientras copiaba
	ready || return 1
	if [ -n "$max" ]; then
		few_deletions || return 1
		mirror "${prune[@]}" --max-delete="$max" || { say "rsync ha fallado al borrar (código $?)"; return 1; }
		ready || return 1
	fi
	sync -f -- "$to/" || { say "la copia no se ha podido escribir en el disco"; return 1; }
}

keep() {
	reported="copia hecha y avisada: $target"
	unreported="la copia es buena y está en $target"
}

# rsync quita él mismo lo que deja a medias
discard() { :; }

vigia_begin "${1-}" 'ID ORIGEN DESTINO [MAXIMO_DE_BORRADOS]'
# una ruta con espacios y sin comillas llega como argumentos de más
(($# == 3 || $# == 4)) || { say "faltan o sobran argumentos"; exit 1; }
[[ $2 == /* && $3 == /* ]] || { say "las rutas tienen que ser completas"; exit 1; }
max=
if (($# == 4)); then
	max=$4
	[[ $max =~ ^[1-9][0-9]{0,8}$ ]] || { say "el máximo de borrados no es un número"; exit 1; }
fi
source=$(readlink -e -- "$2") && target=$(readlink -e -- "$3") && [[ -d $source && -d $target ]] ||
	{ say "el origen o el destino no existe o no es una carpeta"; exit 1; }
vigia_run copy
