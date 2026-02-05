#!/bin/sh
# Configures a Vault for the platform (issue #25): an audit log, short-lived database users made by
# Vault for each service, a policy per service, the shared secrets in the KV store, and the ways the
# services log in (a token each in development, their Kubernetes service account in a cluster).
# Idempotent: run it again after any change.
#
#   VAULT_ADDR, VAULT_TOKEN   where Vault is, and a token allowed to configure it
#   POSTGRES_URL              host:port/database Vault connects to as POSTGRES_ADMIN (it creates and
#                             drops users there)
#   POSTGRES_ADMIN, POSTGRES_ADMIN_PASSWORD
#   DEV_TOKENS=true           create a fixed token per service, "<service>-dev-token" (Compose only)
#   FIELD_ENCRYPTION_KEY      base64 of 32 bytes, stored as platform.encryption.keys.v1 (optional)
#   KUBERNETES_HOST           when set, enable Kubernetes login for the services' service accounts in
#   KUBERNETES_NAMESPACE      that namespace (Vault must be able to reach the API server)
set -eu

: "${POSTGRES_URL:?}" "${POSTGRES_ADMIN:?}" "${POSTGRES_ADMIN_PASSWORD:?}"

# Every request and response, with secrets hashed (HMAC), is written here
if ! vault audit list 2>/dev/null | grep -q '^file/'; then
  vault audit enable file file_path="${VAULT_AUDIT_FILE:-/vault/logs/audit.log}"
fi

vault secrets list | grep -q '^database/' || vault secrets enable database
vault secrets list | grep -q '^secret/' || vault secrets enable -path=secret kv-v2

# The services and the database each owns: <db>_db, owned by the role <db>_user
SERVICES="booking-service:booking inventory-service:inventory payment-service:payment orchestration-service:saga notification-service:notification"
ROLES=""
for entry in $SERVICES; do ROLES="$ROLES${ROLES:+,}${entry%%:*}"; done

vault write database/config/platform \
  plugin_name=postgresql-database-plugin \
  connection_url="postgresql://{{username}}:{{password}}@${POSTGRES_URL}?sslmode=${POSTGRES_SSLMODE:-disable}" \
  username="$POSTGRES_ADMIN" password="$POSTGRES_ADMIN_PASSWORD" \
  allowed_roles="$ROLES" \
  password_authentication=scram-sha-256

for entry in $SERVICES; do
  service=${entry%%:*}
  db=${entry#*:}

  # A user that lives an hour (renewed up to a day), a member of the database's owner. It acts as
  # the owner from login on, so the tables migrations create belong to the owner and outlive it.
  vault write "database/roles/$service" \
    db_name=platform \
    default_ttl=1h max_ttl=24h \
    creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE ${db}_user INHERIT; ALTER ROLE \"{{name}}\" SET role = '${db}_user';" \
    renew_statements="ALTER ROLE \"{{name}}\" VALID UNTIL '{{expiration}}';" \
    revocation_statements="SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \"{{name}}\";"

  # Its own credentials and secrets, and the shared ones; nothing else
  vault policy write "$service" - <<POLICY
path "database/creds/$service" {
  capabilities = ["read"]
}
path "secret/data/$service" {
  capabilities = ["read"]
}
path "secret/data/$service/*" {
  capabilities = ["read"]
}
path "secret/data/application" {
  capabilities = ["read"]
}
path "secret/data/application/*" {
  capabilities = ["read"]
}
path "sys/leases/renew" {
  capabilities = ["update"]
}
path "sys/leases/revoke" {
  capabilities = ["update"]
}
POLICY

  if [ "${DEV_TOKENS:-false}" = "true" ]; then
    vault token lookup "$service-dev-token" >/dev/null 2>&1 ||
      vault token create -id="$service-dev-token" -policy="$service" -orphan -period=768h \
        -display-name="$service" >/dev/null
  fi
done

# Read by every service (Spring Cloud Vault's "application" context)
if [ -n "${FIELD_ENCRYPTION_KEY:-}" ]; then
  vault kv put secret/application platform.encryption.keys.v1="$FIELD_ENCRYPTION_KEY" >/dev/null
fi

if [ -n "${KUBERNETES_HOST:-}" ]; then
  : "${KUBERNETES_NAMESPACE:?}"
  vault auth list | grep -q '^kubernetes/' || vault auth enable kubernetes
  vault write auth/kubernetes/config kubernetes_host="$KUBERNETES_HOST"
  for entry in $SERVICES; do
    service=${entry%%:*}
    vault write "auth/kubernetes/role/$service" \
      bound_service_account_names="$service" \
      bound_service_account_namespaces="$KUBERNETES_NAMESPACE" \
      token_policies="$service" token_ttl=1h token_max_ttl=24h
  done
fi

echo "Vault configured: database roles, policies and audit log for $ROLES"
