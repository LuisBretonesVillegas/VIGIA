-- Estado de cada trabajo, la alerta que quedó sin enviar y el último éxito que
-- se conocía al caer.
CREATE TABLE job_state (
	job_id text PRIMARY KEY CHECK (job_id <> ''),
	status text NOT NULL CHECK (status IN ('UP', 'DOWN')),
	pending_alert text,
	last_success timestamptz,
	updated_at timestamptz NOT NULL
);

-- Sin DELETE: el estado de los trabajos retirados se deja en UP, no se borra.
GRANT SELECT, INSERT, UPDATE ON job_state TO vigia_app;
