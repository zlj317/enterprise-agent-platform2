# 构建上下文必须是仓库根目录，以便只读复制共享语言包与已验证的业务页面。
FROM node:24-alpine AS build
WORKDIR /app
RUN corepack enable
# 先安装微服务前端依赖，源码变化不会使依赖层缓存失效。
COPY microservices-vue/package.json microservices-vue/pnpm-lock.yaml microservices-vue/pnpm-workspace.yaml ./microservices-vue/
RUN pnpm --dir ./microservices-vue install --frozen-lockfile
# 业务页面源码只读复用；微服务专属外壳、拓扑页与配置位于独立目录。
COPY microservices-vue/ ./microservices-vue/
COPY enterprise-vue/src ./enterprise-vue/src
COPY shared ./shared
RUN pnpm --dir ./microservices-vue build

# 最终镜像仅包含静态资源与 Nginx，不携带 Node 或源码。
FROM nginx:1.27-alpine
COPY microservices-vue/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/microservices-vue/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO- http://127.0.0.1/healthz || exit 1
