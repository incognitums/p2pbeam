FROM node:22-bookworm-slim

ENV NODE_ENV=production \
    HOME=/data \
    P2PBEAM_STATE_DIR=/data/.p2pbeam \
    P2PBEAM_SHARE_DIR=/share \
    P2PBEAM_CONSOLE_HOST=0.0.0.0 \
    P2PBEAM_CONSOLE_PORT=18889 \
    P2PBEAM_FILESHARE_PORT=18894 \
    P2PBEAM_ACCESS_MODE=upload \
    P2PBEAM_AUTO_START=1 \
    P2PBEAM_FILES_ONLY=1 \
    P2PBEAM_PRINT_PAIRING=1

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates gosu tini \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund \
    && npm cache clean --force

COPY cli.js console-server.js console-client.js ./
COPY lib ./lib
COPY ui ./ui
COPY deploy/docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

RUN chmod +x /usr/local/bin/docker-entrypoint.sh \
    && mkdir -p /data /share \
    && chown -R node:node /app /data /share

VOLUME ["/data", "/share"]

EXPOSE 18889 18894

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:' + (process.env.P2PBEAM_CONSOLE_PORT || 18889) + '/healthz').then((r) => { if (!r.ok) process.exit(1); }).catch(() => process.exit(1))"

USER node
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/docker-entrypoint.sh"]
CMD ["node", "cli.js", "console"]
