(ns app.node-test
  (:require [cljs.test :refer [deftest is]]
            [app.node :as node]
            [app.protocol :as p]))

(defn- meta-frame [tid] (p/encode-meta tid {:name "a.txt" :mime "" :size 10 :sha256 ""}))

(deftest cancelled-receive-ignores-that-transfer
  (let [n (node/create "x")]
    (node/on-scan! n [(meta-frame 7)] 1)
    (is (= :receiving (:role @n)))
    (node/reset-receiver! n)
    (node/on-scan! n [(meta-frame 7)] 1)
    (is (= :idle (:role @n)) "the sender may still be showing the cancelled transfer")
    (node/on-scan! n [(meta-frame 8)] 1)
    (is (= :receiving (:role @n)) "a new transfer is received")))
