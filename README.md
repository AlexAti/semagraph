# Semagraph

A toy file-transfer tool that moves a file between two laptops **using only their
screens and cameras**. Drop a file in one browser. It is chopped into chunks
shown as a grid of QR codes, and the other laptop reads them with its webcam and
offers the reassembled file for download. The receiver answers by showing an
acknowledgement QR code back, which the sender reads with *its* webcam.

It is intentionally impractical: the point is to show that *any* channel
(light, sound, …) can carry data, not to be fast.

Live: GitHub Pages serves `docs/`.

## Using it

1. Open the page on both laptops and allow camera access. The camera only works
   on **HTTPS or localhost**, so use the GitHub Pages URL (or a tunnel) on at
   least the second laptop.
2. Put the laptops face to face, so each webcam sees the other screen.
3. Drop a file (or click *Send a file*) on one of them. The other one starts
   receiving by itself, verifies the SHA-256 and downloads the file with its
   original name.

The sender adapts the number of codes and their size to what the link can
carry (*auto*), or you can pick a level by hand with − / +.
Press **d** for the debug panel.

No second laptop? Open **`?loopback`**: two nodes side by side, each one
"filming" the other's canvas. **`?loopback=cam`** fakes a webcam (30 fps,
150 ms latency, 960 px, soft, exposures that blend consecutive screens) and
**`?loopback=hard`** a worse one (640 px, blurrier). Add `&level=N&hold=MS` to
pin the sender instead of letting it adapt (handy for benchmarks).

## How to develop

Requirements: Node/npm and a JDK ≥ 21 (for shadow-cljs).

```sh
npm install
npm run dev        # shadow-cljs watch app + test, http://localhost:8080
npm test           # unit tests in Node (protocol + QR encode/decode)
npm run release    # optimized build into docs/ (+ index.html, css, wasm)
```

From Emacs: `M-x cider-jack-in-cljs`, pick shadow and the `:app` build.

Commit the `docs/` produced by `npm run release` to deploy.

---

## Architecture

```
src/app/
  protocol.cljs     PURE: frames, sender & receiver state machines, adaptation
  channel/qr.cljs   draws frames as a grid of QR codes, decodes all codes in an image
  camera.cljs       getUserMedia, camera list, scan loop (one decode in flight)
  node.cljs         one end of the link: role + protocol state + side effects
  ui.cljs           Reagent components
  main.cljs         wiring: camera mode vs loopback mode, ticks, hot reload
test/app/           protocol simulation tests, QR round-trip tests (Node)
public/             index.html + main.css, copied to docs/ on release
docs/               release build served by GitHub Pages
```

**Stack:** ClojureScript + shadow-cljs 3, Reagent 2 on React 19
(`reagent.dom.client`), [`qrcode`](https://github.com/soldair/node-qrcode) for
the module matrix (the canvas drawing is ours), and
[`zxing-wasm`](https://github.com/Sec-ant/zxing-wasm) for decoding. It reads
several codes per image and returns the decoded payload bytes. Its wasm is
self-hosted next to `index.html` instead of loaded from a CDN.

### Data flow

```
 SENDER                                          RECEIVER
 drop file → SHA-256 → new-sender                scan loop (camera → ImageData → zxing)
 tiles = [META, DATA 1, DATA 2, …]                   │
 draw K QR codes ─────── screen → camera ──────► receiver-frame (place bytes by offset)
                                                 draw ACK QR [next, bitmap]
 sender-ack ◄────────── camera ← screen ─────────────┘
 free acked tiles, fill with new chunks           covered == size → assemble,
 adapt level (codes × chunk size)                 verify SHA-256, download
```

### Protocol (`app.protocol`)

*Selective-repeat ARQ with a carousel.* The sender's tiles rotate: each frame
stays on screen for `hold` ms, then the tile moves on **without waiting for an
ack**, so throughput is bounded by how fast the camera reads codes, not by the
round trip between the laptops. The receiver keeps showing one ACK listing
everything it has seen; frames whose ack is overdue (1.5 × measured RTT) come
back on screen.

```
common header  [ver u8][type u8][tid u16][seq u32]
META  (seq 0)  JSON {n name, t mime, s size, h sha256}
DATA  (seq≥1)  [offset u32][base-delta u8] payload
ACK            [next u32] bitmap (0..31 bytes, trailing zeros trimmed)
```

- `tid` is a random transfer id. A new one resets the receiver.
- ACK `next` is the lowest seq the receiver hasn't seen, and the bitmap
  covers the next 248 seqs. In-flight frames are capped by that window and by
  what one round trip can use.
- Data is placed by byte **offset**, and completion means the received ranges
  cover the whole file. That lets the sender **re-split** big unacked frames into
  smaller ones when the link stalls. `base-delta` tells the receiver which old
  seqs to stop waiting for.
- **Adaptation**, two knobs:
  - *density*: a ladder of levels from 1 code × 48 B to 9 codes × 768 B. A
    screenful of frames read on their first showing probes one level up; a
    probe that gets no ack within about one round trip reverts. A failed
    level becomes a **ceiling** for it and everything denser, with exponential
    backoff. A few round trips without progress drop a level and re-split.
  - *hold*: perturb and observe on goodput (bytes acked per second), once a
    second, between 60 and 1500 ms.

Everything in `app.protocol` is pure (time is passed in), so the tests run whole
transfers over simulated lossy, duplicating and reordering channels.

### Measured

100 KB, loopback in headless Chrome on a laptop. A real webcam will differ, so
treat these as relative numbers:

| mode | original stop-and-wait | now | best fixed setting |
|---|---|---|---|
| `?loopback` (pixel-perfect) | 1.9 s | 1.3 s | |
| `?loopback=cam` | 11.5 s | ~5.3 s | 2.4 s (9 × 768 B, 100 ms) |
| `?loopback=hard` | 40.5 s | ~10.2 s | 7.3 s (4 × 384 B, 60 ms) |

The gap to the best fixed setting is the price of not knowing the link in
advance: climbing one level at a time and probing the level above. Doubling
jumps (TCP slow start) gave ~4.0 s / ~13.3 s, better on good links but worse on
poor ones, so the sender climbs one level at a time.

Decoding a 1280×720 image with 9 codes takes about 10 ms in zxing-wasm. The bottleneck
will be the camera (focus, exposure, motion blur, frame rate), not the decoder.

---

## Status of the bugs found in the original code

All 18 issues found in the 2022 code are fixed by the rewrite:

| Original bug | Fixed by |
|---|---|
| Read ZXing `rawBytes` (undecoded codewords) as payload | zxing-wasm `.bytes` (decoded payload) |
| ACK returned `advance-qr` instead of calling it | new sender state machine |
| `(update :qrtext chunk-n)` crashed the receiver | rewrite |
| No duplicate detection, every camera frame appended | seq tracking + offset placement |
| Downloaded file was stringified CLJS seqs | Uint8Array end to end |
| ACK QR rendered `nil`/a number | ACK frame encoder |
| Final ACK hidden, sender never finished | receiver keeps showing its ACK until *Done* |
| Last chunk lost when size was a multiple of 999; empty file crashed | offset/coverage, tested with 0, 1, n×chunk, … |
| Single-chunk files never initialized | same |
| Filename/MIME lost | META frame + SHA-256 check |
| Each hot reload started another camera reader | unmount on `:before-load` stops loops and streams |
| Device selection race | camera picker; device list read after permission |
| `display:hidden` download link hack | proper UI states |
| `pprint` of the whole state on every render, unbounded log | debug panel on demand, 50-line log |
| Whole file read then ignored | single `arrayBuffer`, subarray chunks |
| "A file of size … is ready" without the size | progress, speed, ETA |
| Misplaced docstrings | rewrite |
| 1000-byte dense QR codes | adaptive levels starting at 1 × 256 B |

## Tooling notes

Done in this revival:
- shadow-cljs is a project devDependency (it used to be a global Homebrew install).
  `package-lock.json` is committed.
- Reagent 1.1/`reagent.dom/render` (legacy, removed in React 19) → Reagent 2 +
  `create-root`.
- Deprecated `@zxing/library` browser API → `zxing-wasm`.
- String requires for npm packages. Callback refs instead of `getElementById`.
  No hard-coded ids, so two nodes can live in one page.
- Dev output goes to `target/`, and only `npm run release` writes `docs/`.
- `deps.edn` isn't needed: shadow-cljs manages the one Clojure dep, and JS deps come
  from npm.

Remaining notes:
- Git warns that LF will be replaced by CRLF because `core.autocrlf=true`
  is set globally. On macOS you probably want `git config core.autocrlf input`.

## Roadmap

### 1. Make it work ✅
- [x] Tooling modernized, clean release build
- [x] Framed protocol with metadata, checksum, transfer id
- [x] Pure, unit-tested protocol namespace; channel and camera separated
- [x] Loopback mode for testing without cameras (also verified in Firefox)
- [ ] **Real two-laptop test**, which needs humans and two webcams. Tune the
      `ladder` and `hold-ms` in `app.protocol` from what you see.

### 2. Performance ✅ (first pass)
- [x] Several QR codes per screen + sliding window (selective repeat)
- [x] Carousel: rotate codes without waiting for acks (2× in `cam` mode)
- [x] Adaptive density (probes + ceiling) and hold time (goodput)
- [x] Webcam simulation (`?loopback=cam|hard`) and fixed-setting benchmarks
- [x] QR matrices cached, only changed tiles repainted
- [x] Live throughput, ETA, scans/s and decode time (debug panel)
- [x] Fast wasm decoder
- [ ] Decode in a Web Worker (keeps the UI smooth on slow machines)
- [x] Never decode the same camera frame twice
- [ ] Receiver reports camera pixels per module in its ACK, so the sender
      knows its density ceiling without probing
- [ ] Scan only the region where codes were last found
- [ ] Optional no-ACK broadcast mode with fountain codes (LT/Raptor, like
      TXQR). Loses the charming handshake, but needs only one camera.

### 3. UX ✅
- [x] One full-viewport screen: idle → sending / receiving → done
- [x] Drag & drop and file picker; camera picker remembered in localStorage
- [x] Permission / no camera / insecure context messages; `playsinline`
- [x] Download with original name, auto-download, checksum badge
- [x] Debug panel behind `d`
- [ ] Safari / iOS not tested yet

### 4. Alternative channels (the fun part)
A channel is a map `{:name :draw! :decode}` (see `app.channel.qr`), so the
protocol, adaptation and UI are shared. Ideas:
- **Sound:** FSK/OFDM modem through speaker → microphone (see
  [ggwave](https://github.com/ggerganov/ggwave), which has a wasm build). Could be hybrid:
  data by screen, ACKs by chirps.
- **Sci-fi visuals:** a custom 2D code that looks "Hollywood". Some ideas: rotating
  glyph rings, a coloured hex grid (multi-colour codes carry ~3× more bits per cell),
  matrix rain whose columns encode bits. These need a custom detector/sampler
  plus Reed-Solomon.
- **Whole-screen brightness/colour flicker:** the slowest and most hypnotic option.
