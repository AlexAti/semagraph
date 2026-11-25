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
  `?loopback=hard` degrades the copied image (small, blurry, low contrast)
  to roughly mimic a webcam looking at a screen."
  (.has params "loopback"))

(def grab-opts
  (if (= "hard" (.get params "loopback"))
    {:max-width 640 :filter "blur(1.2px) contrast(0.7) brightness(1.1)"}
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
    :on-error (fn [e] (js/console.warn "scan error" e))}))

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
  (when (and (= "d" (.-key e))
             (not (#{"INPUT" "SELECT" "TEXTAREA"} (.. e -target -tagName))))
    (doseq [n (nodes)] (swap! n update :debug? not))))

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
  (reset! ticker (js/setInterval #(doseq [n (nodes)] (node/tick! n)) 250)))

(defn main! []
  (qr/init! {:wasm-url "zxing_reader.wasm"})
  (when loopback?
    (doseq [n (nodes)] (swap! n assoc :auto-download? false)))
  (reload!))
