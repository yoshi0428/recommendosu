FROM node:26-alpine AS build

WORKDIR /app

COPY package*.json ./

RUN npm ci

COPY . .

RUN npm run build

# Only the built static files are served, so Node and node_modules stay in the
# build stage. (compose.local.yml runs the Vite dev server from that stage.)
# compose.production.yml mounts the server config, nginx/nginx.frontend.conf.
FROM nginx:1.28-alpine

RUN mkdir -p /var/cache/nginx /var/run \
    && chown -R nginx:nginx /var/cache/nginx /var/log/nginx /etc/nginx/conf.d /var/run \
    && sed -i \
        -e '/^\s*user\s\+/d' \
        -e 's|/run/nginx.pid|/tmp/nginx.pid|g' \
        -e 's|/var/run/nginx.pid|/tmp/nginx.pid|g' \
        /etc/nginx/nginx.conf

COPY --from=build /app/dist /usr/share/nginx/html

USER nginx
EXPOSE 4173
