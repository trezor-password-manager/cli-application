# The web page and its downloads

One image: nginx serving `site/` and the downloads built from this source. It speaks plain HTTP on
port 80; put it behind the HTTPS proxy.

```sh
docker build -f deploy/Dockerfile -t tpm2-web --build-arg VERSION=1.0.0 .
docker run -d --name tpm2-web --restart unless-stopped -p 127.0.0.1:8080:80 tpm2-web
```

`/health` answers `ok` for the proxy's checks.

What the build makes (`deploy/package.sh`, in the image's first stage):

| File | What |
|---|---|
| `tpm2-windows-x64.zip`, `tpm2-macos-arm64.tar.gz`, `tpm2-macos-x64.tar.gz`, `tpm2-linux-x64.tar.gz` | tpm2 and the GUI with a Java runtime of their own (Eclipse Temurin 25, trimmed with jlink): unpack and run |
| `tpm2.jar`, `tpm2-gui.jar` | the same for any platform with Java 25 |
| `tpm2-browser-extension.zip` | the browser extension |
| `SHA256SUMS` | their checksums |

and `downloads.html` from `site/downloads.html` (the table goes where `<!-- downloads -->` is).
The GUI is built where the branch has it (`gui/`); without it the bundles hold tpm2 alone.

The build downloads Gradle's dependencies and the Temurin JDKs (about 1 GB the first time; kept in
BuildKit's cache for the next). The Windows and macOS files aren't signed: the downloads page says
how to start them anyway.
