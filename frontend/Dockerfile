# 在 Node 构建阶段编译 Vue 与 TypeScript 应用。
FROM node:24-alpine AS build
WORKDIR /app
RUN corepack enable
# 复制源码前按锁文件安装完全一致的依赖，以提高构建层缓存命中率。
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile
COPY . .
RUN pnpm build

# 使用 Nginx 提供静态资源；最终镜像不包含 Node 运行时。
FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=30s --timeout=3s CMD wget -qO- http://127.0.0.1/healthz || exit 1
