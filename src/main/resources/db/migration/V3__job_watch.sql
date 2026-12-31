-- Desde cuándo se vigila cada trabajo y los éxitos que ya no cuentan.
CREATE TABLE job_watch (
	job_id text PRIMARY KEY CHECK (job_id <> ''),
	watched_since timestamptz NOT NULL,
	retired boolean NOT NULL DEFAULT false
);

-- Sin DELETE: los trabajos retirados se marcan, no se borran.
GRANT SELECT, INSERT, UPDATE ON job_watch TO vigia_app;

CREATE TABLE job_run_discarded (
	job_id text,
	run_id uuid,
	discarded_at timestamptz NOT NULL,
	PRIMARY KEY (job_id, run_id),
	FOREIGN KEY (job_id, run_id) REFERENCES job_run (job_id, run_id)
);

-- Sin UPDATE ni DELETE: un descarte es para siempre.
GRANT SELECT, INSERT ON job_run_discarded TO vigia_app;
