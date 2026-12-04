(ns app.main
  (:require [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [app.camera :as camera]
            [app.channel.qr :as qr]
            [app.node :as node]
            [app.ui :as ui]))

;; ---------------------------------------------------------------------------
;; State

(def params (js/URLSearchParams. (.. js/window -location -search)))

(def loopback?
  "`?loopback` in the URL: two nodes in one page, each one reading the other's
  canvas instead of a camera. For demos and testing without two laptops.
  `?loopback=cam` fakes a webcam: 30 fps, 150 ms latency, 960 px, soft,
  and captures that blend two consecutive screen states.
  `?loopback=hard` is a worse one: 640 px, blurry, washed out."
  (.has params "loopback"))

(def grab-opts
  (case (.get params "loopback")
    "cam" {:max-width 960 :fps 30 :latency-ms 150 :blend? true
           :filter "blur(0.8px) contrast(0.85)"}
    "hard" {:max-width 640 :fps 30 :latency-ms 150 :blend? true
            :filter "blur(1.2px) contrast(0.7) brightness(1.1)"}
    {}))

(defonce app (r/atom {:cameras []
                      :camera-id (or (.getItem js/localStorage "semagraph.camera") "")
                      :camera-error nil}))

(defonce me (node/create "me"))
(defonce node-a (node/create "A"))
(defonce node-b (node/create "B"))

(defonce canvases
  ;; node id -> canvas element, for loopback grabbing (plain atom: no re-renders)
  (atom {}))

(defn nodes [] (if loopback? [node-a node-b] [me]))

(def channel qr/channel)

;; ---------------------------------------------------------------------------
;; Scanning

(defn- scan! [node grab]
  (camera/start-scanning!
   {:grab grab
    :decode (:decode channel)
    :on-result (fn [payloads ms] (node/on-scan! node payloads ms))
    :on-error (fn [e] (node/log! node (str "Scan error: " e)))}))

(defn camera-view
  "Webcam preview (bottom corner) plus the scan loop feeding `node`."
  [node]
  (let [video (atom nil)
        stream (atom nil)
        stop-scan (atom nil)
        open! (fn [device-id]
                (camera/close! @stream)
                (-> (camera/open! @video device-id)
                    (.then (fn [s]
                             (reset! stream s)
                             (swap! app assoc :camera-error nil)
                             (camera/list-cameras)))
                    (.then #(swap! app assoc :cameras %))
                    (.catch #(swap! app assoc :camera-error (camera/camera-error-message %)))))]
    (r/create-class
     {:display-name "camera-view"
      :component-did-mount
      (fn [this]
        (open! (:camera-id @app))
        (reset! stop-scan (scan! node (camera/grabber #(deref video)))))
      :component-did-update
      (fn [this [_ _ old-id]]
        (let [[_ _ new-id] (r/argv this)]
          (when (not= old-id new-id) (open! new-id))))
      :component-will-unmount
      (fn []
        (some-> @stop-scan (apply []))
        (camera/close! @stream))
      :reagent-render
      (fn [node camera-id]
        (let [{:keys [cameras camera-error]} @app]
          [:aside.camera
           [:div.label "This camera"]
           [:video {:ref #(reset! video %) :playsInline true :muted true :autoPlay true}]
           (when camera-error [:div.error camera-error])
           (when (< 1 (count cameras))
             [:select {:value camera-id
                       :on-change (fn [e]
                                    (let [id (.. e -target -value)]
                                      (.setItem js/localStorage "semagraph.camera" id)
                                      (swap! app assoc :camera-id id)))}
              [:option {:value ""} "Default camera"]
              (for [{:keys [id label]} cameras]
                ^{:key id} [:option {:value id} label])])]))})))

(defn loopback-wiring
  "Invisible component that runs one scan loop per node, each one grabbing
  the *other* node's canvas."
  []
  (let [stops (atom [])]
    (r/create-class
     {:display-name "loopback-wiring"
      :component-did-mount
      (fn []
        (reset! stops
                [(scan! node-a (apply camera/grabber #(get @canvases "B") (mapcat identity grab-opts)))
                 (scan! node-b (apply camera/grabber #(get @canvases "A") (mapcat identity grab-opts)))]))
      :component-will-unmount
      (fn [] (doseq [s @stops] (s)))
      :reagent-render (fn [] [:<>])})))

(defn- remember-canvas [id]
  (fn [el] (swap! canvases assoc id el)))

;; ---------------------------------------------------------------------------
;; App

(defn header []
  [:header
   [:span.logo "Semagraph"]
   [:span.muted.tagline "file transfer through light"]
   [:span.spacer]
   (if loopback?
     [:a {:href "?"} "use camera"]
     [:a {:href "?loopback"} "loopback demo"])
   [:a {:href "#" :on-click (fn [e]
                              (.preventDefault e)
                              (doseq [n (nodes)] (swap! n update :debug? not)))}
    "debug"]])

(defn app-view []
  [:div.app {:class (when loopback? "loopback")}
   [header]
   (cond
     (and (not loopback?) (not (camera/secure-context?)))
     [:div.fatal
      [:p "The camera only works on HTTPS or localhost."]
      [:p [:a {:href "?loopback"} "Try the loopback demo"] " or open this page over HTTPS."]]

     (and (not loopback?) (not (camera/supported?)))
     [:div.fatal [:p "This browser can't access the camera."]]

     loopback?
     [:main.pair
      [ui/node-view node-a {:channel channel :title "A" :on-canvas (remember-canvas "A")}]
      [ui/node-view node-b {:channel channel :title "B" :on-canvas (remember-canvas "B")}]
      [loopback-wiring]]

     :else
     [:main
      [ui/node-view me {:channel channel}]
      [camera-view me (:camera-id @app)]])])

;; ---------------------------------------------------------------------------
;; Lifecycle

(defonce root (atom nil))
(defonce ticker (atom nil))

(defn- on-key [e]
  (when-not (#{"INPUT" "SELECT" "TEXTAREA"} (.. e -target -tagName))
    (case (.-key e)
      "d" (doseq [n (nodes)] (swap! n update :debug? not))
      "c" (some-> (js/document.querySelector ".camera video") camera/snapshot!)
      nil)))

(defn stop!
  "Called before hot reload: unmount so cameras and scan loops shut down."
  []
  (some-> @ticker js/clearInterval)
  (js/window.removeEventListener "keydown" on-key)
  (some-> @root .unmount)
  (reset! root nil))

(defn reload! []
  (reset! root (rdc/create-root (js/document.getElementById "app")))
  (rdc/render @root [app-view])
  (js/window.addEventListener "keydown" on-key)
  (reset! ticker (js/setInterval #(doseq [n (nodes)] (node/tick! n)) 20)))

(defn main! []
  (.catch (qr/init! {:wasm-url "zxing_reader.wasm"})
          #(doseq [n (nodes)]
             (swap! n assoc :error "Couldn't load the QR decoder. Reload the page to try again.")))
  (when loopback?
    (doseq [n (nodes)] (swap! n assoc :auto-download? false)))
  ;; ?level=N&hold=MS pins the sender (for benchmarking); otherwise it adapts
  (when-let [level (some-> (.get params "level") js/parseInt)]
    (doseq [n (nodes)]
      (swap! n assoc :sender-opts (cond-> {:level level :auto? false}
                                    (.get params "hold") (assoc :hold (js/parseInt (.get params "hold")))))))
  (reload!))
