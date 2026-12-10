#!/bin/sh
set -eu

psql -X -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  --set=app_password="$(cat /run/secrets/POSTGRES_APP_PASSWORD)" \
  --set=worker_password="$(cat /run/secrets/app_worker_password)" \
  --set=migrator_password="$(cat /run/secrets/migrator_password)" <<'SQL'
CREATE ROLE app_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS PASSWORD :'app_password';
CREATE ROLE app_worker LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS PASSWORD :'worker_password';
CREATE ROLE payment_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT BYPASSRLS PASSWORD :'migrator_password';
ALTER DATABASE payment_staging OWNER TO payment_migrator;
REVOKE CONNECT, TEMPORARY ON DATABASE payment_staging FROM PUBLIC;
GRANT CONNECT ON DATABASE payment_staging TO app_user, app_worker;
SQL
