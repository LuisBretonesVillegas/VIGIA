-- Ejecuciones recibidas de los trabajos. De cada run_id vale la primera.
CREATE TABLE job_run (
	job_id text NOT NULL CHECK (job_id <> ''),
	run_id uuid NOT NULL,
	outcome text NOT NULL CHECK (outcome IN ('SUCCESS', 'FAIL')),
	received_at timestamptz NOT NULL,
	PRIMARY KEY (job_id, run_id)
);

-- Sin UPDATE ni DELETE: lo ya recibido no se cambia.
GRANT SELECT, INSERT ON job_run TO vigia_app;
