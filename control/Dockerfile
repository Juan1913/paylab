# syntax=docker/dockerfile:1
# Contexto de build = RAIZ del repo:
#   docker build -f control/Dockerfile -t paylab-control:dev .
# Requiere panel/ (Vite+React, salida panel/dist). Sin panel: control/Dockerfile.nopanel.
#
# OpenTofu: descarga fijada por version y verificada con SHA256 (ARG). Los hashes por
# defecto salen de tofu_<version>_SHA256SUMS del release oficial (descargado por TLS).
# NO se verifica la firma cosign del release: si cambias TOFU_VERSION debes pasar sus
# TOFU_SHA256_AMD64/ARM64 (el build falla si no coinciden o estan vacios).
ARG GO_IMAGE=golang:1.24-alpine
ARG NODE_IMAGE=node:22-alpine
ARG TOOLS_IMAGE=alpine:3.20
ARG TOFU_VERSION=1.10.6
ARG TOFU_SHA256_AMD64=15b7bed76420b50da3e121769c43341df8cd57d751ca14e6dbe9c850124c6dac
ARG TOFU_SHA256_ARM64=a32f653d686a8cad9b9be82101eb5b5e834fbfa8d095842fa1820c5d27fad967

# ---- 1. Panel (React) ----
FROM ${NODE_IMAGE} AS panel
WORKDIR /panel
# Si panel/ no existe, este COPY falla: construye el panel primero o usa Dockerfile.nopanel.
COPY panel/ ./
RUN set -e; \
    if [ ! -f package.json ]; then echo "ERROR: panel/package.json no existe; el panel aun no esta listo (usa control/Dockerfile.nopanel para construir sin panel)" >&2; exit 1; fi; \
    npm ci --no-audit --no-fund || { echo "ERROR: 'npm ci' fallo en panel/ (falta package-lock.json o dependencias)" >&2; exit 1; }; \
    npm run build || { echo "ERROR: 'npm run build' fallo en panel/" >&2; exit 1; }; \
    test -f dist/index.html || { echo "ERROR: el build no genero panel/dist/index.html" >&2; exit 1; }

# ---- 2. Binario control ----
FROM ${GO_IMAGE} AS build
WORKDIR /src
COPY control/go.mod ./
COPY control/cmd ./cmd
COPY control/internal ./internal
# Sin dependencias externas (solo libreria estandar): no hay vendor/.
RUN CGO_ENABLED=0 GOOS=linux go build -trimpath -ldflags="-s -w" -o /out/app ./cmd/control \
 && mkdir -p /out/data

# ---- 3. OpenTofu verificado ----
FROM ${TOOLS_IMAGE} AS tofu
ARG TARGETARCH
ARG TOFU_VERSION
ARG TOFU_SHA256_AMD64
ARG TOFU_SHA256_ARM64
RUN apk add --no-cache curl unzip ca-certificates
WORKDIR /dl
RUN set -e; \
    arch="${TARGETARCH:-amd64}"; \
    case "$arch" in amd64) sha="$TOFU_SHA256_AMD64";; arm64) sha="$TOFU_SHA256_ARM64";; *) echo "arquitectura no soportada: $arch" >&2; exit 1;; esac; \
    test -n "$sha" || { echo "ERROR: falta TOFU_SHA256_* para $arch (ARG obligatorio)" >&2; exit 1; }; \
    f="tofu_${TOFU_VERSION}_linux_${arch}.zip"; \
    curl -fsSL -o "$f" "https://github.com/opentofu/opentofu/releases/download/v${TOFU_VERSION}/$f"; \
    echo "${sha}  $f" | sha256sum -c -; \
    unzip -q "$f" tofu -d /out; \
    chmod 0755 /out/tofu

# ---- 3b. Espejo local de providers ----
# En ejecucion `control` NO tiene salida a internet: `tofu init -plugin-dir` usa solo este espejo.
# Las versiones salen de infra/<nube>/versions.tf + .terraform.lock.hcl (se resuelven en el build, que si tiene red).
FROM tofu AS mirror
ARG TARGETARCH
COPY infra/aws/versions.tf infra/aws/.terraform.lock.hcl /w/aws/
COPY infra/azure/versions.tf infra/azure/.terraform.lock.hcl /w/azure/
RUN set -e; for p in aws azure; do (cd /w/$p && /out/tofu providers mirror -platform=linux_${TARGETARCH:-amd64} /providers); done

# ---- 4. Final ----
FROM gcr.io/distroless/static-debian12:nonroot
LABEL org.opencontainers.image.title="paylab-control"
COPY --from=build /out/app /app
COPY --from=tofu /out/tofu /usr/local/bin/tofu
COPY --from=panel /panel/dist /panel
COPY --from=mirror /providers /providers
COPY --from=build --chown=65532:65532 /out/data /data
USER 65532:65532
ENV PANEL_DIR=/panel DATA_DIR=/data HOME=/data TOFU_PLUGIN_DIR=/providers
EXPOSE 9300
# Sin shell: el binario implementa el subcomando "healthcheck".
HEALTHCHECK --interval=10s --timeout=4s --start-period=3s --retries=3 CMD ["/app", "healthcheck"]
ENTRYPOINT ["/app"]
