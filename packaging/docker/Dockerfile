# scalino on Debian, with the clang it links through: ghcr.io/lolgab/scalino.
#
# The build context is a directory holding the release's scalino_<version>_<arch>.deb files
# (.github/workflows/docker.yml downloads them). The .deb is mounted, not copied, so it is not
# a layer of the image.
#
#   docker buildx build --platform linux/amd64,linux/arm64 -f packaging/docker/Dockerfile <dir with the .deb files>
FROM debian:stable-slim
ARG TARGETARCH
# curl, tar and xz: `scalino sysroot build` downloads with them, for --native-target-triple
# (a static musl binary is what goes into a `FROM scratch` image).
RUN --mount=type=bind,target=/pkgs \
    apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl xz-utils /pkgs/scalino_*_${TARGETARCH}.deb \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /work
CMD ["scalino", "--help"]
