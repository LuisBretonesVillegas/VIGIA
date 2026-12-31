-- Último estado conocido de cada check y la alerta que quedó sin enviar.
CREATE TABLE check_state (
	check_name text PRIMARY KEY,
	status text NOT NULL CHECK (status IN ('UP', 'DOWN')),
	pending_alert text,
	updated_at timestamptz NOT NULL
);

-- Sin DELETE: los checks retirados se dejan en UP, no se borran.
GRANT SELECT, INSERT, UPDATE ON check_state TO vigia_app;
