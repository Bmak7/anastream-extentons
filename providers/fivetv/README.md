# Five Tv

AnaStream API-1 provider for **https://5tv.rest/**. In the source picker it is named
**Five Tv (Extension)** to distinguish it from the existing built-in Five Tv source.
Both sources can remain installed; this provider needs no app SDK change.

Supports the site's current layout: home slider and sections, movies, series, anime categories,
latest episodes, Arabic/English search, archive/search pagination, details, season panels and
ordered episodes. Each home section opens its own listing, preserving category/filter query
parameters. Public playback uses the site's `ftv_71_access_url` request to obtain a fresh temporary
player URL before opening 71Stream/Ultra4Vid. The complete site-issued URL is used unchanged.
71Stream's Inertia player props, video/source markup, bounded iframe traversal and standard
dictionary-packed player strings are supported without executing JavaScript.

Only public playback entries are considered. VIP, locked and DRM-marked servers are excluded.
No login credentials, paid-server tokens or private API keys are included. Playback hosts may
require browser verification or reject automated requests with HTTP 403. The provider preserves
host errors for AnaStream's normal verification/error flow; it cannot guarantee access to every
external host. TLS certificate checks remain enabled. Only use media you are authorized to access.

Dependencies are compile-only: AnaStream supplies the SDK, Jsoup 1.18.1, Kotlin and coroutines.
The Android package contains only this provider's code.

```sh
./gradlew :providers:fivetv:test
# Opt-in network checks, excluded from deterministic publishing CI:
./gradlew :providers:fivetv:liveSmoke
./gradlew :providers:fivetv:liveSmoke -Pfivetv.resolve=true
```

The default live check verifies browsing, paginated search, details, seasons and episodes.
The optional resolution check additionally resolves fresh public movie/episode streams and
verifies media access using their playback headers. It can fail when a host requires browser
verification or the service is unavailable. Version 2 fixes the missing public access request
and 71Stream player-props parsing from version 1.
