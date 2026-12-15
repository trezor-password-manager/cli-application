# syntax=docker/dockerfile:1
#
# The web page with its downloads, served by nginx (plain HTTP: it runs behind an HTTPS proxy).
#
#   docker build -f deploy/Dockerfile -t tpm2-web --build-arg VERSION=1.0.0 .
#   docker run -d -p 8080:80 tpm2-web
#
# The build stage builds the JARs and packs them for each platform with a Java runtime of its own
# (deploy/package.sh), so nobody needs Java installed; the page lists what was built.

FROM eclipse-temurin:25-jdk AS build
RUN apt-get update && apt-get install -y --no-install-recommends zip unzip curl jq && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
ARG VERSION=dev
# The extension's store pages, once it's in them (the page links them).
ARG CHROME_STORE=
ARG EDGE_STORE=
# Gradle's and the runtimes' downloads are kept between builds.
RUN --mount=type=cache,target=/root/.gradle --mount=type=cache,target=/cache \
    VERSION="$VERSION" CHROME_STORE="$CHROME_STORE" EDGE_STORE="$EDGE_STORE" CACHE=/cache deploy/package.sh /out

FROM nginx:1.29-alpine
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY site/ /usr/share/nginx/html/
COPY --from=build /out/ /usr/share/nginx/html/
