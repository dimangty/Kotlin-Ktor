FROM quay.io/keycloak/keycloak:26.0 AS keycloak

FROM registry.access.redhat.com/ubi9/ubi-minimal:9.5

RUN microdnf install -y curl openssl && microdnf clean all

COPY --from=keycloak / /

ENV LANG=en_US.UTF-8
WORKDIR /opt/keycloak
USER 1000
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
