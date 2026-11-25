(ns app.channel.qr
  "QR code channel: draws frames as a grid of QR codes and decodes any number
  of QR codes from an image.

  A *channel* is a map `{:name :draw! :decode}`:
    (draw! canvas frames) - frames is a vector of Uint8Array or nil (blank tile)
    (decode image-data)   - Promise of a JS array of Uint8Array payloads
  so other channels (sound, sci-fi glyphs...) can be swapped in later."
  (:require ["qrcode" :as qrcode]
            ["zxing-wasm/reader" :as zxing]))

;; ---------------------------------------------------------------------------
;; Encoding

(def quiet-zone
  "Modules of white margin around each code (the spec asks for 4, 2 works
  fine for screen-to-camera and leaves more room for the code itself)."
  3)

(defonce ^:private matrix-cache (js/WeakMap.))

(defn matrix
  "QR module matrix for the bytes: `{:size n :data Uint8Array(n*n)}`
  (1 = dark). Byte mode, error correction level L (the channel is clean,
  losses are whole frames and the protocol deals with them).
  Cached per frame object: the carousel shows the same frames many times."
  [^js bytes]
  (or (.get matrix-cache bytes)
      (let [m (.-modules (qrcode/create #js [#js {:data bytes :mode "byte"}]
                                        #js {:errorCorrectionLevel "L"}))
            result {:size (.-size m) :data (.-data m)}]
        (.set matrix-cache bytes result)
        result)))

(defn grid
  "Best grid for `k` square tiles in a `w`×`h` area:
  `{:cols :rows :tile}` maximizing the tile size."
  [k w h]
  (->> (range 1 (inc (max 1 k)))
       (map (fn [cols]
              (let [rows (js/Math.ceil (/ (max 1 k) cols))]
                {:cols cols :rows rows
                 :tile (js/Math.floor (min (/ w cols) (/ h rows)))})))
       (apply max-key :tile)))

(defn tile-rects
  "Pixel rects `[x y size]` for each of `k` tiles, centered in `w`×`h`."
  [k w h]
  (let [{:keys [cols rows tile]} (grid k w h)
        x0 (js/Math.floor (/ (- w (* cols tile)) 2))
        y0 (js/Math.floor (/ (- h (* rows tile)) 2))]
    (vec (for [i (range k)]
           [(+ x0 (* tile (mod i cols)))
            (+ y0 (* tile (quot i cols)))
            tile]))))

(defn module-layout
  "Where to draw a code of `n` modules inside a tile of `size` px: integer
  module size (crisp edges) and the offset that centers it."
  [n size]
  (let [mod-px (max 1 (js/Math.floor (/ size (+ n (* 2 quiet-zone)))))
        offset (js/Math.floor (/ (- size (* n mod-px)) 2))]
    {:mod-px mod-px :offset offset}))

(defn draw-matrix!
  "Draws a module matrix into tile `[x y size]` using `fill-rect!`
  `(fn [x y w h])`. Runs of dark modules are merged into one rect per row."
  [fill-rect! {:keys [size data]} [x y tile]]
  (let [{:keys [mod-px offset]} (module-layout size tile)]
    (dotimes [r size]
      (loop [c 0, run-start nil]
        (let [dark? (and (< c size) (= 1 (aget data (+ (* r size) c))))]
          (cond
            (and dark? (nil? run-start)) (recur (inc c) c)
            dark? (recur (inc c) run-start)
            :else (do (when run-start
                        (fill-rect! (+ x offset (* run-start mod-px))
                                    (+ y offset (* r mod-px))
                                    (* (- c run-start) mod-px)
                                    mod-px))
                      (when (< c size) (recur (inc c) nil)))))))))

(defn draw!
  "Draws `frames` as a grid of QR codes filling the canvas. Only the tiles
  whose frame changed since the last call are repainted."
  [^js canvas frames]
  (let [ctx (.getContext canvas "2d")
        w (.-width canvas)
        h (.-height canvas)
        k (count frames)
        prev (.-__semagraph canvas)
        full? (or (nil? prev) (not= [w h k] (:layout prev)))
        fill! #(.fillRect ctx %1 %2 %3 %4)]
    (when full?
      (set! (.-fillStyle ctx) "#fff")
      (.fillRect ctx 0 0 w h))
    (doseq [[i frame rect] (map vector (range) frames (tile-rects k w h))
            :when (or full? (not (identical? frame (get (:frames prev) i))))
            :let [[x y size] rect]]
      (set! (.-fillStyle ctx) "#fff")
      (.fillRect ctx x y size size)
      (when frame
        (set! (.-fillStyle ctx) "#000")
        (draw-matrix! fill! (matrix frame) rect)))
    (set! (.-__semagraph canvas) {:layout [w h k] :frames frames})))

;; ---------------------------------------------------------------------------
;; Decoding

(defn init!
  "Configures where the zxing wasm binary comes from. By default zxing-wasm
  fetches it from a CDN; we self-host it next to index.html instead.
  Pass `{:wasm-binary ArrayBuffer}` in Node."
  [{:keys [wasm-url wasm-binary]}]
  (zxing/prepareZXingModule
   #js {:overrides (if wasm-binary
                     #js {:wasmBinary wasm-binary}
                     #js {:locateFile (fn [path prefix]
                                        (if (.endsWith path ".wasm")
                                          (or wasm-url path)
                                          (str prefix path)))})
        :fireImmediately true}))

(def reader-options
  #js {:formats #js ["QRCode"]
       :maxNumberOfSymbols 16
       :tryHarder true
       :tryRotate true
       :tryInvert false
       :tryDownscale true
       :textMode "Plain"})

(defn decode
  "Promise of a JS array with the payload bytes of every QR code found in
  `image-data` (an ImageData or anything with width/height/data)."
  [image-data]
  (-> (zxing/readBarcodes image-data reader-options)
      (.then (fn [results]
               (->> results
                    (filter #(.-isValid ^js %))
                    (map #(.-bytes ^js %))
                    (into-array))))))

(def channel
  {:name "QR"
   :draw! draw!
   :decode decode})
