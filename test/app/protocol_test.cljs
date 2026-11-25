(ns app.protocol-test
  (:require [cljs.test :refer [deftest is testing]]
            [app.protocol :as p]))

;; ---------------------------------------------------------------------------
;; Helpers

(defn- rng
  "Tiny deterministic PRNG (mulberry32) so simulations are reproducible."
  [seed]
  (let [state (atom seed)]
    (fn []
      (let [t (swap! state #(bit-or (+ % 0x6D2B79F5) 0))
            t (js/Math.imul (bit-xor t (unsigned-bit-shift-right t 15)) (bit-or t 1))
            t (bit-xor t (+ t (js/Math.imul (bit-xor t (unsigned-bit-shift-right t 7))
                                            (bit-or t 61))))]
        (/ (unsigned-bit-shift-right (bit-xor t (unsigned-bit-shift-right t 14)) 0)
           4294967296)))))

(defn random-bytes [n seed]
  (let [r (rng seed)
        a (js/Uint8Array. n)]
    (dotimes [i n] (aset a i (js/Math.floor (* 256 (r)))))
    a))

(defn- bytes= [^js a ^js b]
  (and (= (.-length a) (.-length b))
       (every? #(= (aget a %) (aget b %)) (range (.-length a)))))

(def meta-for (fn [data] {:name "file.bin" :mime "application/octet-stream"
                          :size (.-length data) :sha256 "x"}))

(defn simulate
  "Runs a full transfer over a lossy, duplicating, reordering 'channel'.
  Each step the receiver sees a random subset of the sender's tiles and the
  sender sees the receiver's ACK with some probability.
  Returns `{:sender :receiver :steps}`."
  [data {:keys [seed loss level auto? max-steps stall-every]
         :or {seed 1 loss 0 level p/default-level auto? true max-steps 20000}}]
  (let [r (rng seed)]
    (loop [now 0
           s (p/new-sender {:tid 4242 :meta (meta-for data) :data data :now 0
                            :level level :auto? auto?})
           rx (p/new-receiver nil 0)
           step 0]
      (if (or (and (:done? s) (:done? rx)) (>= step max-steps))
        {:sender s :receiver rx :steps step}
        (let [now (+ now 100)
              stalled? (and stall-every (< (mod step stall-every) 40))
              ;; receiver camera: random subset of tiles, shuffled, some twice
              seen (->> (p/sender-frames s)
                        (remove nil?)
                        (mapcat #(if (< (r) 0.2) [% %] [%]))
                        (remove (fn [_] (or stalled? (< (r) loss))))
                        (sort-by (fn [_] (r))))
              rx (reduce #(p/receiver-frame %1 (p/decode-frame %2) now) rx seen)
              ack (p/receiver-ack-frame rx)
              s (if (and ack (not stalled?) (>= (r) loss))
                  (p/sender-ack s (p/decode-frame ack) now)
                  s)
              s (p/sender-tick s now)]
          (recur now s rx (inc step)))))))

;; ---------------------------------------------------------------------------
;; Framing

(deftest frame-round-trip
  (testing "META"
    (let [m {:name "naïve résumé.pdf" :mime "application/pdf" :size 1234 :sha256 "abc"}
          f (p/decode-frame (p/encode-meta 7 m))]
      (is (= :meta (:type f)))
      (is (= 7 (:tid f)))
      (is (= 0 (:seq f)))
      (is (= m (:meta f)))))
  (testing "DATA"
    (let [payload (js/Uint8Array. #js [0 1 2 255])
          f (p/decode-frame (p/encode-data 65535 40 10 123456 payload))]
      (is (= :data (:type f)))
      (is (= 65535 (:tid f)))
      (is (= 40 (:seq f)))
      (is (= 10 (:base f)))
      (is (= 123456 (:offset f)))
      (is (bytes= payload (:bytes f)))))
  (testing "ACK bitmap"
    (let [f (p/decode-frame (p/encode-ack 1 99 #{100 131 340 400}))]
      (is (= :ack (:type f)))
      (is (= 99 (:next f)))
      (is (p/acked? f 98))
      (is (not (p/acked? f 99)))
      (is (p/acked? f 100))
      (is (not (p/acked? f 101)))
      (is (p/acked? f 131))
      (is (not (p/acked? f 132)))
      (is (p/acked? f 340) "last seq inside the window")
      (is (not (p/acked? f 400)) "beyond the window")))
  (testing "quiet ACK is trimmed to the header"
    (is (= p/ack-header-size (.-length (p/encode-ack 1 5 #{}))))
    (is (= (+ p/ack-header-size 1) (.-length (p/encode-ack 1 5 #{7})))))
  (testing "garbage is rejected"
    (is (nil? (p/decode-frame nil)))
    (is (nil? (p/decode-frame (js/Uint8Array. #js [1 2 3]))))
    (is (nil? (p/decode-frame (js/Uint8Array. #js [9 2 0 0 0 0 0 1 0 0 0 0 0]))))
    (is (nil? (p/decode-frame (js/Uint8Array. #js [2 3 0 0 0 0 0 1]))))
    (is (nil? (p/decode-frame (.encode (js/TextEncoder.) "http://example.com"))))))

;; ---------------------------------------------------------------------------
;; Transfers

(deftest size-edge-cases
  (doseq [level [0 p/default-level]
          :let [chunk (:chunk (p/level-config level))]
          n [0 1 (dec chunk) chunk (inc chunk) (* 3 chunk) (inc (* 7 chunk))]]
    (testing (str "size " n " at level " level " on a perfect channel")
      (let [data (random-bytes n n)
            {:keys [sender receiver]} (simulate data {:level level :auto? false})]
        (is (:done? sender))
        (is (:done? receiver))
        (is (= (meta-for data) (:meta receiver)))
        (is (bytes= data (p/assemble receiver)))))))

(deftest lossy-channel
  (doseq [seed [1 2 3]
          level [0 4 7 10]]
    (testing (str "seed " seed ", level " level ", 30% loss, dups, reordering")
      (let [data (random-bytes 5000 seed)
            {:keys [sender receiver steps]} (simulate data {:seed seed :loss 0.3
                                                            :level level :auto? false})]
        (is (:done? sender) (str "sender not done after " steps " steps"))
        (is (:done? receiver))
        (is (bytes= data (p/assemble receiver)))
        (when (< level 7) ; at the top levels 5000 bytes fit on one screen
          (is (pos? (:dups receiver)) "duplicates were exercised"))))))

(deftest adaptive-with-stalls
  (testing "levels up on a good link and re-splits frames when it stalls"
    (let [data (random-bytes 20000 9)
          {:keys [sender receiver]} (simulate data {:seed 9 :loss 0.1 :level 2
                                                    :stall-every 150})]
      (is (:done? sender))
      (is (:done? receiver))
      (is (bytes= data (p/assemble receiver)))))
  (testing "level goes up on a perfect link"
    (let [data (random-bytes 30000 3)
          {:keys [sender]} (simulate data {:level 0})]
      (is (:done? sender))
      (is (> (:level sender) 3)))))

(deftest resplit-forwards-receiver
  (testing "frames abandoned by a re-split don't block the receiver's cumulative ack"
    (let [data (random-bytes 3000 5)
          s0 (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0
                            :level 5 :auto? false})
          ;; receiver gets META only; then the link stalls and the sender drops
          ;; to level 0, which re-splits all big in-flight frames
          rx (p/receiver-frame (p/new-receiver nil 0)
                               (p/decode-frame (first (p/sender-frames s0))) 0)
          s1 (p/sender-ack s0 (p/decode-frame (p/receiver-ack-frame rx)) 10)
          s2 (p/sender-set-level s1 0 20)
          small-chunk (:chunk (p/level-config 0))]
      (is (every? #(<= (:len %) small-chunk) (vals (:inflight s2))))
      (let [f (p/decode-frame (first (p/sender-frames s2)))
            rx2 (p/receiver-frame rx f 30)]
        (is (> (:base f) 1) "base skips the abandoned seqs")
        (is (> (:next rx2) 1) "receiver moved past abandoned seqs")))))

(deftest new-transfer-resets-receiver
  (let [a (random-bytes 10 1)
        b (random-bytes 10 2)
        {rx :receiver} (simulate a {})
        s (p/new-sender {:tid 999 :meta (meta-for b) :data b :now 0})
        rx (reduce #(p/receiver-frame %1 (p/decode-frame %2) 1) rx (p/sender-frames s))]
    (is (= 999 (:tid rx)))
    (is (not (:done? rx)) "only META+first chunk so far")))

(deftest stall-backoff
  (let [data (random-bytes 50000 1)
        s (-> (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0 :level 4})
              (p/sender-ack {:type :ack :tid 1 :next 1} 10)) ; a receiver exists
        t (+ 20 (p/stall-ms s))
        s (p/sender-tick s t)]
    (is (= 3 (:level s)) "stalled level 4 → dropped to 3")
    (is (= {:level 4 :fails 1 :until (+ t 2000)} (:ceiling s)) "level 4 and up off limits for 2 s")
    (is (= {:level 3 :fails 2 :until (+ t 4000)} (:ceiling (#'p/fail s 3 t)))
        "a lower failure lowers the ceiling and doubles the wait")))

(deftest hold-perturb-and-observe
  (let [s {:auto? true :hold 100 :hold-dir -1 :win-bytes 0 :last-goodput 0 :last-hold-change 0}
        step #(p/adapt-hold (assoc s :win-bytes %1 :last-goodput %2) 1000)]
    (is (= s (p/adapt-hold s 999)) "at most once a second")
    (is (= [80 -1] ((juxt :hold :hold-dir) (step 1500 1000))) "goodput up: keep going")
    (is (= [125 1] ((juxt :hold :hold-dir) (step 500 1000))) "goodput down: reverse")
    (is (= 60 (:hold (p/adapt-hold (assoc s :hold 60) 1000))) "clamped to the minimum")
    (is (= 0 (:win-bytes (step 1500 1000))) "window restarts")
    (is (= 100 (:hold (p/adapt-hold (assoc s :auto? false) 1000))) "manual mode keeps it")))

(deftest carousel
  (let [data (random-bytes 2000 4)
        s0 (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0
                          :level 3 :auto? false :hold 100})
        seq-at (fn [s] (:seq (first (:slots s))))
        ;; no acks at all: the single tile still moves on every `hold` ms
        states (reductions (fn [s t] (p/sender-tick s t)) s0 (range 0 2000 20))
        shown (distinct (map seq-at states))]
    (testing "frames rotate without waiting for acks"
      (is (> (count shown) 5))
      (is (= [0 1 2 3] (take 4 shown))))
    (testing "unacked frames come back once their ack is overdue"
      (is (some #(> (get-in % [:inflight 0 :shows]) 1) states)))
    (testing "an ack frees frames for good"
      (let [s (last states)
            s (p/sender-ack s (p/decode-frame (p/encode-ack 1 3 #{})) 2000)]
        (is (not-any? #(contains? (:inflight s) %) [0 1 2]))))))

(deftest level-probe
  (let [data (random-bytes 50000 2)
        s (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0 :level 3 :hold 100})
        ;; ack everything shown so far, quickly, until the sender probes up
        climb (fn [s now]
                (let [shown (keep :seq (:slots s))
                      next (inc (apply max 0 shown))]
                  (p/sender-tick (p/sender-ack s (p/decode-frame (p/encode-ack 1 next #{})) now)
                                 (+ now 10))))
        s (reduce climb s (range 50 2000 50))]
    (testing "climbs past the start level, with a probe in progress or done"
      (is (> (:level s) 3)))
    (testing "a probe nobody acks is reverted and counted as a failure"
      (let [fresh (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0
                                 :level 3 :hold 100})
            probing (-> fresh
                        (assoc :streak 1000)
                        (p/sender-ack (p/decode-frame (p/encode-ack 1 1 #{})) 50))
            level (:level probing)
            failed (p/sender-tick probing (+ 50 (p/probe-ms probing) 1))]
        (is (= 4 level))
        (is (:probe probing))
        (is (= (dec level) (:level failed)))
        (is (= level (get-in failed [:ceiling :level])))
        (is (nil? (:probe failed)))
        (testing "and it is not probed again until its retry time"
          (let [once #(set (keep (fn [[k v]] (when (= 1 (:shows v)) k)) (:inflight %)))
                ack #(p/sender-ack (assoc %1 :streak 1000)
                                   (p/decode-frame (p/encode-ack 1 0 (once %1))) %2)
                t (get-in failed [:ceiling :until])]
            (is (nil? (:probe (ack failed (dec t)))))
            (is (:probe (ack failed t)))))))))

(deftest climb-target
  (let [s {:level 3}
        top (dec (count p/ladder))]
    (is (= 4 (p/climb-target s 0)))
    (is (nil? (p/climb-target {:level top} 0)) "nothing above the top")
    (is (= 4 (p/climb-target (assoc s :ceiling {:level 5 :until 500}) 0)) "below the ceiling")
    (is (nil? (p/climb-target (assoc s :ceiling {:level 4 :until 500}) 0)) "at the ceiling")
    (is (= 4 (p/climb-target (assoc s :ceiling {:level 4 :until 500}) 500)) "until it expires")))

(deftest ceiling-lifts-on-success-at-it
  (let [data (random-bytes 5000 3)
        s (p/new-sender {:tid 1 :meta (meta-for data) :data data :now 0 :level 5})
        ack-all #(p/sender-ack % (p/decode-frame (p/encode-ack 1 (:next-seq %) #{})) 10)
        with (fn [probe ceiling] (assoc s :probe {:level probe :from 4 :since 0}
                                          :ceiling {:level ceiling :fails 1 :until 99999}))]
    (is (nil? (:ceiling (ack-all (with 5 5)))) "probe at the ceiling succeeded")
    (is (= 6 (get-in (ack-all (with 5 6)) [:ceiling :level])) "probe below it: ceiling stays")))

