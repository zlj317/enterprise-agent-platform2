#!/bin/sh
set -eu
# 使用容器内凭据建立临时别名，并创建 RAG 文档桶；别名不会写入镜像或宿主配置。
mc alias set railway "http://${MINIO_HOST:-minio}:9000" \
  "${MINIO_ROOT_USER:?MINIO_ROOT_USER is required}" \
  "${MINIO_ROOT_PASSWORD:?MINIO_ROOT_PASSWORD is required}"
mc mb --ignore-existing "railway/${RAG_BUCKET:-rag-documents}"
# 文档默认私有，Java 服务只在授权后生成短期预签名 URL。
mc anonymous set none "railway/${RAG_BUCKET:-rag-documents}"
