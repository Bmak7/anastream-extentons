# AnaStream Extensions

Independent Android providers for AnaStream. Built-in sources remain in the app. Adding, updating,
or deleting a provider here changes the app's source list through its subscribed catalog, without
publishing another APK. Requires an AnaStream build with extension API **1**.

Repository URL (Settings → Extensions):

```text
https://raw.githubusercontent.com/Bmak7/anastream-extentons/main/repository.json
```

AnaStream checks at startup and about every six hours when connected. Android can defer background
work to save battery. **Refresh now** checks immediately. Installed providers work offline; failed
downloads keep the previous working version. Disabling automatic updates also pauses automatic
additions/removals. Disabling one provider keeps it disabled across catalog refreshes.

Included providers: **Open Media** (Blender open movies), [**EgyWatch**](providers/egywatch)
(Arabic movies, series, anime and live channels), [**Five Tv**](providers/fivetv)
(Asian drama, movies and anime), and [**123Movies**](providers/movies123)
(global movies and series with Arabic subtitle prioritization). Provider-specific behavior and limitations are
documented beside each source.

## Add or update a provider

1. Copy `providers/open-media` into `providers/your-provider` and remove its `build` directory.
2. Give it a unique ID starting with `ext.`, a public no-argument `ExtensionProvider` entry class,
   and a `DetailedMediaSource` whose `id` exactly matches the manifest. Use a separate Kotlin package.
3. Implement browsing, search, details, seasons/episodes and video links. Return raw URLs or opaque
   targets; the app attaches the provider ID. Stream URLs must be directly playable. For a movie,
   return a single season with one episode so the existing details screen can play it.
4. Edit `manifest.json`: name, description, categories, language, entry class and positive integer
   `versionCode`. **Increase `versionCode` whenever provider code changes.** IDs should never change.
5. Run `./gradlew check`. Push to `main`; Actions checks the frozen SDK ABI, tests providers, compiles DEX packages, publishes
   immutable release downloads, then regenerates `repository.json`. Every provider folder with a
   `manifest.json` is discovered automatically. No app source registration is necessary.

To remove a provider, delete its folder and push. The next successful catalog refresh removes it
from subscribed apps. A malformed or unreachable catalog never clears working installations.
Do not edit `repository.json` by hand; it is generated after downloads are available.

`sdk/` is the frozen API-1 source snapshot used by the app, including the shared source contracts
and models. Providers use it with **compileOnly**. Never package SDK, Kotlin, coroutines, Android,
or host classes inside the provider. Add compile-only dependencies for APIs already supplied by
the host; additional dependencies must be deliberately bundled into the provider JAR. Initially,
the guaranteed host API consists of this SDK and Kotlin standard library 1.9.24. Host networking:

```kotlin
val response = host.request("https://example.org/catalog", "GET", emptyMap(), null)
check(response.statusCode == 200)
val text = response.body
```

The host provides text HTTP responses up to 8 MiB. For live websites, parse their documented API
or HTML and map results to SDK models. Existing local sources can be ported into a provider by
removing app DI/platform dependencies and using `ExtensionHost` for HTTP. Cloudstream `.cs3`
packages use a different ABI and cannot be installed directly.

## Build packages locally

Use JDK 17 and an Android SDK with platform 35 and build tools 35.0.0:

```sh
./gradlew check
python3 scripts/build_catalog.py --sdk-root /path/to/Android/Sdk \
  --download-base https://github.com/Bmak7/anastream-extentons/releases/download/YOUR_TAG
```

`dist/` contains the SDK JAR, Android DEX provider packages and the generated catalog. Publish all
provider JARs at their declared HTTPS URLs **before** publishing the catalog. The SHA-256 in the
catalog is checked before loading and on every app startup. Replacing bytes under an existing
version is rejected. Future breaking SDK changes require a new API version and compatible app.

## Trust and distribution

Only subscribe to repositories you trust: native providers execute with the app's permissions.
HTTPS and checksums protect transport/integrity; they do not sandbox provider code or replace
trust in the repository owner. This extension mechanism is intended for AnaStream's direct APK
distribution. Review store rules before distributing an app that downloads executable code.

Original code and the SDK snapshot: **GPL-3.0-only** (see `LICENSE`). Corresponding provider source
is included in each release's source archive. Retain attribution when porting providers. The
example links to Blender Foundation open films under CC BY 3.0; media rights remain with their
owners: [Sintel](https://durian.blender.org/) and [Big Buck Bunny](https://peach.blender.org/).
Only add providers for content and services you are authorized to access.
