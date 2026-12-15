# syntax=docker/dockerfile:1
# Contexto de build = RAIZ del repo:
#   docker build -f control/Dockerfile -t paylab-control:dev .
# Requiere panel/ (Vite+React, salida panel/dist). Sin panel: control/Dockerfile.nopanel.
#
ARG GO_IMAGE=golang:1.24-alpine
ARG NODE_IMAGE=node:22-alpine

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

# ---- 4. Final ----
FROM gcr.io/distroless/static-debian12:nonroot
LABEL org.opencontainers.image.title="paylab-control"
COPY --from=build /out/app /app
COPY --from=panel /panel/dist /panel
COPY --from=build --chown=65532:65532 /out/data /data
USER 65532:65532
ENV PANEL_DIR=/panel DATA_DIR=/data HOME=/data
EXPOSE 9300
# Sin shell: el binario implementa el subcomando "healthcheck".
HEALTHCHECK --interval=10s --timeout=4s --start-period=3s --retries=3 CMD ["/app", "healthcheck"]
ENTRYPOINT ["/app"]
