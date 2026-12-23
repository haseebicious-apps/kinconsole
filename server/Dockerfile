# syntax=docker/dockerfile:1.7

FROM --platform=$BUILDPLATFORM golang:1.24-alpine AS builder
WORKDIR /src

ARG TARGETOS=linux
ARG TARGETARCH=arm64

COPY go.mod go.sum ./
RUN go mod download

COPY . .
RUN CGO_ENABLED=0 GOOS=${TARGETOS} GOARCH=${TARGETARCH} \
    go build -trimpath -ldflags="-s -w" -o /out/kinconsole-broker ./cmd/broker

FROM gcr.io/distroless/static-debian12:nonroot
WORKDIR /app
COPY --from=builder /out/kinconsole-broker /app/kinconsole-broker

VOLUME ["/data"]
EXPOSE 8080

ENV KINCONSOLE_LISTEN=":8080"
ENV KINCONSOLE_DATA_FILE="/data/state.json"

ENTRYPOINT ["/app/kinconsole-broker"]
