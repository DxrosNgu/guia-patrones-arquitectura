# syntax=docker/dockerfile:1
FROM node:22.23.4-alpine AS build
WORKDIR /src
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM nginx:1.31.7-alpine
# Valores LOCALES por defecto; compose los cambia en dev y prod (la imagen es la misma).
ENV GATEWAY_URL=http://gateway:8080 \
    OIDC_AUTHORITY=http://localhost:8180/realms/mercado \
    OIDC_ORIGIN=http://localhost:8180 \
    OIDC_CLIENT_ID=web \
    GRAFANA_URL=http://localhost:3001
# /etc/nginx/templates/*.template → /etc/nginx/conf.d/* con las variables ya reemplazadas.
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /src/dist /usr/share/nginx/html
HEALTHCHECK --interval=5s --timeout=3s --retries=20 CMD wget -qO- http://localhost/ > /dev/null || exit 1
