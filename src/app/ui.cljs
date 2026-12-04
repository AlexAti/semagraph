(ns app.ui
  (:require [reagent.core :as r]
            [app.protocol :as p]
            [app.node :as node]))

;; ---------------------------------------------------------------------------
;; Formatting

(defn fmt-bytes [n]
  (cond
    (nil? n) "?"
    (< n 1024) (str (js/Math.round n) " B")
    (< n (* 1024 1024)) (str (.toFixed (/ n 1024) 1) " KB")
    :else (str (.toFixed (/ n 1024 1024) 1) " MB")))

(defn fmt-rate [bps] (str (fmt-bytes bps) "/s"))

(defn fmt-duration [s]
  (cond
    (nil? s) "–"
    (< s 60) (str (js/Math.ceil s) " s")
    :else (str (js/Math.floor (/ s 60)) " min " (js/Math.round (mod s 60)) " s")))

;; ---------------------------------------------------------------------------
;; Code display

(defn code-canvas
  "Canvas that fills its parent and shows `frames` through `channel`.
  `on-canvas` receives the DOM canvas (used by loopback mode)."
  [{:keys [channel on-canvas]}]
  (let [canvas (atom nil)
        ;; stable ref fn: an inline one would be re-called on every render
        ref! (fn [el]
               (reset! canvas el)
               (when on-canvas (on-canvas el)))
        last-drawn (atom nil)
        observer (atom nil)
        draw! (fn [frames force?]
                (when-let [c @canvas]
                  (when (or force? (not= frames @last-drawn))
                    (reset! last-drawn frames)
                    ((:draw! channel) c frames))))
        resize! (fn [frames]
                  (when-let [^js c @canvas]
                    (let [parent (.-parentElement c)
                          dpr (min 2 (or js/window.devicePixelRatio 1))
                          w (js/Math.round (* dpr (.-clientWidth parent)))
                          h (js/Math.round (* dpr (.-clientHeight parent)))]
                      (when (or (not= w (.-width c)) (not= h (.-height c)))
                        (set! (.-width c) w)
                        (set! (.-height c) h)
                        (draw! frames true)))))]
    (r/create-class
     {:display-name "code-canvas"
      :component-did-mount
      (fn [this]
        (let [frames (:frames (r/props this))]
          (reset! observer (js/ResizeObserver. #(resize! (:frames (r/props this)))))
          (.observe @observer (.-parentElement @canvas))
          (resize! frames)
          (draw! frames true)))
      :component-did-update
      (fn [this] (draw! (:frames (r/props this)) false))
      :component-will-unmount
      (fn [] (some-> @observer .disconnect))
      :reagent-render
      (fn [{:keys [frames]}]
        [:canvas.codes {:class (when (every? nil? frames) "empty")
                        :ref ref!}])})))

;; ---------------------------------------------------------------------------
;; Pieces

(defn file-picker [node label]
  [:label.button.primary
   label
   [:input {:type "file"
            :style {:display "none"}
            :on-change (fn [e]
                         (when-let [f (aget (.. e -target -files) 0)]
                           (node/send-file! node f))
                         (set! (.. e -target -value) ""))}]])

(defn progress-bar [{:keys [done total]}]
  (let [pct (if (and total (pos? total)) (* 100 (/ done total)) (if (and total (zero? total)) 100 0))]
    [:div.progress [:div.bar {:style {:width (str pct "%")}}]]))

(defn progress-line [{:keys [done total rate eta-s]}]
  [:span.muted
   (fmt-bytes done) " / " (fmt-bytes total)
   " · " (fmt-rate rate)
   (when eta-s (str " · " (fmt-duration eta-s) " left"))])

(defn level-controls [node sender]
  (let [{:keys [level auto?]} sender
        {:keys [tiles chunk]} (p/level-config level)]
    [:div.level
     [:button.small {:title "Fewer/smaller codes (more robust)"
                     :disabled (zero? level)
                     :on-click #(node/set-level! node (dec level))} "−"]
     [:span.mono (str tiles (if (= 1 tiles) " code" " codes") " × " chunk " B")]
     [:button.small {:title "More/bigger codes (faster if the camera keeps up)"
                     :disabled (= level (dec (count p/ladder)))
                     :on-click #(node/set-level! node (inc level))} "+"]
     [:label.auto
      [:input {:type "checkbox" :checked (boolean auto?)
               :on-change #(node/set-auto! node (.. % -target -checked))}]
      " auto"]]))

(defn debug-panel [n]
  (let [{:keys [sender receiver stats log]} n]
    [:div.debug
     [:div.mono
      (str "scans/s " (.toFixed (:scans-per-s stats) 1)
           " · decode " (.toFixed (:decode-ms stats) 1) " ms"
           " · codes seen " (:codes stats))]
     (when sender
       [:div.mono
        (str "tid " (:tid sender) " · level " (:level sender)
             " · next-seq " (:next-seq sender)
             " · in flight " (count (:inflight sender))
             " · hold " (:hold sender) " ms · srtt " (js/Math.round (:srtt sender))
             " ms"
             " · slots " (pr-str (mapv :seq (:slots sender)))
             " · pending " (count (:pending sender))
             " · streak " (:streak sender))])
     (when receiver
       [:div.mono
        (str "tid " (:tid receiver) " · next " (:next receiver)
             " · seen " (pr-str (sort (:seen receiver)))
             " · frames " (:frames receiver) " · dups " (:dups receiver)
             " · chunks " (count (:chunks receiver)))])
     (into [:ol.log] (for [l (reverse log)] [:li l]))]))

;; ---------------------------------------------------------------------------
;; Node view

(defn- stop! [e] (.preventDefault e) (.stopPropagation e))

(defn status-bar [node]
  (let [{:keys [role sender receiver download error] :as n} @node
        prog (node/progress n)]
    [:footer
     (when error [:div.error error])
     (case role
       :idle
       [:div.row
        [:span.muted "Listening for codes… or "]
        [file-picker node "Send a file"]]

       :sending
       (if (:done? sender)
         [:div.row
          [:span "Sent " [:b (get-in sender [:meta :name])] " "]
          [:span.muted "(" (fmt-bytes (:total prog)) " in "
           (fmt-duration (/ (- (:finished-at sender) (:started-at sender)) 1000))
           " · " (fmt-rate (:rate prog)) ")"]
          [:span.spacer]
          [file-picker node "Send another"]
          [:button {:on-click #(node/cancel! node)} "Done"]]
         [:<>
          [progress-bar prog]
          [:div.row
           [:span "Sending " [:b (get-in sender [:meta :name])] " "]
           [progress-line prog]
           [:span.spacer]
           [level-controls node sender]
           [:button {:on-click #(node/cancel! node)} "Cancel"]]
          (when-not (:acked-any? sender)
            [:div.hint "Point the other laptop's camera at this screen, and this camera at its screen."])])

       :receiving
       (cond
         download
         [:div.row
          [:span "Received " [:b (:name download)] " "]
          [:span.muted "(" (fmt-bytes (:size download)) ")"]
          (case (:verified download)
            :ok [:span.ok " ✓ checksum OK"]
            :mismatch [:span.error " ✗ checksum mismatch"]
            [:span.muted " (not verified)"])
          [:span.spacer]
          [:a.button.primary {:href (:url download) :download (:name download)} "Download"]
          [:button {:on-click #(node/reset-receiver! node)} "Done"]]

         (:meta receiver)
         [:<>
          [progress-bar prog]
          [:div.row
           [:span "Receiving " [:b (get-in receiver [:meta :name])] " "]
           [progress-line prog]
           [:span.spacer]
           [:button {:on-click #(node/reset-receiver! node)} "Cancel"]]]

         :else
         [:div.row [:span.muted "Incoming transfer…"] [:span.spacer]
          [:button {:on-click #(node/reset-receiver! node)} "Cancel"]])

       nil)]))

(defn node-view
  "One end of the link. `opts`: `{:channel :on-canvas :title}`."
  [node {:keys [channel on-canvas title]}]
  (let [dragging (r/atom false)]
    (fn [node {:keys [channel on-canvas title]}]
      (let [n @node
            frames (node/frames n)]
        [:section.node {:class (when @dragging "dragging")
                        :on-drag-over (fn [e] (stop! e) (reset! dragging true))
                        :on-drag-leave (fn [e] (stop! e) (reset! dragging false))
                        :on-drop (fn [e]
                                   (stop! e)
                                   (reset! dragging false)
                                   (let [files (.. e -dataTransfer -files)]
                                     (cond
                                       (zero? (.-length files)) nil
                                       (< 1 (.-length files))
                                       (swap! node assoc :error "One file at a time, please.")
                                       :else (node/send-file! node (aget files 0)))))}
         (when title [:div.node-title title])
         [:div.stage
          [code-canvas {:frames frames :channel channel :on-canvas on-canvas}]
          (when (= :idle (:role n))
            [:div.dropzone
             [:div.big "Drop a file here"]
             [:div.muted "It will appear on the other screen."]])
          (when (and (= :sending (:role n)) (get-in n [:sender :done?]))
            [:div.dropzone.done [:div.big "✓ Sent"]])]
         [status-bar node]
         (when (:debug? n) [debug-panel n])]))))
