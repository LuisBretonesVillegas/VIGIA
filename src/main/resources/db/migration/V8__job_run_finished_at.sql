-- Si la tabla está ocupada, fallar pronto y reintentar en vez de esperar sin fin.
SET LOCAL lock_timeout = '5s';

-- Cuándo terminó la ejecución según el equipo del trabajo. Nula en las anteriores.
ALTER TABLE job_run ADD COLUMN finished_at timestamptz;
