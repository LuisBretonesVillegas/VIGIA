-- Si la tabla está ocupada, fallar pronto y reintentar en vez de esperar sin fin.
SET LOCAL lock_timeout = '5s';

-- Cuánto ocupa la copia, si el trabajo lo dice. Nula en las anteriores.
ALTER TABLE job_run ADD COLUMN bytes bigint CHECK (bytes >= 0);
