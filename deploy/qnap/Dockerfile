FROM --platform=$BUILDPLATFORM node:22-bookworm AS web
WORKDIR /build/admin-web
COPY admin-web/package.json admin-web/pnpm-lock.yaml ./
RUN npm install -g pnpm@10 && pnpm install --frozen-lockfile
COPY admin-web/src src
COPY admin-web/index.html admin-web/tsconfig.json admin-web/vite.config.ts ./
RUN pnpm build
WORKDIR /build
COPY android/app/src/main/assets/remote remote
COPY android/app/src/main/assets/classical classical
COPY android/app/src/main/res/drawable-nodpi/listening_room.webp remote/room.webp
RUN node remote/build.js

FROM rust:1.95-bookworm AS rust
ARG LR_GIT_SHA=unknown
ENV LR_GIT_SHA=${LR_GIT_SHA}
WORKDIR /build
COPY server/Cargo.toml server/Cargo.lock server/build.rs ./
COPY server/src src
COPY server/data data
COPY android/app/build.gradle /android/app/build.gradle
COPY android/app/src/main/assets/classical/releases.json /android/app/src/main/assets/classical/releases.json
RUN cargo build --release --locked --bin listening-room

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates ffmpeg libsmbclient && rm -rf /var/lib/apt/lists/* && mkdir /data /music
COPY --from=rust /build/target/release/listening-room /usr/local/bin/listening-room
COPY --from=web /build/backend/admin_ui/dist /app/admin/dist
COPY --from=web /build/remote/index.html /build/remote/app.js /build/remote/room.webp /app/assets/
COPY --from=web /build/classical/portraits /app/assets/portraits
ENV LR_ALLOW_RESTORE=0 LR_WATCH_SOURCES=1 MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=131072 WEB_PLAYER_DATA_DIR=/data TIDAL_REMOTE_ASSETS=/app/assets LISTENING_ROOM_ADMIN_ASSETS=/app/admin WEB_PLAYER_CACHE_BYTES=268435456
EXPOSE 8880
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8880 && printf "GET /health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && grep -q "\"ok\":true" <&3'
ENTRYPOINT ["/usr/local/bin/listening-room"]
