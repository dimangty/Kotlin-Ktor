#!/bin/bash
set -euo pipefail

KC_HTTPS_CERT="${KC_HTTPS_CERTIFICATE_FILE:-/opt/keycloak/conf/server.crt.pem}"
KC_HTTPS_KEY="${KC_HTTPS_CERTIFICATE_KEY_FILE:-/opt/keycloak/conf/server.key.pem}"
KC_HTTPS_PORT="${KC_HTTPS_PORT:-8443}"
CLIENT_SECRET="${KEYCLOAK_CLIENT_SECRET:?KEYCLOAK_CLIENT_SECRET must be set}"
PIN_EXCHANGE_SECRET="${KEYCLOAK_PIN_EXCHANGE_SECRET:?KEYCLOAK_PIN_EXCHANGE_SECRET must be set}"
ADMIN_PASSWORD="${KEYCLOAK_ADMIN_PASSWORD:?KEYCLOAK_ADMIN_PASSWORD must be set}"
REALM_ADMIN_PASSWORD="${KEYCLOAK_REALM_ADMIN_PASSWORD:?KEYCLOAK_REALM_ADMIN_PASSWORD must be set}"
ADMIN_USER="${KEYCLOAK_ADMIN:-admin}"

echo "Generating self-signed TLS certificate for Keycloak..."
mkdir -p /opt/keycloak/conf
openssl req -x509 -nodes -days 365 -newkey rsa:2048 \
  -keyout "${KC_HTTPS_KEY}" \
  -out "${KC_HTTPS_CERT}" \
  -subj "/CN=localhost" \
  -addext "subjectAltName=DNS:localhost,DNS:keycloak,IP:127.0.0.1" 2>/dev/null

echo "Injecting secrets into realm import..."
REALM_TEMPLATE="/opt/keycloak/data/realm-template.json"
REALM_WORKING="/opt/keycloak/data/import/shopkmp-realm.json"
mkdir -p /opt/keycloak/data/import

sed \
  -e "s|\${KEYCLOAK_CLIENT_SECRET}|${CLIENT_SECRET}|g" \
  -e "s|\${KEYCLOAK_PIN_EXCHANGE_SECRET}|${PIN_EXCHANGE_SECRET}|g" \
  -e "s|\${KEYCLOAK_ADMIN_PASSWORD}|${ADMIN_PASSWORD}|g" \
  -e "s|\${KEYCLOAK_REALM_ADMIN_PASSWORD}|${REALM_ADMIN_PASSWORD}|g" \
  "$REALM_TEMPLATE" > "$REALM_WORKING"

echo "Starting Keycloak in production mode with realm import..."
/opt/keycloak/bin/kc.sh start \
  --import-realm \
  --https-certificate-file="${KC_HTTPS_CERT}" \
  --https-certificate-key-file="${KC_HTTPS_KEY}" \
  --https-port="${KC_HTTPS_PORT}" \
  --http-enabled=false &
KC_PID=$!

echo "Waiting for Keycloak to be healthy..."
for i in $(seq 1 60); do
  if curl -kfsS "https://localhost:${KC_HTTPS_PORT}/health/ready" >/dev/null 2>&1; then
    echo "Keycloak is healthy."
    break
  fi
  sleep 3
done

echo "Granting token-exchange role to backend service account..."
ADMIN_TOKEN=$(curl -ksS -X POST "https://localhost:${KC_HTTPS_PORT}/realms/master/protocol/openid-connect/token" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "grant_type=password&client_id=admin-cli&username=${ADMIN_USER}&password=${ADMIN_PASSWORD}" \
  | grep -o '"access_token":"[^"]*"' | cut -d'"' -f4 || true)

if [ -n "${ADMIN_TOKEN:-}" ]; then
  TOKEN_EXCHANGE_ROLE_ID=$(curl -ksS -H "Authorization: Bearer ${ADMIN_TOKEN}" \
    "https://localhost:${KC_HTTPS_PORT}/admin/realms/shopkmp/roles/token-exchange" \
    | grep -o '"id":"[^"]*"' | cut -d'"' -f4 || true)

  if [ -n "${TOKEN_EXCHANGE_ROLE_ID:-}" ]; then
    PIN_EXCHANGE_CLIENT_ID=$(curl -ksS -H "Authorization: Bearer ${ADMIN_TOKEN}" \
      "https://localhost:${KC_HTTPS_PORT}/admin/realms/shopkmp/clients?clientId=shopkmp-pin-exchange" \
      | grep -o '"id":"[^"]*"' | head -1 | cut -d'"' -f4 || true)

    if [ -n "${PIN_EXCHANGE_CLIENT_ID:-}" ]; then
      PIN_EXCHANGE_SERVICE_ACCOUNT_ID=$(curl -ksS -H "Authorization: Bearer ${ADMIN_TOKEN}" \
        "https://localhost:${KC_HTTPS_PORT}/admin/realms/shopkmp/clients/${PIN_EXCHANGE_CLIENT_ID}/service-account-user" \
        | grep -o '"id":"[^"]*"' | cut -d'"' -f4 || true)

      if [ -n "${PIN_EXCHANGE_SERVICE_ACCOUNT_ID:-}" ]; then
        curl -ksS -X POST -H "Authorization: Bearer ${ADMIN_TOKEN}" \
          -H "Content-Type: application/json" \
          "https://localhost:${KC_HTTPS_PORT}/admin/realms/shopkmp/users/${PIN_EXCHANGE_SERVICE_ACCOUNT_ID}/role-mappings/realm" \
          -d "[{\"id\":\"${TOKEN_EXCHANGE_ROLE_ID}\",\"name\":\"token-exchange\"}]" >/dev/null 2>&1
        echo "Token-exchange role granted to shopkmp-pin-exchange service account."
      else
        echo "Warning: Could not find shopkmp-pin-exchange service account user ID."
      fi
    else
      echo "Warning: Could not find shopkmp-pin-exchange client."
    fi
  else
    echo "Warning: Could not find token-exchange role."
  fi
else
  echo "Warning: Could not obtain admin token. Token-exchange role not auto-granted to service account."
fi

wait $KC_PID
