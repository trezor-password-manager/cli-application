# The web page and its downloads

One image: nginx serving `site/` and the downloads built from this source. It speaks plain HTTP on
port 80; put it behind the HTTPS proxy.

```sh
docker build -f deploy/Dockerfile -t tpm2-web --build-arg VERSION=1.0.0 .
docker run -d --name tpm2-web --restart unless-stopped -p 127.0.0.1:8080:80 tpm2-web
```

`/health` answers `ok` for the proxy's checks.

## Built by GitLab CI, run by Komodo

`.gitlab-ci.yml` builds the image and pushes it to GitLab's registry, `docker-registry.timeless.cz/timeless/tpm2/web`: on each
push to `gui` (as `latest` and the commit), for a tag `v1.2.3` (as `1.2.3` and `latest`), and on
`main` when started by hand.

1. **Runner**: in GitLab, the project › Settings › CI/CD › Runners › *New project runner*, tag
   `docker`; copy its token. Deploy `deploy/gitlab-runner/compose.yaml` as a Komodo stack with
   `GITLAB_URL=https://gitlab.timeless.cz` and `RUNNER_TOKEN=<the token>`. Its first start
   registers it.
2. **Registry login**: none to set up: the job logs in to GitLab's registry with its own token.
   (Another registry: CI/CD variables `REGISTRY`, `REGISTRY_USER`, `REGISTRY_PASSWORD`, `IMAGE`.)
3. **Web page**: deploy `deploy/compose.yaml` as a Komodo stack on the host the HTTPS proxy
   forwards to (`PORT`, default 8080); log that host's Docker in to the registry once (a deploy token with `read_registry`: Settings › Repository › Deploy tokens). Komodo can
   redeploy it when `latest` changes.

What the build makes (`deploy/package.sh`, in the image's first stage):

| File | What |
|---|---|
| `tpm2-windows-x64.zip`, `tpm2-macos-arm64.tar.gz`, `tpm2-macos-x64.tar.gz`, `tpm2-linux-x64.tar.gz` | tpm2 and the GUI with a Java runtime of their own (Eclipse Temurin 25, trimmed with jlink): unpack and run |
| `tpm2.jar`, `tpm2-gui.jar` | the same for any platform with Java 25 |
| `tpm2-firefox-<v>.xpi`, `firefox-updates.json` | the Firefox extension signed by Mozilla, if `deploy/signed/` has it: a click installs it, and Firefox updates it from here |
| `tpm2-firefox-extension.zip`, `tpm2-chrome-extension.zip` | the extension unsigned, its manifest made for each (Chrome's is the one for its store) |
| `SHA256SUMS` | their checksums |

and `downloads.html` and `extension.html` from `site/` (the tables go where `<!-- downloads -->` and
`<!-- extension -->` are). The icons: `browser/icons/make-icons.py`.
The GUI is built where the branch has it (`gui/`); without it the bundles hold tpm2 alone.

The build downloads Gradle's dependencies and the Temurin JDKs (about 1 GB the first time; kept in
BuildKit's cache for the next). The Windows and macOS files aren't signed: the downloads page says
how to start them anyway.

## The browser extension, installable

Browsers install an extension from a web page only if it's signed (Firefox) or from their store
(Chrome, Edge).

- **Firefox**: once per release, bump `version` in `browser/extension/manifest.json`, then
  `AMO_JWT_ISSUER=… AMO_JWT_SECRET=… deploy/sign-firefox.sh` (API keys: addons.mozilla.org ›
  Developer Hub › Manage API Keys; a free account). Mozilla signs it unlisted: it isn't shown on
  addons.mozilla.org, it's installed from the extension page. Commit `deploy/signed/*.xpi` and build
  the image: the page offers the newest, and Firefox checks `downloads/firefox-updates.json` for
  updates.
- **Chrome** (Brave too) and **Edge**: upload `tpm2-chrome-extension.zip` to the Chrome Web Store
  (a developer account, a one-time fee) and Edge Add-ons (free). Once they're published, build with
  `--build-arg CHROME_STORE=<its page> --build-arg EDGE_STORE=<its page>`: the page links them. Their
  IDs are what `tpm2 browser install --chrome-id` needs.
