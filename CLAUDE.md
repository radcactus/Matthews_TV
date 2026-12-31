# Matthews TV

Native Android TV app (Kotlin, Compose for TV, built-in libVLC) for the owner's Stremio account, on 2 Google TVs and 1 Fire TV.

Read `HANDOFF.md` first: features, code map, the owner's preferences, build/signing, and known limitations.

Essentials:
- Push to `main` builds a signed APK on GitHub Actions; the TVs install it from
  github.com/radcactus/Matthews_TV/releases/latest/download/matthews-tv.apk via the Downloader app.
- Signing key lives only in Actions secrets `SIGNING_KEY` / `SIGNING_PASSWORD`. Never commit a keystore or password (public repo).
- No Android SDK in the cloud workspace: syntax-check with standalone `kotlinc`, real compile happens in CI (`gh run view --log-failed`).
- Explain changes to the owner in plain language; he tests on the TVs and reports with photos.
