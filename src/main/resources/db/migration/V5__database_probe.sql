-- La sonda escribe aquí para saber si la base admite escrituras. Una sola fila.
CREATE TABLE database_probe (
	only_row boolean PRIMARY KEY DEFAULT true CHECK (only_row),
	checked_at timestamptz NOT NULL
);

INSERT INTO database_probe (checked_at) VALUES (now());

-- Sin SELECT, INSERT ni DELETE: la sonda solo cambia la hora de la fila.
GRANT UPDATE (checked_at) ON database_probe TO vigia_app;
