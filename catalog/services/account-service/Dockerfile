# syntax=docker/dockerfile:1.7
ARG GO_VERSION=1.25
FROM golang:${GO_VERSION}-alpine AS build
WORKDIR /src
RUN apk add --no-cache ca-certificates
COPY go.mod go.sum* ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY cmd/accountd ./cmd/accountd
COPY internal ./internal
RUN --mount=type=cache,target=/root/.cache/go-build CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/accountd ./cmd/accountd
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/accountd /accountd
EXPOSE 8080
USER nonroot:nonroot
ENTRYPOINT ["/accountd"]
