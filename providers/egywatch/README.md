# EgyWatch

AnaStream API-1 provider, ported from the Cloudstream source supplied by the repository owner.
It installs and updates from the catalog without changing the app or its built-in sources.

Supported: Arabic home sections and slider, search, movies, series, anime, live channels,
collections and actor filmographies; ordered seasons/episodes, collection pagination, API-host
failover, per-video HTTP headers, host-config parser endpoints, plain HTML sources and bounded
iframe traversal. Episode targets contain stable season/episode IDs, so saved progress survives
provider restarts and temporary playback URLs are resolved again when needed.

The API currently accepts the literal `API_KEY_PLACEHOLDER` route suffix present in the supplied
source. It is retained as a compatibility route parameter, with no private API key recovered or
embedded. Both supplied API domains are tried automatically. Firebase installation/remote-config
discovery is inactive because the supplied Firebase key/app ID were placeholders; update the
provider's endpoints and increment `versionCode` if the service changes both domains.

DRM-flagged videos and license-server entries are excluded. This provider does not implement DRM
handling or execute host JavaScript. Embedded hosts requiring additional site-specific extractors,
browser verification, login, or unsupported formats may not resolve. A failed server does not
discard streams found on other servers. Only use services and media you are authorized to access.

Runtime dependencies are supplied by Android (`org.json`) and AnaStream (Kotlin/coroutines).
The provider package contains only its own classes; it does not package Cloudstream, its extractors,
the AnaStream SDK, or duplicate runtimes. No app SDK change is required.

```sh
./gradlew :providers:egywatch:test
# Opt-in network checks, separate from deterministic CI fixture tests:
./gradlew :providers:egywatch:liveSmoke
./gradlew :providers:egywatch:liveSmoke -Pegywatch.resolve=true
```

The last command resolves streams and verifies that media is reachable using the supplied
playback headers. Live checks depend on third-party services and are deliberately outside CI.
