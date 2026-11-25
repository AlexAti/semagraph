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
"filming" the other's canvas. **`?loopback=hard`** blurs, shrinks and washes out
that copy, to roughly mimic a webcam pointed at a screen.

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

*Selective-repeat ARQ over a channel that repeats itself for free.* Each screen
keeps showing its codes until they're replaced. So a missed camera frame just
gets read again, and no retransmission timers are needed.

```
common header  [ver u8][type u8][tid u16][seq u32]
META  (seq 0)  JSON {n name, t mime, s size, h sha256}
DATA  (seq≥1)  [offset u32][base-delta u8] payload
ACK            [next u32][bitmap u32]
```

- `tid` is a random transfer id. A new one resets the receiver.
- ACK `next` is the lowest seq the receiver hasn't seen, and the bitmap
  covers the next 32 seqs. The sender never runs more than 32 seqs ahead of
  its lowest unacked frame.
- Data is placed by byte **offset**, and completion means the received ranges
  cover the whole file. That lets the sender **re-split** big unacked frames into
  smaller ones when the link stalls. `base-delta` tells the receiver which old
  seqs to stop waiting for.
- **Adaptation:** a ladder of levels from 1 code × 48 B to 9 codes × 768 B. A
  streak of quick acks climbs a level. 3.5 s without progress drops one level
  and re-splits. Every stall at a level doubles the streak needed to try that
  level again (backoff).

Everything in `app.protocol` is pure (time is passed in), so the tests run whole
transfers over simulated lossy, duplicating and reordering channels.

### Measured

Loopback in headless Chrome on a laptop. These are upper bounds, because a real webcam is
worse than `?loopback=hard`:

| mode | file | time |
|---|---|---|
| `?loopback` (pixel-perfect copy) | 20 KB | ~0.8 s (≈25 KB/s, 9 codes × 768 B) |
| `?loopback=hard` (640 px, blurred) | 60 KB | ~13 s (≈4.5 KB/s, settles at 4–6 codes × 384 B) |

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
      `ladder`, `stall-ms` and `fast-ack-ms` in `app.protocol` from what you see.

### 2. Performance ✅ (first pass)
- [x] Several QR codes per screen + sliding window (selective repeat)
- [x] Adaptive tile count and chunk size with backoff
- [x] Live throughput, ETA, scans/s and decode time (debug panel)
- [x] Fast wasm decoder
- [ ] Decode in a Web Worker (keeps the UI smooth on slow machines)
- [ ] `requestVideoFrameCallback` instead of `requestAnimationFrame`, so the same
      camera frame is never decoded twice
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
