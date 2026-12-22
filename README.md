# WearTube

A standalone YouTube client for Wear OS. Runs entirely on the watch — no phone
app, no companion, no bridge.

Built for Galaxy Watch Ultra / Ultra 2, and sized to work on any round or square
Wear OS display.

## Features

- **Your real feed** — sign in with a TV-style device code (you type a short code
  on your phone; the watch never sees your password) and Home shows your actual
  YouTube recommendations and subscriptions. Signed out, it builds a feed from
  channels you follow locally.
- **Search** with the watch keyboard or voice, plus suggestions
- **Channels** — browse uploads, subscribe/unsubscribe (syncs to your account)
- **Playlists** — your account's playlists, plus Play All queueing
- **Player** — quality picker (144p–480p), speed control, ±10s, tap-to-seek,
  rotating bezel for volume, audio-only mode
- **Background audio** — keeps playing when you leave the app, with a chip on the
  watch face and full system media controls
- **Mini player** — persistent play/pause pill on every screen
- **Comments**, autoplay-next, Watch Later, history and resume positions

## Install

Wear OS doesn't have a sideload UI, so install over adb:

```bash
adb connect <watch-ip>:<port>
adb install WearTube.apk
```

Enable **Settings → Developer options → Wireless debugging** on the watch first
and read the IP/port from that screen. The port changes whenever the watch
sleeps.

## Building

```bash
gradle assembleRelease
```

Requires the Android command-line tools with `platforms;android-37.1`. A signing
keystore is generated automatically on first release build and is never
committed — back it up if you intend to publish updates.

## How it works

WearTube talks to YouTube's InnerTube endpoints directly and plays streams with
Media3/ExoPlayer. Two details do most of the heavy lifting:

- **A client that needs no PO token.** YouTube cuts off stream URLs from most
  player clients after about 1MB unless the request carries an attestation token
  that only official apps and browsers can produce. The app uses a client that
  is not subject to this. YouTube changes these rules often, so this is the first
  thing to check if playback starts failing with 403s.
- **Stable stream URIs.** ExoPlayer is given an internal URI for each track, so
  an expired URL can be replaced underneath it. URLs are otherwise reused,
  because requesting new ones repeatedly gets a network rate limited.

## Notes

This is an unofficial client and is not affiliated with, endorsed by, or
supported by YouTube or Google. It is provided for personal use.

## License

MIT — see [LICENSE](LICENSE).
