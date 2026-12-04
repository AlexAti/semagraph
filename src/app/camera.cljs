(ns app.camera
  "Webcam access and the scan loop that feeds images to a channel decoder.")

(def max-scan-width
  "Images are downscaled to at most this width before decoding. Bigger means
  denser codes can be read, smaller means faster decodes."
  1280)

(defn supported? []
  (boolean (some-> js/navigator .-mediaDevices .-getUserMedia)))

(defn secure-context? []
  (boolean (.-isSecureContext js/window)))

(defn list-cameras
  "Promise of a vector of `{:id :label}` for the video inputs. Labels are only
  available after camera permission has been granted."
  []
  (-> (.enumerateDevices (.-mediaDevices js/navigator))
      (.then (fn [devices]
               (->> devices
                    (filter #(= "videoinput" (.-kind ^js %)))
                    (map-indexed (fn [i ^js d]
                                   {:id (.-deviceId d)
                                    :label (if (seq (.-label d))
                                             (.-label d)
                                             (str "Camera " (inc i)))}))
                    vec)))))

(defn open!
  "Opens a camera stream on the `video` element. Promise of the MediaStream."
  [^js video device-id]
  (-> (.getUserMedia (.-mediaDevices js/navigator)
                     (clj->js {:audio false
                               :video (cond-> {:width {:ideal 1920}
                                               :height {:ideal 1080}}
                                        (seq device-id) (assoc :deviceId {:exact device-id})
                                        (empty? device-id) (assoc :facingMode "environment"))}))
      (.then (fn [^js stream]
               (set! (.-srcObject video) stream)
               (set! (.-muted video) true)
               (.setAttribute video "playsinline" "")
               (-> (.play video) (.then (fn [] stream)))))))

(defn snapshot!
  "Downloads the camera's current picture, full size, as a PNG (to replay a
  failing decode offline)."
  [^js video]
  (let [c (js/document.createElement "canvas")]
    (set! (.-width c) (.-videoWidth video))
    (set! (.-height c) (.-videoHeight video))
    (.drawImage (.getContext c "2d") video 0 0)
    (doto (js/document.createElement "a")
      (aset "href" (.toDataURL c "image/png"))
      (aset "download" (str "semagraph-cam-" (js/Date.now) ".png"))
      (.click))))

(defn close! [^js stream]
  (when stream
    (doseq [^js t (.getTracks stream)] (.stop t))))

(defn camera-error-message [^js err]
  (case (.-name err)
    "NotAllowedError" "Camera permission was denied. Allow it in the browser's site settings and reload."
    "NotFoundError" "No camera found."
    "NotReadableError" "The camera is busy (used by another app?)."
    "OverconstrainedError" "The selected camera is not available."
    (str "Camera error: " (.-message err))))

;; ---------------------------------------------------------------------------
;; Scan loop

;; Safari does not always advance `currentTime` on a live camera stream
(defn new-picture?
  "Is there a new camera picture, given the `[current-time at]` of the last
  grab? A changed currentTime says so, else assume ~30 fps."
  [[time at] current-time now]
  (or (not= time current-time) (<= 33 (- now at))))

(defn grabber
  "Returns a function that copies the current picture of `source` (a <video>
  or a <canvas>) into an offscreen canvas, downscaled to `max-width`, and
  returns its ImageData, or nil if there is no *new* picture since the last
  call (so the same camera frame is never decoded twice).

  Options to fake a webcam when the source is a canvas (loopback mode):
  `filter` (CSS filter applied while copying), `fps` (capture rate),
  `latency-ms` (frames are delivered this late) and `blend?` (each capture is
  a 50/50 mix with the picture one animation frame earlier, like a camera
  exposure catching a code while it changes)."
  [get-source & {:keys [max-width filter fps latency-ms blend?]
                 :or {max-width max-scan-width latency-ms 0}}]
  (let [canvas (js/document.createElement "canvas")
        ctx (.getContext canvas "2d" #js {:willReadFrequently true})
        prev (when blend? (js/document.createElement "canvas"))
        prev-ctx (some-> prev (.getContext "2d"))
        remember! (fn [^js src]
                    (when (and prev src (pos? (.-width src)))
                      (when (or (not= (.-width src) (.-width prev))
                                (not= (.-height src) (.-height prev)))
                        (set! (.-width prev) (.-width src))
                        (set! (.-height prev) (.-height src)))
                      (.drawImage prev-ctx src 0 0)))
        last-video (atom [-1 0])
        last-capture (atom 0)
        queue (atom #queue [])
        capture! (fn [^js src]
                   (let [video? (= "VIDEO" (.-tagName src))
                         sw (if video? (.-videoWidth src) (.-width src))
                         sh (if video? (.-videoHeight src) (.-height src))]
                     (when (and (pos? sw) (pos? sh)
                                (or (not video?) (new-picture? @last-video (.-currentTime src) (js/performance.now))))
                       (when video? (reset! last-video [(.-currentTime src) (js/performance.now)]))
                       (let [scale (min 1 (/ max-width sw))
                             w (js/Math.round (* sw scale))
                             h (js/Math.round (* sh scale))]
                         (when (or (not= w (.-width canvas)) (not= h (.-height canvas)))
                           (set! (.-width canvas) w)
                           (set! (.-height canvas) h))
                         (when filter (set! (.-filter ctx) filter))
                         (if (and prev (pos? (.-width prev)))
                           (do (set! (.-globalAlpha ctx) 1)
                               (.drawImage ctx prev 0 0 w h)
                               (set! (.-globalAlpha ctx) 0.5)
                               (.drawImage ctx src 0 0 w h)
                               (set! (.-globalAlpha ctx) 1))
                           (.drawImage ctx src 0 0 w h))
                         (.getImageData ctx 0 0 w h)))))]
    (if-not (or fps (pos? latency-ms))
      (fn [] (some-> (get-source) capture!))
      ;; simulated camera: capture at `fps`, deliver `latency-ms` later
      (fn []
        (let [now (js/performance.now)
              src (get-source)]
          (when (and src (>= (- now @last-capture) (/ 1000 (or fps 60))))
            (when-let [img (capture! src)]
              (reset! last-capture now)
              (swap! queue conj [now img])))
          (remember! src)
          (loop [found nil]
            (let [[t img] (peek @queue)]
              (if (and t (<= t (- now latency-ms)))
                (do (swap! queue pop) (recur img))
                found))))))))

(defn idle-delay
  "ms to wait before the next scan, given how long no code has been seen:
  full speed during a transfer, ~4 scans/s when there is nothing to read."
  [quiet-ms]
  (if (< quiet-ms 3000) 0 250))

(defn start-scanning!
  "Runs `decode` on images from `grab` as fast as the decoder allows (one
  decode in flight at a time, at most once per animation frame) and calls
  `(on-result payloads decode-ms)`. Slows down while no code is in sight.
  Returns a stop function."
  [{:keys [grab decode on-result on-error]}]
  (let [running (atom true)
        last-hit (atom (js/performance.now))
        schedule (fn [f] (js/setTimeout #(js/requestAnimationFrame f)
                                        (idle-delay (- (js/performance.now) @last-hit))))]
    (letfn [(step []
              (when @running
                (if-let [img (try (grab) (catch :default e (on-error e) nil))]
                  (let [t0 (js/performance.now)]
                    (-> (decode img)
                        (.then (fn [payloads]
                                 (when (pos? (.-length payloads)) (reset! last-hit (js/performance.now)))
                                 (when @running
                                   (on-result payloads (- (js/performance.now) t0)))))
                        (.catch (fn [e] (when on-error (on-error e))))
                        (.finally (fn [] (schedule step)))))
                  (schedule step))))]
      (schedule step)
      (fn [] (reset! running false)))))
