(ns app.camera-test
  (:require [cljs.test :refer [deftest is]]
            [app.camera :as camera]))

(deftest idle-delay
  (is (= 0 (camera/idle-delay 0)))
  (is (= 0 (camera/idle-delay 2999)))
  (is (= 250 (camera/idle-delay 3000)))
  (is (= 250 (camera/idle-delay 60000))))
