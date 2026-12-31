---
name: entrega
description: Construye una entrega de Vigía v2 con el equipo de agentes, con los tests primero.
argument-hint: "[número de entrega, por ejemplo 2.0]"
disable-model-invocation: true
---

Entrega que hay que construir: **$ARGUMENTS**

Diriges el equipo. Los agentes trabajan de uno en uno, nunca en paralelo, porque tocan los mismos
archivos. Pásale a cada uno el plan aprobado: no ven esta conversación.

1. **Situación.** Lee `CLAUDE.md` y `docs/diseno-v2.md`. Comprueba que `git status` está limpio,
   que la entrega anterior está cerrada y que la suite pasa. Si algo no cuadra, para y dilo.
2. **Plan, en español sencillo.** Si la entrega es grande, divídela en partes pequeñas y haz solo
   la primera. Incluye: qué problema resuelve, archivos que cambian, dependencias nuevas,
   qué queda fuera, qué puede salir mal y cómo se deshace. Añade la **lista de tests**: qué debe
   pasar y qué no debe poder pasar.
   **PARA aquí y espera el visto bueno de Luis. No escribas nada antes.**
3. **`probador`** escribe los tests. Comprueba tú que fallan por el motivo esperado. Después,
   `git add src/test` para fijarlos.
4. **`constructor`** escribe el código. Al terminar, `git diff --name-only -- src/test` tiene que
   salir vacío. Si no, ha tocado los tests: deshaz ese cambio y para.
5. **`rompedor`** intenta romperlo. Cada fallo real se convierte en test de regresión y vuelve a
   `constructor`. Máximo 2 vueltas. Si sigue roto, para y explícalo.
6. **`seguridad`** revisa el diff. Con un BLOQUEA no hay commit: se arregla y se revisa otra vez.
7. **Comprobación final tuya:** suite completa y build. Pega la salida real.
8. **Explicación** para Luis: qué se ha hecho, cómo funciona, qué se descartó, cómo se deshace, y
   dos o tres preguntas para comprobar que lo entiende. **Espera sus respuestas.**
9. **Commit** según la sección Git de `CLAUDE.md`. **Sin push**: solo cuando Luis lo diga.
