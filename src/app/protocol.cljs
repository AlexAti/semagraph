(ns app.protocol
  "Pure transport protocol for Semagraph: framing plus sender and receiver
  state machines. No DOM, no camera, no clock: callers pass `now` (ms) in, so
  everything here is deterministic and unit-testable.

  Overview
  --------
  The sender shows K *tiles* at once (K comes from the adaptation `ladder`).
  Each tile is one frame. The receiver keeps showing a single ACK frame. The
  sender's camera reads it and replaces each acknowledged tile with fresh
  data. Unacked tiles just keep being shown, so retransmission is implicit.
  This is selective repeat ARQ over a channel that repeats itself for free.

  Frame layout (all integers big endian):

      common header  [ver u8][type u8][tid u16][seq u32]            8 bytes
      META  (seq 0)  header + UTF-8 JSON {n name, t mime, s size, h sha256-hex}
      DATA  (seq>=1) header + [offset u32][base-delta u8] + payload
      ACK            header + [next u32][bitmap u32]

  * `tid` is a random transfer id. A frame with a new tid resets the receiver.
  * ACK `next` is the lowest seq the receiver has not seen yet (cumulative).
    Bit i of `bitmap` (LSB first) means seq `next+1+i` was seen too.
  * DATA `base-delta`: `seq - base`, where `base` is the lowest seq the
    sender still cares about. When the link stalls the sender re-splits big
    unacked frames into smaller ones under new seqs and forgets the old seqs.
    `base` tells the receiver to stop waiting for them (like SCTP FORWARD-TSN).
  * Data is placed by byte `offset`, so overlapping chunks (after a re-split)
    are harmless. The transfer is complete when the received ranges cover
    `[0, size)`.")

;; ---------------------------------------------------------------------------
;; Constants

(def version 1)
(def type-meta 1)
(def type-data 2)
(def type-ack 3)

(def header-size 8)
(def data-header-size 13)
(def ack-size 16)

(def ack-window
  "How far past the receiver's `next` the ACK bitmap can see. The sender never
  allocates a seq beyond `lowest-unacked + ack-window`."
  32)

(def ladder
  "Adaptation levels, ordered by (expected) throughput. The sender climbs one
  level after a streak of quickly acknowledged frames, and drops one level
  when the link stalls."
  [{:tiles 1 :chunk 48}
   {:tiles 1 :chunk 96}
   {:tiles 1 :chunk 160}
   {:tiles 1 :chunk 256}
   {:tiles 2 :chunk 256}
   {:tiles 4 :chunk 256}
   {:tiles 4 :chunk 384}
   {:tiles 6 :chunk 384}
   {:tiles 6 :chunk 512}
   {:tiles 9 :chunk 512}
   {:tiles 9 :chunk 768}])

(def default-level 3)
(def fast-ack-ms
  "An ack that arrives within this many ms of the frame first being shown counts towards
  levelling up."
  2500)
(def stall-ms
  "No progress for this long means drop one level."
  3500)
(def rate-window-ms 4000)

;; ---------------------------------------------------------------------------
;; Framing

(defn- data-view [^js bytes]
  (js/DataView. (.-buffer bytes) (.-byteOffset bytes) (.-byteLength bytes)))

(defn- new-frame
  "Allocates a frame with a common header and `extra` more bytes."
  [type tid seq extra]
  (let [buf (js/Uint8Array. (+ header-size extra))
        dv (data-view buf)]
    (.setUint8 dv 0 version)
    (.setUint8 dv 1 type)
    (.setUint16 dv 2 tid)
    (.setUint32 dv 4 seq)
    buf))

(defn encode-meta
  "META frame (always seq 0). `meta` is `{:name :mime :size :sha256}`."
  [tid {:keys [name mime size sha256]}]
  (let [json (.encode (js/TextEncoder.)
                      (js/JSON.stringify #js {:n name :t mime :s size :h sha256}))
        buf (new-frame type-meta tid 0 (.-length json))]
    (.set buf json header-size)
    buf))

(defn encode-data [tid seq base offset ^js payload]
  (let [buf (new-frame type-data tid seq (+ (- data-header-size header-size)
                                            (.-length payload)))
        dv (data-view buf)]
    (.setUint32 dv 8 offset)
    (.setUint8 dv 12 (- seq base))
    (.set buf payload data-header-size)
    buf))

(defn encode-ack [tid next bitmap]
  (let [buf (new-frame type-ack tid 0 (- ack-size header-size))
        dv (data-view buf)]
    (.setUint32 dv 8 next)
    (.setUint32 dv 12 bitmap)
    buf))

(defn decode-frame
  "Parses a frame into a map, or returns nil for anything that is not a valid
  Semagraph frame (wrong version, truncated, garbage)."
  [^js bytes]
  (when (and bytes (>= (.-length bytes) header-size))
    (let [dv (data-view bytes)
          len (.-length bytes)]
      (when (= version (.getUint8 dv 0))
        (let [type (.getUint8 dv 1)
              base {:tid (.getUint16 dv 2) :seq (.getUint32 dv 4)}]
          (condp = type
            type-meta
            (try
              (let [o (js/JSON.parse (.decode (js/TextDecoder.)
                                              (.subarray bytes header-size)))]
                (when (and (string? (.-n o)) (number? (.-s o)))
                  (assoc base :type :meta
                         :meta {:name (.-n o)
                                :mime (or (.-t o) "")
                                :size (.-s o)
                                :sha256 (.-h o)})))
              (catch :default _ nil))

            type-data
            (when (>= len data-header-size)
              (let [seq (:seq base)]
                (assoc base :type :data
                       :offset (.getUint32 dv 8)
                       :base (- seq (.getUint8 dv 12))
                       :bytes (.subarray bytes data-header-size))))

            type-ack
            (when (>= len ack-size)
              (assoc base :type :ack
                     :next (.getUint32 dv 8)
                     :bitmap (.getUint32 dv 12)))

            nil))))))

(defn acked?
  "Does `ack` (decoded ACK frame) acknowledge `seq`?"
  [{:keys [next bitmap]} seq]
  (or (< seq next)
      (let [i (- seq next 1)]
        (and (<= 0 i (dec ack-window))
             (bit-test bitmap i)))))

;; ---------------------------------------------------------------------------
;; Shared helpers

(defn level-config [level] (nth ladder level))

(defn- push-sample
  "Keeps a short history of `[t value]` samples for rate estimation."
  [samples now value]
  (let [samples (conj (or samples []) [now value])]
    (if (> (count samples) 2)
      (vec (drop-while (fn [[t]] (< t (- now rate-window-ms))) samples))
      samples)))

(defn rate
  "Bytes per second from a history of `[t value]` samples, measured up to `now`.
  Returns 0 when there is not enough data."
  [samples now]
  (let [samples (filter (fn [[t]] (>= t (- now rate-window-ms))) samples)
        [t0 v0] (first samples)
        [_ v1] (last samples)]
    (if (and t0 (> (- now t0) 250))
      (/ (* 1000 (- v1 v0)) (- now t0))
      0)))

;; ---------------------------------------------------------------------------
;; Sender

(defn- lowest-unacked [s]
  (if (seq (:inflight s))
    (apply min (keys (:inflight s)))
    (:next-seq s)))

(defn- allocate
  "Creates the next DATA frame (from the retransmit queue first, then fresh
  data). Returns `[s' seq]`, or `[s nil]` if nothing can be sent right now."
  [s now]
  (let [{:keys [tid next-seq next-offset size pending data]} s
        chunk (:chunk (level-config (:level s)))]
    (if (> next-seq (+ (lowest-unacked s) ack-window))
      [s nil]
      (let [[offset len s] (cond
                             (seq pending)
                             (let [[o l] (first pending)
                                   n (min l chunk)]
                               [o n (assoc s :pending
                                           (if (< n l)
                                             (into [[(+ o n) (- l n)]] (rest pending))
                                             (vec (rest pending))))])

                             (< next-offset size)
                             (let [n (min chunk (- size next-offset))]
                               [next-offset n (assoc s :next-offset (+ next-offset n))])

                             :else [nil nil s])]
        (if-not offset
          [s nil]
          (let [seq next-seq
                ;; base must be computed with this seq included in flight
                base (min seq (lowest-unacked s))
                frame (encode-data tid seq base offset
                                   (.subarray ^js data offset (+ offset len)))]
            [(-> s
                 (assoc :next-seq (inc seq))
                 (assoc-in [:inflight seq] {:frame frame :offset offset :len len
                                            :sent-at now}))
             seq]))))))

(defn fill-slots
  "Makes sure the sender shows `tiles` frames: resizes the slot vector, puts
  waiting (in-flight, not shown) frames into empty slots, and allocates new
  frames for the rest. Slots that stay `nil` are shown as blank tiles."
  [s now]
  (let [k (:tiles (level-config (:level s)))
        slots (vec (take k (concat (:slots s) (repeat nil))))
        shown (set (remove nil? slots))
        waiting (sort (remove shown (keys (:inflight s))))]
    (loop [s (assoc s :slots slots), i 0, waiting waiting]
      (cond
        (= i k) s
        (some? (get-in s [:slots i])) (recur s (inc i) waiting)
        (seq waiting) (recur (assoc-in s [:slots i] (first waiting)) (inc i) (rest waiting))
        :else (let [[s' seq] (allocate s now)]
                (recur (cond-> s' seq (assoc-in [:slots i] seq)) (inc i) waiting))))))

(defn- resplit
  "Moves unacked DATA frames larger than the current chunk size back into the
  retransmit queue, so they get re-sent as smaller frames under new seqs."
  [s]
  (let [chunk (:chunk (level-config (:level s)))
        big (->> (:inflight s)
                 (filter (fn [[seq {:keys [len]}]] (and (pos? seq) (> len chunk))))
                 (sort-by key))]
    (if (empty? big)
      s
      (let [gone (set (map key big))]
        (-> s
            (update :inflight #(apply dissoc % gone))
            (update :slots (fn [sl] (mapv #(when-not (gone %) %) sl)))
            (update :pending #(vec (sort-by first (concat % (map (fn [[_ {:keys [offset len]}]]
                                                                   [offset len])
                                                                 big))))))))))

(defn- finished? [s]
  (and (empty? (:inflight s))
       (empty? (:pending s))
       (>= (:next-offset s) (:size s))))

(defn new-sender
  "Starts a transfer of `data` (Uint8Array) described by `meta`
  (`{:name :mime :size :sha256}`). `tid` should be random in [0, 65535]."
  [{:keys [tid meta data now level auto?]
    :or {level default-level auto? true}}]
  (fill-slots
   {:tid tid
    :meta meta
    :data data
    :size (.-length data)
    :level level
    :auto? auto?
    :next-seq 1
    :next-offset 0
    :pending []
    :inflight {0 {:frame (encode-meta tid meta) :offset 0 :len 0 :sent-at now}}
    :slots []
    :acked-bytes 0
    :acked-any? false
    :streak 0
    :failures {}     ; level -> times it stalled
    :started-at now
    :last-progress now
    :samples [[now 0]]
    :done? false}
   now))

(defn sender-frames
  "Frames to display, one per tile (nil = blank tile)."
  [s]
  (mapv #(some->> % (get (:inflight s)) :frame) (:slots s)))

(defn sender-set-level
  "Manually (or automatically) moves to a ladder level."
  [s level now]
  (let [level (max 0 (min (dec (count ladder)) level))]
    (if (= level (:level s))
      s
      (-> s
          (assoc :level level :streak 0)
          (cond-> (< level (:level s)) resplit)
          (fill-slots now)))))

(defn streak-to-climb
  "Quick acks needed in a row before trying the next level: 3 screenfuls,
  doubled for every time the next level has already stalled (backoff, so the
  sender doesn't keep bouncing against a level the camera can't read)."
  [s]
  (let [tiles (:tiles (level-config (:level s)))
        fails (get-in s [:failures (inc (:level s))] 0)]
    (* 3 tiles (js/Math.pow 2 (min fails 6)))))

(defn sender-ack
  "Processes a decoded ACK frame."
  [s ack now]
  (if (or (:done? s) (not= (:tid ack) (:tid s)))
    s
    (let [newly (filter #(acked? ack %) (keys (:inflight s)))]
      (if (empty? newly)
        s
        (let [newly-set (set newly)
              inflight (:inflight s)
              bytes (reduce + (map #(:len (inflight %)) newly))
              all-fast? (every? #(< (- now (:sent-at (inflight %))) fast-ack-ms) newly)
              s (-> s
                    (update :inflight #(apply dissoc % newly))
                    (update :slots (fn [sl] (mapv #(when-not (newly-set %) %) sl)))
                    (update :acked-bytes + bytes)
                    (assoc :last-progress now :acked-any? true)
                    (update :streak #(if all-fast? (+ % (count newly)) 0)))
              s (update s :samples push-sample now (:acked-bytes s))
              s (if (and (:auto? s)
                         (< (:level s) (dec (count ladder)))
                         (>= (:streak s) (streak-to-climb s)))
                  (sender-set-level s (inc (:level s)) now)
                  s)
              s (fill-slots s now)]
          (cond-> s
            (finished? s) (assoc :done? true :finished-at now)))))))

(defn sender-tick
  "Periodic housekeeping: drops a level when the link has stalled."
  [s now]
  (if (and (:auto? s)
           (not (:done? s))
           (:acked-any? s)
           (> (- now (:last-progress s)) stall-ms)
           (pos? (:level s)))
    (-> s
        (update-in [:failures (:level s)] (fnil inc 0))
        (sender-set-level (dec (:level s)) now)
        (assoc :last-progress now))
    s))

(defn sender-progress
  "`{:done :total :rate :eta-s}` for display."
  [s now]
  (let [r (rate (:samples s) (or (:finished-at s) now))
        remaining (- (:size s) (:acked-bytes s))]
    {:done (:acked-bytes s)
     :total (:size s)
     :rate (if (:done? s)
             (/ (* 1000 (:size s)) (max 1 (- (:finished-at s) (:started-at s))))
             r)
     :eta-s (when (and (pos? r) (not (:done? s))) (/ remaining r))}))

;; ---------------------------------------------------------------------------
;; Receiver

(defn new-receiver [tid now]
  {:tid tid
   :meta nil
   :next 0
   :seen #{}       ; seqs >= next that have arrived
   :chunks {}      ; offset -> Uint8Array
   :covered 0
   :frames 0
   :dups 0
   :started-at now
   :samples [[now 0]]
   :done? false})

(defn- advance-next [{:keys [next seen] :as r}]
  (loop [next next, seen seen]
    (if (contains? seen next)
      (recur (inc next) (disj seen next))
      (assoc r :next next :seen (set (filter #(>= % next) seen))))))

(defn- coverage
  "Number of bytes of [0, size) covered by the chunks."
  [chunks size]
  (loop [[[o ^js b] & more] (sort-by key chunks), end 0, total 0]
    (if-not o
      total
      (let [s (max o end)
            e (min size (+ o (.-length b)))]
        (recur more (max end e) (+ total (max 0 (- e s))))))))

(defn- check-complete [r now]
  (if (and (:meta r) (not (:done? r))
           (>= (:covered r) (get-in r [:meta :size])))
    (assoc r :done? true :finished-at now)
    r))

(defn receiver-frame
  "Processes a decoded META or DATA frame. A frame with a different tid
  starts a new transfer. ACK frames are ignored."
  [r {:keys [type tid seq] :as f} now]
  (if-not (#{:meta :data} type)
    r
    (let [r (if (= tid (:tid r)) r (new-receiver tid now))
          dup? (or (< seq (:next r)) (contains? (:seen r) seq))
          r (update r :frames inc)]
      (cond
        (:done? r) r
        dup? (update r :dups inc)
        :else
        (let [r (-> r
                    (update :seen conj seq)
                    (cond-> (= type :data) (update :next max (:base f)))
                    advance-next)
              r (case type
                  :meta (assoc r :meta (:meta f))
                  :data (let [{:keys [offset bytes]} f
                              existing ^js (get-in r [:chunks offset])]
                          (if (and existing (>= (.-length existing) (.-length bytes)))
                            r
                            (assoc-in r [:chunks offset] bytes))))
              size (or (get-in r [:meta :size]) js/Number.MAX_SAFE_INTEGER)
              r (assoc r :covered (coverage (:chunks r) size))
              r (update r :samples push-sample now (:covered r))]
          (check-complete r now))))))

(defn receiver-ack-frame
  "The ACK frame the receiver should be showing (nil before any transfer)."
  [{:keys [tid next seen]}]
  (when tid
    (encode-ack tid next
                (reduce (fn [bm s]
                          (let [i (- s next 1)]
                            (if (< -1 i ack-window) (bit-or bm (bit-shift-left 1 i)) bm)))
                        0 seen))))

(defn assemble
  "Concatenates the received chunks into the final file bytes."
  [{:keys [meta chunks]}]
  (let [size (:size meta)
        out (js/Uint8Array. size)]
    (doseq [[offset ^js b] chunks
            :let [n (max 0 (min (.-length b) (- size offset)))]
            :when (pos? n)]
      (.set out (.subarray b 0 n) offset))
    out))

(defn receiver-progress [r now]
  (let [total (get-in r [:meta :size])
        rt (rate (:samples r) (or (:finished-at r) now))]
    {:done (:covered r)
     :total total
     :rate (if (:done? r)
             (/ (* 1000 (or total 0)) (max 1 (- (:finished-at r) (:started-at r))))
             rt)
     :eta-s (when (and total (pos? rt) (not (:done? r)))
              (/ (- total (:covered r)) rt))}))
