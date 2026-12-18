# syntax=docker/dockerfile:1
# Uso: docker build --build-arg CMD=acquirer   -t paylab-acquirer .
#      docker build --build-arg CMD=merchantsim -t paylab-merchantsim .
ARG GO_IMAGE=golang:1.26-alpine
FROM ${GO_IMAGE} AS build
ARG CMD
WORKDIR /src
COPY go.mod go.sum ./
COPY vendor ./vendor
COPY cmd ./cmd
COPY internal ./internal
RUN test -n "$CMD" && CGO_ENABLED=0 GOOS=linux go build -mod=vendor -trimpath -ldflags="-s -w" -o /out/app ./cmd/${CMD}

FROM gcr.io/distroless/static-debian12:nonroot
ARG CMD
ARG PORT=9100
LABEL org.opencontainers.image.title="paylab-${CMD}"
COPY --from=build /out/app /app
USER 65532:65532
EXPOSE ${PORT}
# Sin shell: el binario implementa el subcomando "healthcheck".
HEALTHCHECK --interval=10s --timeout=4s --start-period=3s --retries=3 CMD ["/app", "healthcheck"]
ENTRYPOINT ["/app"]
