(ns app.camera-test
  (:require [cljs.test :refer [deftest is]]
            [app.camera :as camera]))

(deftest idle-delay
  (is (= 0 (camera/idle-delay 0)))
  (is (= 0 (camera/idle-delay 2999)))
  (is (= 250 (camera/idle-delay 3000)))
  (is (= 250 (camera/idle-delay 60000))))

(deftest new-picture
  (is (camera/new-picture? [1.0 0] 1.1 5) "currentTime moved")
  (is (not (camera/new-picture? [1.0 0] 1.0 10)) "same frame")
  (is (camera/new-picture? [1.0 0] 1.0 40) "currentTime stuck (Safari): grab at ~30 fps anyway"))
