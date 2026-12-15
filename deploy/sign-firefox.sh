#!/usr/bin/env bash
# Has Mozilla sign the Firefox extension (unlisted: not shown on addons.mozilla.org, installed
# from tpm2's downloads page), into deploy/signed/tpm2-<version>.xpi; commit that file, then
# build the image: the page offers it, and Firefox updates from it.
#
#   AMO_JWT_ISSUER=user:… AMO_JWT_SECRET=… deploy/sign-firefox.sh
#
# The keys: addons.mozilla.org › Developer Hub › Manage API Keys. Each signing needs a new version
# in browser/extension/manifest.json. Runs web-ext in a Node container (Docker).
set -euo pipefail
: "${AMO_JWT_ISSUER:?the AMO API key (JWT issuer)}" "${AMO_JWT_SECRET:?the AMO API secret}"
cd "$(dirname "$0")/.."
update="https://$(tr -d '[:space:]' < site/CNAME)/downloads/firefox-updates.json"
mkdir -p deploy/signed
docker run --rm \
  -e WEB_EXT_API_KEY="$AMO_JWT_ISSUER" -e WEB_EXT_API_SECRET="$AMO_JWT_SECRET" -e UPDATE="$update" \
  -v "$PWD/browser:/browser:ro" -v "$PWD/deploy/signed:/out" \
  node:22-alpine sh -euc '
    apk add --no-cache jq >/dev/null
    cp -r /browser/extension /work && rm -f /work/README.md
    jq --arg update "$UPDATE" -f /browser/firefox.jq /browser/extension/manifest.json > /work/manifest.json
    cd /tmp && npx --yes web-ext@8 sign --channel=unlisted --source-dir /work --artifacts-dir /out
  '
ls -la deploy/signed
