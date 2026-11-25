# Semagraph

A toy file-transfer tool that moves a file between two laptops **using only their
screens and cameras**. You drop a file in one browser, it is chopped into chunks
that are shown as QR codes, and the other laptop reads them with its webcam and
offers the reassembled file for download. Each side acknowledges chunks by
showing its own QR code back.

It is intentionally impractical: the point is to show that *any* channel
(light, sound, …) can carry data, not to be fast. Expect throughput in the
low KB/s at best.

> Status: **incomplete / not working end-to-end.** See [Known bugs](#known-bugs).

## How to develop

Requirements: Node/npm, a JDK (for shadow-cljs).

```sh
npm install            # react, react-dom, qrcode, @zxing/library
npx shadow-cljs watch app   # (currently uses a global shadow-cljs, see TODO)
```

Open http://localhost:8080 . Or from Emacs: `M-x cider-jack-in-cljs`.

Camera access (`getUserMedia`) only works in a **secure context**: `localhost`
or HTTPS. To test with two laptops, at least one of them must load the app over
HTTPS (e.g. the GitHub Pages deploy), or you need a local HTTPS dev server.

## How to release

```sh
shadow-cljs release app
```

Output goes to `docs/`, which GitHub Pages serves. **Caveat:** the `docs/`
currently in git is a *dev/watch* build (4 MB `main.js`, `cljs-runtime/`,
devtools client, source maps). See TODO.

---

## Architecture

### Files

| Path | Purpose |
|---|---|
| `src/app/main.cljs` | The whole app (~280 lines): UI, chunking, protocol, camera. |
| `public/index.html`, `public/main.css` | Static shell, copied into `docs/` by a build hook. |
| `shadow-cljs.edn` | Single `:app` browser build → `docs/`, dev server on :8080. |
| `docs/` | Build output, committed for GitHub Pages. |

### Stack

- **ClojureScript** compiled with **shadow-cljs**.
- **Reagent 1.1.1** (React 18) for UI, one global `r/atom` (`status`) for all state.
- **`qrcode`** (npm) renders QR codes onto a `<canvas>` in byte mode.
- **`@zxing/library`** `BrowserQRCodeReader` continuously decodes QR codes from the
  `<video id="preview">` webcam feed.

### Data flow

```
 SENDER                                         RECEIVER
 ──────                                         ────────
 drop file ─► parse-file                         start-listening (ZXing, webcam)
   plan slices of 999 bytes                           │
   chunk = [1-byte seq#][≤999 bytes]                  ▼
   show chunk #1 as QR  ───── screen → camera ──► receive-new-chunk
                                                   append payload, show ACK QR [seq#]
 receive-new-ack ◄──────── camera ← screen ──────────┘
   if ack == current seq# → advance-qr
   show next chunk …
 last chunk has seq# = 0 ──────────────────────► seq# 0 ⇒ build Blob,
                                                   show download link
```

### Protocol (as designed)

- **Stop-and-wait ARQ** with an 8-bit sequence number cycling 1..255 (`next-n`).
  Seq `0` is overloaded to mean "last chunk".
- Retransmission is implicit and free: both screens show their QR
  *continuously*, so a missed frame just gets read again on the next camera
  frame. That's a nice property of a visual channel and worth keeping.
- No header/metadata: filename, MIME type, total size and checksum are not
  transmitted.
- A laptop is in one of three modes (`:receive`, `:send`, `:file-available`). The
  same camera callback (`receive-new-qr`) dispatches on mode to handle either
  chunks or ACKs.

### State (`status` atom)

`:mode`, `:n` (current seq#, used by *both* roles with different meanings),
`:qrtext` (bytes currently shown as QR, also both roles),
`:uploadeable-content` (lazy seq of promises of remaining chunks),
`:downloaded-content`, `:download-link-href`, `:device`, `:log`.

---

## Known bugs

The app compiles without warnings, but the transfer cannot work end-to-end.
In rough order of severity (line numbers refer to `src/app/main.cljs`):

1. **Wrong bytes read from QR codes** (`receive-new-ack`, `receive-new-chunk`,
   L153, L163-165). ZXing's `result.rawBytes` holds the *raw QR codewords*
   (4-bit mode indicator + length field + data + padding), not the decoded
   payload. So `(first rawBytes)` is not the seq#, and the payload is shifted by
   4 bits. Use the `ResultMetadataType.BYTE_SEGMENTS` metadata
   (`(.get (.getResultMetadata res) zx/ResultMetadataType.BYTE_SEGMENTS)`)
   which gives the decoded byte arrays.
2. **ACK never advances the sender** (L156-158): `(when … advance-qr)` returns the
   function instead of calling it, so it should be `(advance-qr)`.
3. **Receiver crashes on every chunk** (L176): `(update :qrtext chunk-n)` calls
   a number as a function. It should be `assoc`.
4. **Receiver has no duplicate detection** (L161-180). The camera decodes the same
   QR many times per second, and every read is appended and bumps `:n`. It
   must only accept `chunk-n == expected` and ignore repeats.
5. **Downloaded file is garbage** (L165, L210): payloads are stored as
   ClojureScript seqs (`rest` of a typed array) and passed straight to `Blob`,
   which stringifies them. Keep them as `Uint8Array` (`.subarray 1`).
6. **ACK QR never renders correctly**: `qrzone` ignores its argument and always
   renders `(:qrtext @status)`. On the receiver that's `nil` at startup (qrcode
   throws), or a number (byte mode needs bytes or a string).
7. **Final ACK never shown / sender never finishes**: the receiver switches to
   `:file-available` on the last chunk, which hides the ACK zone. The sender's
   `:n` is never `0`, so it can't match an ACK for the "last chunk" marker anyway.
8. **Off-by-one in `-plan-slices`** (L105): when the file size is an exact
   multiple of 999 the last chunk is dropped (`>` should be `>=`). An empty file
   produces no chunks, and `(.then (first chunk-arrays) …)` throws.
9. **Single-chunk files** have seq `0` as the first chunk, so the `(= 1 chunk-n)`
   init branch never runs and `:downloaded-content` is never initialized.
10. **Filename/MIME lost**: receiver hard-codes `"out.txt"`/`text/plain` (the
    filename isn't even used; the link has `:download true`).
11. **Hot reload starts another camera reader** each time (`reload!` →
    `start-listening`) and never stops the previous one.
12. **Device selection race** (L190-193): `getVideoInputDevices` is async, but
    `decodeFromInputVideoDeviceContinuously` is called immediately with
    `(:device @status)` = `nil`. It works by accident (nil means default camera).
13. **Download link visibility hack** (L84-86): `{:style nil, nil "display:hidden;"}`.
    The `(comment)` forms evaluate to `nil`, and `display: hidden` isn't valid CSS
    anyway. The link is always visible.
14. **Performance killers in the UI**: `logzone` `pprint`s the *entire* state
    (including 1000-byte arrays and the seq of pending chunks) on every render.
    The log grows unbounded with one entry per camera decode.
15. `parse-file` reads the whole file with `.arrayBuffer` and then ignores the
    result. Slicing is done on the `Blob` instead.
16. "A file of size … is ready" message never shows the size.
17. Docstrings are placed *after* the arg vector in `dropzone`, `next-n` and
    `-plan-slices`, so they're no-op body expressions, not docstrings.
18. QR density: 1000 bytes at the default EC level M needs roughly QR version 28
    (129×129 modules). That's very hard for a laptop webcam reading another
    screen. Start much smaller (≈100-300 bytes) and adapt.

## ClojureScript / tooling notes (obsolete or suboptimal)

- **`reagent.dom/render`** is the legacy React root API. It's deprecated in React 18
  and removed in React 19. Upgrade to Reagent ≥ 1.2 and use
  `reagent.dom.client/create-root` + `render`. Alternatively, for a UI this
  small, consider dropping React entirely (e.g.
  [Replicant](https://github.com/cjohansen/replicant) or plain DOM). The QR
  canvas and video element are imperative anyway.
- **`qrzone` uses `js/document.getElementById`** inside a form-3 component; use a
  `:ref` callback instead. Hard-coded ids (`#qrcode`, `#preview`) make it
  impossible to have two instances.
- **`@zxing/library` browser classes are deprecated** ("Moving to
  `@zxing/browser`"), including `getVideoInputDevices` and
  `decodeFromInputVideoDeviceContinuously`. Options: `@zxing/browser`
  (`BrowserQRCodeReader.decodeFromVideoDevice`, returns controls with `.stop()`),
  the native `BarcodeDetector` API where available (Chrome/Edge/Android; not
  Firefox or desktop Safari), or a faster wasm decoder (e.g. `zxing-wasm`). The
  decoder speed is the throughput bottleneck.
- **shadow-cljs isn't a project dependency.** It runs from a global Homebrew
  install (warning on every build). Add `shadow-cljs` to `devDependencies` and
  use `npx shadow-cljs`. The current global version is old (Closure
  v20220803).
- **npm requires**: prefer string requires (`["qrcode" :as qr]`) for npm
  packages. `(. qr toCanvas …)` → `(qr/toCanvas …)` style interop is cleaner.
- **Mixed promise/lazy-seq plumbing** in `parse-file`/`advance-qr`: a lazy seq of
  promises stored in an atom. It's simpler to precompute a vector of
  `Uint8Array` chunks (`(.subarray buf s e)` of one `ArrayBuffer`) and index into
  it with the seq#. Promesa or core.async aren't needed at this size.
- **One flat atom shared by both roles** (`:n`, `:qrtext` mean different things
  for sender and receiver). Split into `:sender`/`:receiver` sub-maps, or a small
  explicit state machine, and keep the protocol pure (`state + event → state +
  effects`) so it can be unit-tested without cameras.
- **`main!` feature check** for `FileReader`/`FileList` is obsolete; every
  browser has them. Check for `navigator.mediaDevices.getUserMedia` instead.
- **Release/deploy**: `docs/` holds a committed dev build. Add a separate
  release config (or clean `docs/` before release) so `cljs-runtime/`,
  devtools and source maps aren't shipped. Consider a GitHub Action that runs
  `shadow-cljs release app` instead of committing build output.
- **`deps.edn` instead of npm?** It's not needed. shadow-cljs can read
  `deps.edn` (`:deps true`) for Clojure deps, but the JS libs still come from npm.
  Only worth it if more CLJ deps are added.
- Comments and log messages mix Spanish and English. Unify.

---

## TODO / roadmap

### 1. Make it work (minimum viable transfer)
- [ ] Tooling: shadow-cljs as dev dependency, Reagent ≥ 1.2 + `create-root`,
      clean release build into `docs/`.
- [ ] Fix bugs 1-13 above, mostly by rewriting the protocol:
  - [ ] Header per frame, e.g. `[version][type][seq u16][flags]` + payload.
  - [ ] Frame 0 = metadata: filename, MIME, total size, chunk size, chunk count,
        checksum (CRC32 or SHA-256 via `crypto.subtle`).
  - [ ] Explicit `FIN`/`last` flag instead of overloading seq 0. Receiver
        keeps showing the final ACK so the sender can finish.
  - [ ] Receiver accepts only the expected seq#, ignores duplicates, verifies
        the checksum at the end.
- [ ] Pure, unit-tested protocol namespace (`app.protocol`) separate from
      UI and camera (`app.channel.qr`).
- [ ] **Loopback/test mode**: one browser encodes to a canvas and decodes the
      same canvas (no camera), so the full pipeline can be tested on one machine
      and in CI. Real two-laptop testing still needs a human.

### 2. Performance
- [ ] Smaller default chunk size, EC level L, big centered full-screen QR.
- [ ] Live throughput meter (bytes/s, frames/s, % done, ETA).
- [ ] Adapt chunk size dynamically (grow while decodes succeed, shrink on stalls).
- [ ] Faster decoder (BarcodeDetector / wasm). Decode via `requestVideoFrameCallback`.
- [ ] Optional: sliding window or no-ACK broadcast with fountain codes (LT/Raptor,
      as in TXQR), where the receiver just watches an animated QR loop. This loses the
      charming bidirectional handshake, so maybe offer it as a mode.

### 3. UX / polish
- [ ] Minimal, clean UI: one screen, "Drop a file" ↔ "Waiting for a file…",
      big code, progress, download button with original filename.
- [ ] File picker button (mobile / no drag-and-drop), camera selector,
      mirror-free preview, handle permission denied.
- [ ] Hide debug state/log behind a toggle.
- [ ] Cross-browser check (Chrome, Firefox, Safari; iOS needs `playsinline`).

### 4. Alternative channels (the fun part)
Make the channel pluggable (`encode: bytes → render`, `decode: frame → bytes?`)
so the protocol is shared.
- [ ] **Sound**: FSK/OFDM audio modem through speaker → microphone (see
      [ggwave](https://github.com/ggerganov/ggwave), which has a JS/wasm build, or
      quiet-js). It could also be hybrid: data by screen, ACKs by chirps, which sounds
      great and frees the receiver's screen.
- [ ] **Sci-fi visuals**: a custom 2D code rendered as something "Hollywood". Some
      ideas: concentric rotating glyph rings (Arrival-style logograms), a colored
      hex/cell grid (multi-color codes like JAB Code carry ~3× more bits per cell),
      a "matrix rain" whose columns encode bits, or a pulsing radial waveform. They
      need a custom decoder (locate finder marks, sample cells, Reed-Solomon,
      which is doable on `<canvas>` with `getImageData`).
- [ ] **Screen brightness/colour flicker** (whole-screen light modulation), the
      slowest and most hypnotic option.
- [ ] Optional retro "terminal" sound effects / UI for each frame sent/received.
