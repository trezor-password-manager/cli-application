#!/usr/bin/env bash
# Has Mozilla sign the Firefox extension (unlisted: not shown on addons.mozilla.org, installed
# from tpm2's downloads page), into deploy/signed/tpm2-<version>.xpi; commit that file, then
# build the image: the page offers it, and Firefox updates from it.
#
#   deploy/sign-firefox.sh        (asks for the keys; or give AMO_JWT_ISSUER and AMO_JWT_SECRET)
#
# The keys: addons.mozilla.org › Developer Hub › Manage API Keys. Each signing needs a new version
# in browser/extension/manifest.json. Runs web-ext in a Node container (Docker).
set -euo pipefail
# The keys: from the environment, or asked for (the secret isn't shown as it's typed).
if [ -z "${AMO_JWT_ISSUER:-}" ] || [ -z "${AMO_JWT_SECRET:-}" ]; then
  if [ ! -t 0 ]; then
    echo "Set AMO_JWT_ISSUER and AMO_JWT_SECRET: addons.mozilla.org › Developer Hub › Manage API Keys" >&2
    exit 1
  fi
  echo "Mozilla's API keys: https://addons.mozilla.org/developers/addon/api/key/ (sign in, Generate new credentials)"
  [ -n "${AMO_JWT_ISSUER:-}" ] || read -rp "JWT issuer (user:…): " AMO_JWT_ISSUER
  [ -n "${AMO_JWT_SECRET:-}" ] || { read -rsp "JWT secret: " AMO_JWT_SECRET; echo; }
fi
# Handed to the container by name, so they don't show on its command line.
export WEB_EXT_API_KEY="$AMO_JWT_ISSUER" WEB_EXT_API_SECRET="$AMO_JWT_SECRET"
cd "$(dirname "$0")/.."
update="https://$(tr -d '[:space:]' < site/CNAME)/downloads/firefox-updates.json"
mkdir -p deploy/signed
docker run --rm \
  -e WEB_EXT_API_KEY -e WEB_EXT_API_SECRET -e UPDATE="$update" -e OWNER="$(id -u):$(id -g)" \
  -v "$PWD/browser:/browser:ro" -v "$PWD/deploy/signed:/out" \
  node:22-alpine sh -euc '
    apk add --no-cache jq >/dev/null
    cp -r /browser/extension /work && rm -f /work/README.md
    jq --arg update "$UPDATE" -f /browser/firefox.jq /browser/extension/manifest.json > /work/manifest.json
    cd /tmp && npx --yes web-ext@8 sign --channel=unlisted --source-dir /work --artifacts-dir /tmp/signed
    # As tpm2-<version>.xpi (web-ext names it after its ID), owned by you (not by root).
    version=$(jq -r .version /work/manifest.json)
    cp /tmp/signed/*.xpi "/out/tpm2-$version.xpi"
    chown "$OWNER" "/out/tpm2-$version.xpi"
  '
ls -la deploy/signed
