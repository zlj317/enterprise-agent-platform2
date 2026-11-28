# MinIO 官方容器仓库已停止公开分发；本镜像从固定官方源码 release 构建，避免使用无人维护的第三方镜像。
FROM golang:1.25-alpine AS build
# git 用于拉取固定 tag，ca-certificates 保证构建期 HTTPS 校验可用。
RUN apk add --no-cache git ca-certificates
WORKDIR /build
# 服务端与客户端均固定版本，便于复现构建和审计。
ARG MINIO_VERSION=RELEASE.2025-09-07T16-13-09Z
ARG MC_VERSION=RELEASE.2025-08-13T08-35-41Z
RUN git clone --depth 1 --branch "${MINIO_VERSION}" https://github.com/minio/minio.git /build/minio \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/minio /build/minio
RUN git clone --depth 1 --branch "${MC_VERSION}" https://github.com/minio/mc.git /build/mc \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/mc /build/mc

# 运行镜像只包含两个静态二进制、证书和桶初始化脚本。
FROM alpine:3.22
RUN apk add --no-cache ca-certificates wget \
    && adduser -D -u 10001 minio \
    && mkdir -p /data \
    && chown -R minio:minio /data
COPY --from=build /out/minio /usr/local/bin/minio
COPY --from=build /out/mc /usr/local/bin/mc
COPY deploy/microservices/minio/init-bucket.sh /usr/local/bin/init-bucket.sh
RUN chmod 755 /usr/local/bin/init-bucket.sh
USER minio
EXPOSE 9000 9001
HEALTHCHECK --interval=20s --timeout=5s --start-period=30s --retries=8 CMD wget -qO- http://127.0.0.1:9000/minio/health/live || exit 1
# API 与控制台使用不同端口；数据目录由 Compose 命名卷持久化。
ENTRYPOINT ["minio"]
CMD ["server", "/data", "--address", ":9000", "--console-address", ":9001"]
