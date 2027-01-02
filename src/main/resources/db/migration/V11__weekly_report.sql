-- El último lunes cuyo informe ya se atendió. Una sola fila, con la hora de la
-- migración: el primer informe es el del lunes siguiente.
CREATE TABLE weekly_report (
	only_row boolean PRIMARY KEY DEFAULT true CHECK (only_row),
	last_slot timestamptz NOT NULL
);

INSERT INTO weekly_report (last_slot) VALUES (now());

-- Sin INSERT ni DELETE: solo cambia la hora de la fila.
GRANT SELECT, UPDATE (last_slot) ON weekly_report TO vigia_app;
