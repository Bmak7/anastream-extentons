# 123Movies

AnaStream API-1 extension provider for **https://ww9.123moviesfree.net/home/** (`ext.movies123`).

Supports the site's current layout: home hero slider, Suggestions, Latest Movies, Latest TV-Series,
double-slash archive pagination (`/movies//2/`, `/tv-series//2/`), offset-paginated `/searching`
JSON search, movie and season details, related season discovery, episode selection, direct HLS
stream resolution, and WebVTT subtitle discovery with Arabic track normalization (`العربية`) and
prioritization when available.

Playback resolves the site's direct HLS manifest and subtitle index through `ExtensionHost` over
HTTPS using standard Android API 24+ cryptography (`HmacSHA256` PBKDF2 and `AES/GCM/NoPadding`),
without requiring a WebView or bundling third-party runtime classes.

```sh
./gradlew :providers:movies123:test
# Opt-in network checks, excluded from deterministic publishing CI:
./gradlew :providers:movies123:liveSmoke
./gradlew :providers:movies123:liveSmoke -Pmovies123.resolve=true
```
