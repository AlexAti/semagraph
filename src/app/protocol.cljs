(ns app.protocol
  "Pure transport protocol for Semagraph: framing plus sender and receiver
  state machines. No DOM, no camera, no clock: callers pass `now` (ms) in, so
  everything here is deterministic and unit-testable.

  Overview
  --------
  The sender shows K *tiles* at once (K comes from the adaptation `ladder`).
  Each tile is one frame. The tiles work like a **carousel**: each frame
  stays on screen for `hold` ms, then its slot moves on to the next frame
  *without waiting for an acknowledgement*. The receiver keeps showing one
  ACK frame that lists everything it has seen. The sender reads it with its
  camera, forgets the acknowledged frames, and re-shows any frame whose ack is
  overdue (older than the measured round-trip time). This is selective repeat
  ARQ with a window of up to `ack-window` frames, so throughput is bounded by
  how fast the camera can read codes, not by the round-trip time.

  Frame layout (all integers big endian):

      common header  [ver u8][type u8][tid u16][seq u32]            8 bytes
      META  (seq 0)  header + UTF-8 JSON {n name, t mime, s size, h sha256-hex}
      DATA  (seq>=1) header + [offset u32][base-delta u8] + payload
      ACK            header + [next u32] + bitmap (0..31 bytes)

  * `tid` is a random transfer id. A frame with a new tid resets the receiver.
  * ACK `next` is the lowest seq the receiver has not seen yet (cumulative).
    Bit i of the bitmap (byte i/8, LSB first) means seq `next+1+i` was seen too.
    Trailing zero bytes are trimmed, so a quiet ACK is a small, easy QR code.
  * DATA `base-delta`: `seq - base`, where `base` is the lowest seq the
    sender still cares about. When the link stalls the sender re-splits big
    unacked frames into smaller ones under new seqs and forgets the old seqs.
    `base` tells the receiver to stop waiting for them (like SCTP FORWARD-TSN).
  * Data is placed by byte `offset`, so overlapping chunks (after a re-split)
    are harmless. The transfer is complete when the received ranges cover
    `[0, size)`.")

;; ---------------------------------------------------------------------------
;; Constants

(def version 2)
(def type-meta 1)
(def type-data 2)
(def type-ack 3)

(def header-size 8)
(def data-header-size 13)
(def ack-header-size 12)

(def ack-window
  "How far past the receiver's `next` the ACK bitmap can see, and so how many
  frames can be in flight. Must fit the u8 base-delta."
  248)

(def ladder
  "Adaptation levels for code density, ordered by (expected) throughput. The
  sender climbs one level after a streak of frames read on their first
  showing, and drops one level when the link stalls."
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

(def hold-ms
  "How long each frame stays on screen: start, min and max. The sender
  shortens it while frames get read on their first showing and lengthens it
  when they don't."
  {:start 200 :min 60 :max 1500})

(defn stall-ms
  "No progress for this long means drop one level: a few round trips."
  [s]
  (max 1500 (+ (* 3 (:srtt s)) (* 2 (:hold s)))))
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

(defn encode-ack
  "ACK frame: everything below `next` was seen, plus the seqs in `seen`
  (those beyond the window are left out)."
  [tid next seen]
  (let [bits (filter #(< -1 % ack-window) (map #(- % next 1) seen))
        nbytes (if (seq bits) (inc (quot (apply max bits) 8)) 0)
        buf (new-frame type-ack tid 0 (+ 4 nbytes))]
    (.setUint32 (data-view buf) 8 next)
    (doseq [i bits
            :let [j (+ ack-header-size (quot i 8))]]
      (aset buf j (bit-or (aget buf j) (bit-shift-left 1 (mod i 8)))))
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
            (when (>= len ack-header-size)
              (assoc base :type :ack
                     :next (.getUint32 dv 8)
                     :bitmap (.subarray bytes ack-header-size)))

            nil))))))

(defn acked?
  "Does `ack` (decoded ACK frame) acknowledge `seq`?"
  [{:keys [next ^js bitmap]} seq]
  (or (< seq next)
      (let [i (- seq next 1)
            j (quot i 8)]
        (and (<= 0 i)
             bitmap
             (< j (.-length bitmap))
             (bit-test (aget bitmap j) (mod i 8))))))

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
;;
;; In-flight frames: seq -> {:frame :offset :len
;;                           :first-shown :last-shown :shows}
;; Slots: one entry per tile, `{:seq :since}` or nil.

(defn- lowest-unacked [s]
  (if (seq (:inflight s))
    (apply min (keys (:inflight s)))
    (:next-seq s)))

(defn useful-inflight
  "How many frames can usefully be in flight: what the carousel shows in
  one round trip, plus a margin. More than that just runs ahead of the
  receiver and has to be re-split if the level drops."
  [s]
  (let [tiles (:tiles (level-config (:level s)))]
    (* tiles (+ 2 (js/Math.ceil (/ (+ (:srtt s) (:hold s)) (:hold s)))))))

(defn- allocate
  "Creates the next DATA frame (from the retransmit queue first, then fresh
  data). Returns `[s' seq]`, or `[s nil]` if nothing can be sent right now."
  [s]
  (let [{:keys [tid next-seq next-offset size pending data]} s
        chunk (:chunk (level-config (:level s)))]
    (if (or (> next-seq (+ (lowest-unacked s) ack-window))
            (>= (count (:inflight s)) (useful-inflight s)))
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
                 (assoc-in [:inflight seq] {:frame frame :offset offset :len len :shows 0
                                            :level (:level s)}))
             seq]))))))

(defn rto
  "How long after showing a frame we wait for its ack before showing it again."
  [s]
  (+ (* 1.5 (:srtt s)) (:hold s)))

(defn- pick
  "Chooses the next frame for a free slot, skipping the ones in `shown`.
  Priority: overdue retransmissions (oldest first), then new data, then the
  oldest unacked frame not on screen (so the tail end keeps cycling instead
  of showing blanks). Returns `[s' seq-or-nil]`."
  [s now shown]
  (let [candidates (->> (:inflight s)
                        (remove (fn [[seq]] (shown seq)))
                        (sort-by key))
        overdue (some (fn [[seq {:keys [last-shown shows]}]]
                        (when (or (zero? shows) (> (- now last-shown) (rto s))) seq))
                      candidates)]
    (if overdue
      [s overdue]
      (let [[s' seq] (allocate s)]
        (if seq
          [s' seq]
          [s (ffirst candidates)])))))

(defn- show [s i seq now]
  (-> s
      (assoc-in [:slots i] {:seq seq :since now})
      (update :win-shown inc)
      (update-in [:inflight seq] (fn [f] (-> f
                                             (update :shows inc)
                                             (assoc :last-shown now)
                                             (update :first-shown #(or % now)))))))

(defn schedule
  "The carousel: sizes the slot vector to the current level's tile count and
  gives every empty slot, and every slot shown for at least `hold` ms, its
  next frame. Slots with nothing better to show keep their frame."
  [s now]
  (let [k (:tiles (level-config (:level s)))
        s (if (= k (count (:slots s)))
            s ; keep it identical when nothing changes (cheap UI ticks)
            (update s :slots #(vec (take k (concat % (repeat nil))))))]
    (loop [s s, i 0]
      (if (= i k)
        s
        (let [slot (get-in s [:slots i])
              expired? (or (nil? slot) (>= (- now (:since slot)) (:hold s)))]
          (if-not expired?
            (recur s (inc i))
            (let [shown (set (keep :seq (:slots s)))
                  [s seq] (pick s now shown)]
              (recur (cond
                       seq (show s i seq now)
                       ;; nothing else to show: keep the old frame on screen
                       :else s)
                     (inc i)))))))))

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
            (update :slots (fn [sl] (mapv #(when-not (gone (:seq %)) %) sl)))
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
  [{:keys [tid meta data now level auto? hold]
    :or {level default-level auto? true hold (:start hold-ms)}}]
  (schedule
   {:tid tid
    :meta meta
    :data data
    :size (.-length data)
    :level level
    :auto? auto?
    :hold hold
    :srtt 1000         ; smoothed ack round-trip time (ms), pessimistic start
    :first-ok 0.5      ; share of acked frames read on their first showing
    :win-shown 0       ; per-second counters for hold adaptation
    :win-acked 0
    :win-once 0
    :next-seq 1
    :next-offset 0
    :pending []
    :inflight {0 {:frame (encode-meta tid meta) :offset 0 :len 0 :shows 0}}
    :slots []
    :acked-bytes 0
    :acked-any? false
    :streak 0
    :failures {}       ; level -> times it stalled
    :started-at now
    :last-progress now
    :last-hold-change now
    :samples [[now 0]]
    :done? false}
   now))

(defn sender-frames
  "Frames to display, one per tile (nil = blank tile)."
  [s]
  (mapv #(some->> % :seq (get (:inflight s)) :frame) (:slots s)))

(defn sender-set-level
  "Manually (or automatically) moves to a ladder level."
  [s level now]
  (let [level (max 0 (min (dec (count ladder)) level))]
    (if (= level (:level s))
      s
      (-> s
          (assoc :level level :streak 0)
          (cond-> (< level (:level s)) resplit)
          (schedule now)))))

(defn streak-to-climb
  "Frames read on their first showing needed in a row before probing the next
  level: one screenful, doubled for every time the next level has already
  failed (backoff, so the sender doesn't keep bouncing against a level the
  camera can't read)."
  [s]
  (let [tiles (:tiles (level-config (:level s)))
        fails (get-in s [:failures (inc (:level s))] 0)]
    (* (max 2 tiles) (js/Math.pow 2 (min fails 6)))))

(defn probe-ms
  "How long a level probe may go without a single frame of the new level
  being acked before it is declared failed."
  [s]
  (+ (:srtt s) (* 4 (:hold s)) 300))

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
              frames (map inflight newly)
              bytes (reduce + (map :len frames))
              ;; frames acked after a single showing: a clean RTT sample, and
              ;; evidence that the codes are readable at this density/hold
              once (filter #(= 1 (:shows %)) frames)
              srtt (reduce (fn [srtt f] (+ (* 0.8 srtt) (* 0.2 (- now (:first-shown f)))))
                           (:srtt s) once)
              s (-> s
                    (update :inflight #(apply dissoc % newly))
                    (update :slots (fn [sl] (mapv #(when-not (newly-set (:seq %)) %) sl)))
                    (update :acked-bytes + bytes)
                    (assoc :last-progress now :acked-any? true :srtt srtt)
                    (update :win-acked + (count frames))
                    (update :win-once + (count once))
                    (update :streak #(if (= (count once) (count frames)) (+ % (count newly)) 0)))
              s (update s :samples push-sample now (:acked-bytes s))
              ;; a probe succeeds as soon as a frame cut at the new level is acked
              s (if (and (:probe s) (some #(>= (:level %) (get-in s [:probe :level])) frames))
                  (dissoc s :probe)
                  s)
              s (if (and (:auto? s)
                         (not (:probe s))
                         (< (:level s) (dec (count ladder)))
                         (>= (:streak s) (streak-to-climb s)))
                  (-> s
                      (assoc :probe {:level (inc (:level s)) :from (:level s) :since now})
                      (sender-set-level (inc (:level s)) now))
                  s)
              s (schedule s now)]
          (cond-> s
            (finished? s) (assoc :done? true :finished-at now)))))))

(defn- adapt-hold
  "Once a second, from that second's evidence: shorten the hold while most
  acked frames were read on their first showing, lengthen it when they
  weren't, or when frames were shown and nothing at all was acked."
  [s now]
  (if (or (< (- now (:last-hold-change s)) 1000) (not (:acked-any? s)))
    s
    (let [{:keys [min max]} hold-ms
          {:keys [win-shown win-acked win-once]} s
          ok (when (pos? win-acked) (/ win-once win-acked))
          factor (cond
                   (not (:auto? s)) 1
                   (and (nil? ok) (pos? win-shown)) 1.3
                   (nil? ok) 1
                   (> ok 0.85) 0.85
                   (< ok 0.5) 1.3
                   :else 1)]
      (assoc s
             :hold (js/Math.round (cljs.core/max min (cljs.core/min max (* factor (:hold s)))))
             :first-ok (or ok (:first-ok s))
             :win-shown 0 :win-acked 0 :win-once 0
             :last-hold-change now))))

(defn sender-tick
  "Called often (every few tens of ms): turns the carousel, adapts the hold
  time, and drops a level when the link has stalled."
  [s now]
  (if (:done? s)
    s
    (let [s (adapt-hold s now)
          probe (:probe s)
          s (if (and probe (> (- now (:since probe)) (probe-ms s)))
              ;; failed probe: back off right away, don't wait for a stall
              (-> s
                  (dissoc :probe)
                  (update-in [:failures (:level probe)] (fnil inc 0))
                  (sender-set-level (:from probe) now)
                  (assoc :last-progress now))
              s)
          s (if (and (:auto? s)
                     (:acked-any? s)
                     (> (- now (:last-progress s)) (stall-ms s))
                     (pos? (:level s)))
              (-> s
                  (update-in [:failures (:level s)] (fnil inc 0))
                  (sender-set-level (dec (:level s)) now)
                  (assoc :last-progress now))
              s)]
      (schedule s now))))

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
    (encode-ack tid next seen)))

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
