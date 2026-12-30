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
COPY android/app/src/main/assets/classical/guide.json /android/app/src/main/assets/classical/guide.json
RUN cargo build --release --locked --bin listening-room
RUN awk -F"['\"]" '/^[[:space:]]*versionName[[:space:]]/ { print $2; exit }' \
      /android/app/build.gradle > builtin.version \
    && grep -Eq '^[0-9]+[.][0-9]+[.][0-9]+$' builtin.version

FROM rust:1.95-bookworm AS updater
WORKDIR /build
COPY deploy/qnap/updater/Cargo.toml deploy/qnap/updater/Cargo.lock ./
COPY deploy/qnap/updater/src src
RUN cargo build --release --locked --bin lr-qnap-updater

# Minimal audio-only FFmpeg/FFprobe (with libsoxr + OpenSSL HTTPS), avoiding ~450MB of
# Debian desktop/video/X11/Mesa/Vulkan/x264/x265 dependencies in the runtime image.
FROM debian:bookworm-slim AS ffmpeg
ARG FFMPEG_VERSION=7.1.1
RUN apt-get update && apt-get install -y --no-install-recommends \
      build-essential ca-certificates curl nasm yasm pkg-config xz-utils \
      libsoxr-dev libssl-dev zlib1g-dev \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /tmp/ffmpeg
RUN curl -fsSL "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz" -o ffmpeg.tar.xz \
    && tar -xf ffmpeg.tar.xz --strip-components=1 \
    && ./configure \
      --prefix=/opt/ffmpeg \
      --disable-everything \
      --disable-doc \
      --disable-debug \
      --disable-avdevice \
      --disable-swscale \
      --disable-postproc \
      --disable-ffplay \
      --disable-autodetect \
      --enable-static \
      --disable-shared \
      --enable-gpl \
      --enable-version3 \
      --enable-nonfree \
      --enable-openssl \
      --enable-libsoxr \
      --enable-zlib \
      --enable-network \
      --enable-ffmpeg \
      --enable-ffprobe \
      --enable-protocol=file,pipe,http,https,tcp,tls,crypto,data,cache \
      --enable-demuxer=flac,wav,aiff,mp3,mov,ogg,matroska,aac,dsf,iff,ape,wv,tta,tak,caf,asf,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,image2,mjpeg,png_pipe,jpeg_pipe,webp_pipe,bmp_pipe,hls,mpegts \
      --enable-muxer=flac,adts,mp4,ipod,wav,pcm_s16le,pcm_s24le,pcm_f32le,null,ogg,matroska,mp3 \
      --enable-parser=flac,aac,aac_latm,mpegaudio,opus,vorbis,tak,mjpeg,png,bmp,webp \
      --enable-decoder=flac,aac,aac_fixed,aac_latm,alac,mp3,mp3float,mp2,mp1,opus,vorbis,ape,wavpack,tta,tak,wmav1,wmav2,wmalossless,wmapro,ac3,eac3,dts,dsd_lsbf,dsd_msbf,dsd_lsbf_planar,dsd_msbf_planar,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_u8,pcm_f32le,pcm_f32be,pcm_f64le,pcm_f64be,pcm_s16le_planar,pcm_s24le_planar,pcm_s32le_planar,pcm_alaw,pcm_mulaw,mjpeg,png,bmp,webp \
      --enable-encoder=flac,aac,alac,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le \
      --enable-filter=aresample,volume,aformat,anull,anullsrc,anullsink,abuffer,abuffersink,atrim,asetpts,afifo,ebur128,astats,firequalizer,loudnorm,volumedetect,channelmap,channelsplit,pan,amerge,join,acopy,ashowinfo \
      --enable-bsf=aac_adtstoasc,extract_extradata \
    && make -j"$(nproc)" \
    && make install \
    && strip /opt/ffmpeg/bin/ffmpeg /opt/ffmpeg/bin/ffprobe \
    && rm -rf /tmp/ffmpeg

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
      ca-certificates libsoxr0 libsmbclient \
    && rm -rf /var/lib/apt/lists/* && mkdir /data /music
COPY --from=ffmpeg /opt/ffmpeg/bin/ffmpeg /opt/ffmpeg/bin/ffprobe /usr/local/bin/
COPY --from=rust /build/target/release/listening-room /usr/local/bin/listening-room
COPY --from=updater /build/target/release/lr-qnap-updater /usr/local/bin/lr-qnap-updater
COPY --from=rust /build/builtin.version /etc/listening-room/builtin.version
COPY deploy/qnap/update.pub /etc/listening-room/update.pub
COPY --from=web /build/backend/admin_ui/dist /app/admin/dist
COPY --from=web /build/remote/index.html /build/remote/app.js /build/remote/room.webp /app/assets/
COPY --from=web /build/classical/portraits /app/assets/portraits
ENV LR_ALLOW_RESTORE=0 LR_WATCH_SOURCES=1 MALLOC_ARENA_MAX=2 MALLOC_MMAP_THRESHOLD_=131072 WEB_PLAYER_DATA_DIR=/data TIDAL_REMOTE_ASSETS=/app/assets LISTENING_ROOM_ADMIN_ASSETS=/app/admin WEB_PLAYER_CACHE_BYTES=268435456
EXPOSE 8880
STOPSIGNAL SIGTERM
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8880 && printf "GET /health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && grep -q "\"ok\":true" <&3'
ENTRYPOINT ["/usr/local/bin/lr-qnap-updater"]
