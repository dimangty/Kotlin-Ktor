#!/bin/bash
set -euo pipefail

CERT_FILE="/etc/keycloak-tls/server.crt.pem"
TRUSTSTORE="/opt/app/truststore.jks"
TRUSTSTORE_PASS="changeit" # NOTE: changeit is the default JKS truststore password — contains only public certificates, NOT a secret
JAVA_CACERTS="${JAVA_HOME:-/opt/java/openjdk}/lib/security/cacerts"

cp "$JAVA_CACERTS" "$TRUSTSTORE"

if [ -f "$CERT_FILE" ]; then
  keytool -importcert -noprompt -trustcacerts \
    -alias keycloak \
    -file "$CERT_FILE" \
    -keystore "$TRUSTSTORE" \
    -storepass "$TRUSTSTORE_PASS"
else
  echo "Warning: Keycloak certificate not found at $CERT_FILE, continuing without custom trust"
fi

exec /app/bin/backend
