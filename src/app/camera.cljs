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

(defn grabber
  "Returns a function that copies the current picture of `source` (a <video>
  or a <canvas>) into an offscreen canvas, downscaled to `max-width`, and
  returns its ImageData (or nil if the source has no picture yet).
  `filter` is a CSS filter applied while copying (used to fake a bad camera)."
  [get-source & {:keys [max-width filter] :or {max-width max-scan-width}}]
  (let [canvas (js/document.createElement "canvas")
        ctx (.getContext canvas "2d" #js {:willReadFrequently true})]
    (fn []
      (when-let [^js src (get-source)]
        (let [video? (= "VIDEO" (.-tagName src))
              sw (if video? (.-videoWidth src) (.-width src))
              sh (if video? (.-videoHeight src) (.-height src))]
          (when (and (pos? sw) (pos? sh))
            (let [scale (min 1 (/ max-width sw))
                  w (js/Math.round (* sw scale))
                  h (js/Math.round (* sh scale))]
              (when (or (not= w (.-width canvas)) (not= h (.-height canvas)))
                (set! (.-width canvas) w)
                (set! (.-height canvas) h))
              (when filter (set! (.-filter ctx) filter))
              (.drawImage ctx src 0 0 w h)
              (.getImageData ctx 0 0 w h))))))))

(defn start-scanning!
  "Runs `decode` on images from `grab` as fast as the decoder allows (one
  decode in flight at a time, at most once per animation frame) and calls
  `(on-result payloads decode-ms)`. Returns a stop function."
  [{:keys [grab decode on-result on-error]}]
  (let [running (atom true)
        schedule #(js/requestAnimationFrame %)]
    (letfn [(step []
              (when @running
                (if-let [img (try (grab) (catch :default e (on-error e) nil))]
                  (let [t0 (js/performance.now)]
                    (-> (decode img)
                        (.then (fn [payloads]
                                 (when @running
                                   (on-result payloads (- (js/performance.now) t0)))))
                        (.catch (fn [e] (when on-error (on-error e))))
                        (.finally (fn [] (schedule step)))))
                  (schedule step))))]
      (schedule step)
      (fn [] (reset! running false)))))
