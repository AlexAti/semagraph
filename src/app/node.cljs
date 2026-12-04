(ns app.node
  "A *node* is one end of the link: a role (idle / sending / receiving), the
  pure protocol state, and the side effects around it (reading files,
  hashing, download links, stats). The normal app has one node. Loopback mode
  has two nodes wired to each other's screens."
  (:require [reagent.core :as r]
            [app.protocol :as p]))

(def log-size 50)

(defn now [] (js/Date.now))

(defn create [id]
  (r/atom {:id id
           :role :idle
           :sender nil
           :receiver nil
           :download nil
           :stats {:scans 0 :codes 0 :decode-ms 0 :scans-per-s 0 :last-stats-at (now)}
           :debug? false
           :auto-download? true
           :error nil
           :log []}))

(defn log! [node msg]
  (js/console.log (str "[" (:id @node) "] " msg))
  (swap! node update :log #(vec (take-last log-size (conj % msg)))))

(defn- hex [^js buf]
  (->> (js/Array.from (js/Uint8Array. buf))
       (map #(.padStart (.toString % 16) 2 "0"))
       (apply str)))

(defn sha256
  "Promise of the hex SHA-256 of the bytes, or nil where WebCrypto is not
  available (insecure contexts)."
  [^js bytes]
  (if-let [subtle (some-> js/crypto .-subtle)]
    (-> (.digest subtle "SHA-256" bytes) (.then hex))
    (js/Promise.resolve nil)))

(defn random-tid [] (js/Math.floor (* 65536 (js/Math.random))))

;; ---------------------------------------------------------------------------
;; What to show

(defn frames
  "The frames this node should be displaying right now."
  [{:keys [role sender receiver]}]
  (case role
    :sending (p/sender-frames sender)
    :receiving (if-let [ack (p/receiver-ack-frame receiver)] [ack] [])
    []))

;; ---------------------------------------------------------------------------
;; Sending

(defn send-file!
  "Reads a File (or Blob with a name) and starts sending it."
  [node ^js file]
  (log! node (str "Preparing " (.-name file) " (" (.-size file) " bytes)"))
  (-> (.arrayBuffer file)
      (.then (fn [buf]
               (let [data (js/Uint8Array. buf)]
                 (-> (sha256 data)
                     (.then (fn [hash]
                              (let [meta {:name (or (.-name file) "file")
                                          :mime (.-type file)
                                          :size (.-length data)
                                          :sha256 (or hash "")}
                                    level (or (get-in @node [:sender :level]) p/default-level)]
                                (swap! node assoc
                                       :role :sending
                                       :error nil
                                       :sender (p/new-sender (merge {:tid (random-tid) :meta meta
                                                                     :data data :now (now)
                                                                     :level level}
                                                                    (:sender-opts @node))))
                                (log! node (str "Sending " (:name meta))))))))))
      (.catch (fn [e]
                (swap! node assoc :error (str "Could not read the file: " e))))))

(defn cancel! [node]
  (log! node "Cancelled")
  (swap! node assoc :role :idle :sender nil))

(defn set-level! [node level]
  (swap! node update :sender #(-> (p/sender-set-level % level (now))
                                  (assoc :auto? false))))

(defn set-auto! [node auto?]
  (swap! node assoc-in [:sender :auto?] auto?))

;; ---------------------------------------------------------------------------
;; Receiving

(defn- revoke-download! [node]
  (when-let [url (get-in @node [:download :url])]
    (js/URL.revokeObjectURL url))
  (swap! node assoc :download nil))

(defn- trigger-download! [{:keys [url name]}]
  (let [a (js/document.createElement "a")]
    (set! (.-href a) url)
    (set! (.-download a) name)
    (.appendChild js/document.body a)
    (.click a)
    (.removeChild js/document.body a)))

(defn- finish-receive!
  "The receiver has all the bytes: verify them and offer the download."
  [node]
  (let [rx (:receiver @node)
        {:keys [name mime size] expected :sha256} (:meta rx)
        data (p/assemble rx)]
    (log! node (str "Received " name " (" size " bytes)"))
    (-> (sha256 data)
        (.then (fn [actual]
                 (let [verified (cond
                                  (or (empty? expected) (nil? actual)) :unknown
                                  (= expected actual) :ok
                                  :else :mismatch)
                       url (js/URL.createObjectURL
                            (js/Blob. #js [data] #js {:type (if (seq mime) mime "application/octet-stream")}))
                       download {:url url :name name :size size :verified verified}]
                   (revoke-download! node)
                   (swap! node assoc :download download)
                   (log! node (str "Checksum " (cljs.core/name verified)))
                   (when (and (:auto-download? @node) (not= verified :mismatch))
                     (trigger-download! download))))))))

(defn reset-receiver! [node]
  (revoke-download! node)
  ;; ignore the codes of that transfer, which the sender may still be showing
  (swap! node #(assoc % :role :idle :receiver nil :ignore-tid (get-in % [:receiver :tid]))))

;; ---------------------------------------------------------------------------
;; Events

(defn on-scan!
  "Handles the payloads decoded from one camera image."
  [node payloads decode-ms]
  (let [t (now)
        frames (keep p/decode-frame payloads)
        before @node]
    (swap! node
           (fn [n]
             (as-> n n
               (update n :stats #(-> %
                                     (update :scans inc)
                                     (update :codes + (count payloads))
                                     (assoc :decode-ms (+ (* 0.8 (:decode-ms %)) (* 0.2 decode-ms)))))
               (reduce
                (fn [n f]
                  (case (:type f)
                    :ack (if (= :sending (:role n))
                           (update n :sender p/sender-ack f t)
                           n)
                    (:meta :data)
                    (if (or (= :sending (:role n)) (= (:tid f) (:ignore-tid n)))
                      n ; both screens are sending, or a cancelled transfer
                      (-> n
                          (assoc :role :receiving)
                          (update :receiver #(p/receiver-frame (or % (p/new-receiver nil t)) f t))))
                    n))
                n frames))))
    (let [after @node]
      (when (and (not= (get-in before [:receiver :tid]) (get-in after [:receiver :tid]))
                 (get-in after [:receiver :tid]))
        (revoke-download! node)
        (log! node "Incoming transfer"))
      (when (and (get-in after [:receiver :done?])
                 (not (and (get-in before [:receiver :done?])
                           (= (get-in before [:receiver :tid]) (get-in after [:receiver :tid])))))
        (finish-receive! node))
      (when (and (get-in after [:sender :done?]) (not (get-in before [:sender :done?])))
        (log! node "Transfer acknowledged, done"))
      (when (not= (get-in before [:sender :level]) (get-in after [:sender :level]))
        (let [{:keys [tiles chunk]} (p/level-config (get-in after [:sender :level]))]
          (log! node (str "Level " (get-in after [:sender :level]) ": "
                          tiles " codes × " chunk " B")))))))

(defn tick!
  "Called every few tens of ms: turns the sender's carousel, detects stalls
  and updates the scan-rate stats. Leaves the atom alone (no re-render) when
  nothing changed."
  [node]
  (let [t (now)
        before @node
        after (let [n before
                    {:keys [scans last-stats-at last-scans]} (:stats n)
                    dt (- t last-stats-at)]
                (cond-> n
                  (= :sending (:role n)) (update :sender p/sender-tick t)
                  (>= dt 1000) (update :stats assoc
                                       :scans-per-s (/ (* 1000 (- scans (or last-scans 0))) dt)
                                       :last-scans scans
                                       :last-stats-at t)))]
    (when-not (identical? before after)
      (reset! node after))
    (let [level-before (get-in before [:sender :level])
          level-after (get-in after [:sender :level])]
      (when (and level-after (not= level-before level-after))
        (log! node (str "Link stalled, level " level-after))))))

(defn progress [{:keys [role sender receiver]}]
  (case role
    :sending (p/sender-progress sender (now))
    :receiving (p/receiver-progress receiver (now))
    nil))
