#!/bin/sh
set -eu

# Also safe to run manually against an existing development volume.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  --set=app_password="$POSTGRES_APP_PASSWORD" <<'SQL'
SELECT format('CREATE ROLE app_user LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS PASSWORD %L', :'app_password')
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_user')
\gexec
SELECT 'CREATE ROLE app_worker LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT NOBYPASSRLS'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'app_worker')
\gexec
SELECT format('ALTER ROLE app_worker PASSWORD %L', :'app_password')
\gexec
SELECT 'CREATE DATABASE payment_test'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'payment_test')
\gexec
SQL
