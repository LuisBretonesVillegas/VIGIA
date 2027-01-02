-- Cuándo empezó cada ejecución, según el reloj de Vigía. No cabe en job_run:
-- el inicio y el final tienen el mismo run_id.
CREATE TABLE job_start (
	job_id text NOT NULL CHECK (job_id <> ''),
	run_id uuid NOT NULL,
	received_at timestamptz NOT NULL,
	PRIMARY KEY (job_id, run_id)
);

-- Sin UPDATE ni DELETE: lo ya recibido no se cambia.
GRANT SELECT, INSERT ON job_start TO vigia_app;

-- Cada minuto se busca el último inicio de cada trabajo, y la tabla no se purga.
CREATE INDEX job_start_last ON job_start (job_id, received_at);
