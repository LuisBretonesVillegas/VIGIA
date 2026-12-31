---
name: entrega
description: Construye una entrega de Vigía v2 con el equipo de agentes, con los tests primero.
argument-hint: "[número de entrega, por ejemplo 2.0]"
disable-model-invocation: true
---

Entrega que hay que construir: **$ARGUMENTS**

Diriges el equipo. Los agentes trabajan de uno en uno, nunca en paralelo, porque tocan los mismos
archivos. Pásale a cada uno el plan aprobado: no ven esta conversación.

Si solo cambia documentación (`README.md`, `docs/`), no lances agentes. `CLAUDE.md`, `.claude/`,
`deploy/`, el pom y la configuración no cuentan como documentación.

Los fallos que aparezcan se arreglan dentro del paso o se apuntan en `docs/diseno-v2.md`, **sin crear
pasos nuevos**. Lo grave (punto 5) y un BLOQUEA de `seguridad` se arreglan siempre, no se apuntan.

1. **Situación.** Lee `CLAUDE.md` y `docs/diseno-v2.md`. Comprueba que `git status` está limpio,
   que la entrega anterior está cerrada y que la suite pasa. Si algo no cuadra, para y dilo.
2. **Plan, en español sencillo.** La entrega se divide **una sola vez, al empezarla, en 4 pasos como
   mucho**. Enséñale a Luis la lista completa. Cada paso lleva un nombre corto en español, sin
   códigos. Con su visto bueno, apunta la lista en `docs/diseno-v2.md`; si ya está apuntada, no
   dividas otra vez: sigue con el primer paso sin cerrar.
   Un paso **no se divide**: si es grande, se hace en varios commits, y cada uno pasa por los puntos
   3 a 9. Si no es seguro hacerlo así, para y explícaselo a Luis.
   Haz el plan del paso que toca. Incluye: qué problema resuelve, archivos que cambian, dependencias
   nuevas, qué queda fuera, qué puede salir mal y cómo se deshace. Añade la **lista de tests**: qué
   debe pasar y qué no debe poder pasar.
   **PARA aquí y espera el visto bueno de Luis. No escribas nada antes.**
3. **`probador`** escribe los tests. Comprueba tú que fallan por el motivo esperado. Después,
   `git add src/test` para fijarlos.
4. **`constructor`** escribe el código. Al terminar, `git diff --name-only -- src/test` tiene que
   salir vacío. Si no, ha tocado los tests: deshaz ese cambio y para.
5. **`rompedor`** intenta romperlo. Cada fallo real se convierte en test de regresión y vuelve a
   `constructor`. Da una vuelta, y otra solo si encontró algo grave: alerta perdida, repetida o
   falsa, vigilancia parada, datos corruptos o fuga de un secreto. Si tras la segunda sigue roto,
   para y explícalo. Lo no grave se corrige con su test, sin otra vuelta.
6. **`seguridad`** revisa el diff. Con un BLOQUEA no hay commit: se arregla y se revisa otra vez.
   También revisa otra vez si después cambia algo más que documentación.
7. **Comprobación final tuya:** suite completa y build. Pega la salida real.
8. **Explicación** para Luis: qué se ha hecho, cómo funciona, qué se descartó, cómo se deshace, y
   dos o tres preguntas para comprobar que lo entiende. **Espera sus respuestas.**
9. **Commit** según la sección Git de `CLAUDE.md`. **Sin push**: solo cuando Luis lo diga.
