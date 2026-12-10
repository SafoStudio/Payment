#!/bin/sh
set -eu
FLYWAY_PASSWORD=$(cat /run/secrets/migrator_password)
export FLYWAY_PASSWORD
case "${1:-}" in
  info|validate|migrate) exec /flyway/flyway "$1" ;;
  *) exit 64 ;;
esac
