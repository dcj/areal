(ns areal.check-test
  "The diagnostics, and the arithmetic behind the planar-area bound."
  (:require [areal.check :as check]
            [areal.helper :refer [close-to? rect source target wkt]]
            [clojure.test :refer [deftest is testing]]))

(defn- band
  "Returns a one-degree-wide feature spanning latitudes Y0 to Y1."
  [y0 y1]
  (target (rect -122.0 y0 -121.0 y1)))

;; ---------------------------------------------------------------------------
;; Planar areas

(defn- spherical-share
  "Returns the true share of a latitude band [Y0 Y1] held by its sub-band [YA YB],
  by integrating cos(latitude) exactly, since the integral of cos is sin."
  [y0 y1 ya yb]
  (let [arc (fn [a b] (- (Math/sin (Math/toRadians b)) (Math/sin (Math/toRadians a))))]
    (/ (arc ya yb) (arc y0 y1))))

(deftest the-planar-bound-bounds-the-real-error
  (testing "no sub-band of a source is further from its planar share than the bound says"
    (doseq [[phi span] [[37.0 0.003] [37.0 1.0] [40.0 10.0] [60.0 10.0]
                        [70.0 5.0] [0.0 10.0] [-5.0 20.0] [80.0 15.0]]
            fraction   [0.01 0.1 0.5 0.9]
            end        [:top :bottom]]
      (let [y0     (- phi (/ span 2.0))
            y1     (+ phi (/ span 2.0))
            [ya yb] (if (= :top end)
                      [(- y1 (* span fraction)) y1]
                      [y0 (+ y0 (* span fraction))])
            planar fraction
            truth  (spherical-share y0 y1 ya yb)
            error  (abs (/ (- planar truth) planar))
            bound  (check/planar-error-bound (:geometry (band y0 y1)))]
        (is (<= error (+ bound 1e-12))
            (format "phi %s, span %s, %s %s of it: error %s over bound %s"
                    phi span (name end) fraction error bound))))))

(deftest the-bound-grows-with-the-span-and-with-the-latitude
  (is (close-to? (check/planar-error-bound (:geometry (band 0.0 0.0))) 0.0))
  (let [block  (check/planar-error-bound (:geometry (band 36.9741 36.9771)))
        county (check/planar-error-bound (:geometry (band 36.5 37.5)))
        states (check/planar-error-bound (:geometry (band 35.0 45.0)))]
    (is (< block county states))
    (testing "a block is orders inside anything that matters and a county is under a
              percent, which is where the one-percent default falls"
      (is (< block 1e-4))
      (is (< county 0.01))
      (is (> states 0.01)))
    (testing "the same span further from the equator is worse"
      (is (> (check/planar-error-bound (:geometry (band 59.5 60.5))) county)))))

(deftest the-warning-is-quiet-over-a-county-and-fires-over-states
  (is (nil? (check/planar-area-warning [(band 36.5 37.5)])))
  (is (nil? (check/planar-area-warning (map #(band % (+ % 0.01)) (range 25.0 49.0 0.5))))
      "many small polygons spread over the continent: each carries its own small error")
  (let [report (check/planar-area-warning [(band 36.9741 36.9771) (band 35.0 45.0)])]
    (is (some? report))
    (is (= :planar-area (:areal.check/kind report)))
    (is (= 1 (:areal.check/over report)) "only the tall one is over tolerance")
    (is (= 1 (-> report :areal.check/worst :index)))
    (is (re-find #"index 1" (:areal.check/message report))))
  (testing "a tighter tolerance brings the county in"
    (is (some? (check/planar-area-warning [(band 36.5 37.5)] {:tolerance 1e-4})))))

;; ---------------------------------------------------------------------------
;; Cover

(deftest cover-reports-what-the-sources-reach
  (let [cell (target (rect 0 0 10 10))]
    (is (= [1.0] (check/cover [(source (rect 0 0 10 10) {})] [cell])))
    (is (= [0.0] (check/cover [(source (rect 50 50 60 60) {})] [cell])))
    (is (close-to? (first (check/cover [(source (rect 0 0 5 10) {})] [cell])) 0.5))
    (is (= [0.0] (check/cover [] [cell])))))

(deftest cover-cannot-exceed-one-when-sources-overlap
  (testing "the sum of the overlaps would read 1.15 here and stop :nil from ever firing"
    (let [cell    (target (rect 0 0 10 10))
          sources [(source (rect 0 0 10 6) {}) (source (rect 0 4.5 10 10) {})]
          summed  (/ (+ 60.0 55.0) 100.0)]
      (is (> summed 1.0) "the premise")
      (is (close-to? (first (check/cover sources [cell])) 1.0)))))

(deftest cover-is-a-transducer-without-targets
  (let [sources [(source (rect 0 0 5 10) {})]
        targets [(target (rect 0 0 10 10)) (target (rect 50 50 60 60))]]
    (is (= (check/cover sources targets)
           (into [] (check/cover sources) targets)))))

;; ---------------------------------------------------------------------------
;; Sources that cannot carry a weight

(deftest finds-the-sources-with-no-area
  (let [found (check/degenerate-sources [(source (rect 0 0 1 1) {})
                                         (source (wkt "POINT (5 5)") {})
                                         (source (wkt "LINESTRING (0 0, 1 1)") {})
                                         (source (wkt "POLYGON EMPTY") {})])]
    (is (= [1 2 3] (mapv :index found)))
    (is (= ["Point" "LineString" "Polygon"] (mapv :geometry-type found)))
    (is (= [false false true] (mapv :empty? found))))
  (is (= [] (check/degenerate-sources [(source (rect 0 0 1 1) {})]))))

(deftest finds-the-sources-that-overlap-each-other
  (testing "a census geography partitions its parent, so this is empty for one"
    (is (= [] (check/overlapping-sources
               (vec (for [x (range 0 50 10)] (source (rect x 0 (+ x 10) 10) {})))))))
  (testing "and a shared boundary alone is not an overlap"
    (is (= [] (check/overlapping-sources [(source (rect 0 0 5 10) {})
                                          (source (rect 5 0 10 10) {})]))))
  (testing "overlapping sources double-count their quantity, so they are named in pairs"
    (is (= [[0 2] [1 2]]
           (check/overlapping-sources [(source (rect 1 1 3 3) {})
                                       (source (rect 5 5 9 9) {})
                                       (source (rect 2 2 6 6) {})])))))

(deftest cover-is-computed-where-an-intersection-is-really-taken
  (testing "a source the target covers goes through clip's fast path, which returns the
            source object itself, so a whole-source case compares an area with itself
            and would pass whatever the arithmetic was"
    (let [cell (target (rect 0 0 10 10))
          ;; the source is NOT covered by the target, so an intersection is computed
          straddling [(source (rect -5 -5 5 5) {}) (source (rect 5 5 15 15) {})]]
      (is (close-to? (first (check/cover straddling [cell])) 0.5)))))

(deftest finds-the-sources-an-ancillary-measures-nothing-in
  (let [two  [(source (rect 0 0 5 10) {}) (source (rect 5 0 10 10) {})]
        land [{:geometry (rect 0 0 2 10)}]]
    (is (= [1] (check/empty-ancillary-sources two land)))
    (is (= [] (check/empty-ancillary-sources two [{:geometry (rect 0 0 10 10)}])))
    (testing "the measure has to be the one dasymetric will be given: a road network
              measures zero by area over every source there is"
      (let [road [{:geometry (wkt "LINESTRING (1 1, 1 9)")}]]
        (is (= [0 1] (check/empty-ancillary-sources two road)))
        (is (= [1] (check/empty-ancillary-sources two road {:measure :length})))))))
