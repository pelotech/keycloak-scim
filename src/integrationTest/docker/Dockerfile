# The Keycloak image for the integration tests. It runs the Keycloak build
# step once here, so each test container can use "start --optimized".
# The build options must cover all tests: metrics, health and the file vault.
ARG KEYCLOAK_IMAGE
FROM ${KEYCLOAK_IMAGE}
COPY keycloak-scim.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --db=dev-file --health-enabled=true --metrics-enabled=true --vault=file \
    && mkdir /opt/keycloak/vault
ENV KC_VAULT_DIR=/opt/keycloak/vault
