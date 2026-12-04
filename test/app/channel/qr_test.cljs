(ns app.channel.qr-test
  "Encodes frames as QR grids into a raw RGBA image and decodes them back
  with the real zxing-wasm decoder, so no browser or camera is needed."
  (:require [cljs.test :refer [deftest is testing async use-fixtures]]
            ["fs" :as fs]
            ["path" :as path]
            [app.channel.qr :as qr]
            [app.protocol :as p]))

(use-fixtures :once
  {:before #(qr/init! {:wasm-binary (fs/readFileSync
                                     (path/resolve "node_modules/zxing-wasm/dist/reader/zxing_reader.wasm"))})})

(defn render-image
  "Draws frames like `qr/draw!` does, into a plain RGBA ImageData-like object.
  `blur` (0..1) mixes each pixel with its neighbours to mimic a soft camera image."
  [frames w h & {:keys [blur] :or {blur 0}}]
  (let [gray (js/Uint8Array. (* w h))
        _ (.fill gray 255)
        fill! (fn [x y rw rh]
                (doseq [yy (range y (+ y rh))]
                  (.fill gray 0 (+ (* yy w) x) (+ (* yy w) x rw))))]
    (doseq [[f rect] (map vector frames (qr/tile-rects (count frames) w h)) :when f]
      (qr/draw-matrix! fill! (qr/matrix f) rect))
    (let [src (if (pos? blur)
                (let [out (js/Uint8Array. (* w h))]
                  (dotimes [y h]
                    (dotimes [x w]
                      (let [i (+ (* y w) x)
                            nb (fn [dx dy] (aget gray (+ (* (max 0 (min (dec h) (+ y dy))) w)
                                                         (max 0 (min (dec w) (+ x dx))))))]
                        (aset out i (+ (* (- 1 blur) (aget gray i))
                                       (* (/ blur 4) (+ (nb 1 0) (nb -1 0) (nb 0 1) (nb 0 -1))))))))
                  out)
                gray)
          rgba (js/Uint8ClampedArray. (* 4 w h))]
      (dotimes [i (* w h)]
        (let [v (aget src i)]
          (aset rgba (* 4 i) v) (aset rgba (+ 1 (* 4 i)) v)
          (aset rgba (+ 2 (* 4 i)) v) (aset rgba (+ 3 (* 4 i)) 255)))
      #js {:width w :height h :data rgba})))

(defn- frame-bytes [n seed]
  (p/encode-data 1 seed seed 0 (js/Uint8Array.from (clj->js (map #(mod (* % seed) 256) (range n))))))

(defn- same-set? [expected actual]
  (= (set (map #(vec (js/Array.from %)) expected))
     (set (map #(vec (js/Array.from %)) actual))))

(deftest layout
  (is (= {:cols 1 :rows 1 :tile 720} (qr/grid 1 1280 720)))
  (is (= {:cols 2 :rows 1 :tile 640} (qr/grid 2 1280 720)))
  (is (= 4 (count (qr/tile-rects 4 1280 720))))
  (is (= 9 (:cols (qr/grid 9 9000 10)))))

(deftest decode-several-codes-per-image
  (async done
    (let [cases [[1 256] [2 256] [4 256] [6 384] [9 512]]]
      (-> (reduce
           (fn [chain [k n]]
             (.then chain
                    (fn []
                      (let [frames (mapv #(frame-bytes n (inc %)) (range k))
                            img (render-image frames 1280 720 :blur 0.5)
                            t0 (js/Date.now)]
                        (-> (qr/decode img)
                            (.then (fn [found]
                                     (println (str "  " k " tiles × " n " B: "
                                                   (.-length found) " decoded in "
                                                   (- (js/Date.now) t0) " ms"))
                                     (is (same-set? frames found)
                                         (str k " tiles of " n " bytes")))))))))
           (js/Promise.resolve)
           cases)
          (.catch #(is false (str %)))
          (.finally done)))))

(deftest blank-image-decodes-nothing
  (async done
    (-> (qr/decode (render-image [] 320 240))
        (.then #(is (zero? (.-length %))))
        (.catch #(is false (str %)))
        (.finally done))))

(defn- mirror [^js img]
  (let [w (.-width img), h (.-height img), d (.-data img), out (js/Uint8ClampedArray. (.-length d))]
    (dotimes [y h] (dotimes [x w] (dotimes [c 4] (aset out (+ c (* 4 (+ (* y w) x))) (aget d (+ c (* 4 (+ (* y w) (- w 1 x)))))))))
    #js {:width w :height h :data out}))

(deftest mirrored-camera-picture-decodes
  (async done
    (let [frames [(p/encode-ack 7 3 #{5 9})]]
      (-> (qr/decode (mirror (render-image frames 320 240)))
          (.then #(is (same-set? frames %) "zxing reads mirrored codes by itself"))
          (.catch #(is false (str %)))
          (.finally done)))))
