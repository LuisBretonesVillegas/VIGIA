-- Si la tabla está ocupada, fallar pronto y reintentar en vez de esperar sin fin.
SET LOCAL lock_timeout = '5s';

-- Cuándo se retiró el trabajo, mientras no se haya avisado. Nula si no hay aviso pendiente.
ALTER TABLE job_watch ADD COLUMN unreported_retirement timestamptz;
