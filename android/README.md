# Live Notes for Android (companion app)

Records audio in the room, accepts shared links, and shows the notes from the computer that runs
Live Notes. It talks only to the companion server of Live Notes, over Tailscale
(contract: [`../docs/companion-api.md`](../docs/companion-api.md)).

- **Record:** "Aufnahme starten" runs a microphone foreground service (ongoing notification
  with running time and "Beenden", partial wake lock). It records OGG/Opus, mono, 32 kbps, written
  straight into the upload queue, so a killed process still leaves a readable file that is sent
  on the next start.
- **Share:** "Live Notes" in the share sheet for `text/plain`. The first http(s) URL in the
  text becomes `url`, the subject becomes `title`.
- **Queue:** every item is stored first (`files/queue/<id>/item.json` + `audio.ogg`), then sent
  by WorkManager (network constraint, exponential backoff) and polled via `GET /v1/items/{id}`.
  Network errors, timeouts and 5xx are retried, as is 404 on `/v1/items` (it triggers a new
  upload). 400/413 and `error` stop the item until "Erneut senden" or "Verwerfen". The audio is
  deleted only after `done`.
- **Notes:** read-only list with search, Markdown view with images (`/v1/file`, bearer header).
  The last list and every opened note are cached for offline reading.
- **Pairing:** `livenotes://pair?url=…&token=…` (QR code in Live Notes), or the manual entry. The
  token is encrypted with an Android Keystore key.

## Build and test

```sh
export JAVA_HOME=…            # JDK 17+ (built with 21)
export ANDROID_HOME=…         # SDK with platforms;android-35 and build-tools;35.0.0
./gradlew assembleDebug lint testDebugUnitTest
```

The unit tests cover deep links, URL extraction, Markdown preparation and queue transitions, plus
an end-to-end run of the real HTTP client and queue against a MockWebServer (`EndToEndTest`).

## Try it against the mock server

```sh
python3 tools/mock_server.py --token test-token           # 127.0.0.1:8790, seeds two notes
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -a android.intent.action.VIEW \
  -d 'livenotes://pair?url=http%3A%2F%2F10.0.2.2%3A8790&token=test-token'
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT https://x.com/a/status/1 \
  -n works.karma.livenotes.companion/.share.ShareActivity
```

Only debug builds allow plain HTTP (`src/debug`); release builds need HTTPS (`tailscale serve`).
`POST /admin/forget?id=…` and `POST /admin/fail?id=…` on the mock server simulate a server that
lost an item or failed to process it. Screenshots from the emulator are in
[`docs/screenshots`](docs/screenshots).
