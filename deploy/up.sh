#!/bin/sh
# podman-compose does not reliably reject an empty ${VAR:?}, so check here.
set -eu
cd "$(dirname "$0")"
for v in CISYS_DOMAIN DB_PASSWORD KEYCLOAK_ADMIN_CLIENT_SECRET KEYCLOAK_DB_PASSWORD \
    KC_BOOTSTRAP_ADMIN_USERNAME KC_BOOTSTRAP_ADMIN_PASSWORD CISYS_ADMIN_PASSWORD; do
  grep -Eq "^$v=.+" .env || { echo "deploy/.env: $v is not set" >&2; exit 1; }
done
exec podman-compose up -d
