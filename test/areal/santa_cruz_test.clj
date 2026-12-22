(ns areal.santa-cruz-test
  "The end-to-end case: 2010 census-block population onto 25 H3 resolution-8 cells.

  The fixture is real data, exported from geo-grid on 2026-12-22, and it is the
  carve-out's evidence: geo-grid apportions these blocks onto these cells
  already, under another name, and the figures it measured are in
  test/resources/santa-cruz-25/cells.csv beside its own README.

  IT CARRIES TWO TOTALS AND BOTH ARE RIGHT. geo-grid truncates each block's
  contribution to a long before summing, so its figure is the sum of floors and
  loses up to one person per contributing block. This library returns doubles
  and leaves rounding to the caller, so the column it has to reproduce is the
  exact one; the truncated column is reproduced by applying geo-grid's own
  truncation to this library's per-source contributions, which is the shape the
  adapter has to take if the swap is to be provably identical."
  (:require [areal.check :as check]
            [areal.core :as areal]
            [areal.geometry :as geom]
            [areal.helper :as helper]
            [clojure.test :refer [deftest is testing]]))

(defn- band-spanning-ten-degrees
  "A feature tall enough to make `planar-area-warning` report, so the test can read
  its default tolerance off the report rather than restate the number."
  []
  {:geometry (helper/rect -122.0 35.0 -121.0 45.0)})

(def ^:private blocks (delay (helper/santa-cruz-blocks)))
(def ^:private cells (delay (helper/santa-cruz-cells)))

(defn- apportioned []
  (areal/apportion {:sources @blocks
                    :targets @cells
                    :quantities {:population (areal/extensive :population)}}))

(deftest the-fixture-is-what-its-readme-says
  (is (seq @blocks))
  (is (seq @cells))
  (testing "every block carries a population and a geometry with area"
    (is (every? #(number? (-> % :properties :population)) @blocks))
    (is (every? #(pos? (geom/area (:geometry %))) @blocks)))
  (testing "and the per-cell figures sum to the totals the README records"
    (is (= 12583 (reduce + (map :expected-truncated @cells))))
    (is (helper/close-to? (reduce + (map :expected-exact @cells)) 12706.899846 1e-6))))

(deftest reproduces-the-exact-figure-for-every-cell
  (doseq [[cell result] (map vector @cells (apportioned))]
    (testing (str "cell " (:h3/index cell))
      (is (helper/close-to? (-> result :properties :population) (:expected-exact cell) 5e-7)))))

(deftest reproduces-geo-grids-figure-under-geo-grids-own-rounding
  (testing "the sum of floors, which is what geo-grid computes, cell by cell"
    (doseq [cell @cells]
      (let [g (:geometry cell)
            truncated (reduce (fn [acc source]
                                (let [clipped (geom/clip g (:geometry source))]
                                  (if (nil? clipped)
                                    acc
                                    (+ acc (long (* (-> source :properties :population)
                                                    (/ (geom/area clipped)
                                                       (geom/area (:geometry source)))))))))
                              0
                              @blocks)]
        (is (= (:expected-truncated cell) truncated)
            (str "cell " (:h3/index cell))))))
  (testing "and it is strictly the smaller of the two, because flooring only ever loses"
    (is (< (reduce + (map :expected-truncated @cells))
           (reduce + (map :expected-exact @cells))))))

(deftest the-index-finds-the-same-answer-the-naive-form-does
  (testing "356 blocks against 25 cells, with and without the STRtree"
    (is (every? true? (map helper/close-to?
                           (map #(-> % :properties :population) (apportioned))
                           (helper/naive-extensive @blocks @cells :population))))))

(deftest every-result-carries-the-cover-it-was-computed-from
  (let [results (apportioned)
        covers  (map :areal/cover results)]
    (is (= (count @cells) (count covers)))
    (is (every? #(<= 0.0 (double %) 1.0) covers)
        "a fraction, clamped, because the union cannot exceed the target")
    (testing "these blocks cover their cells, so no value here is the 0.0 that means
              nothing is known"
      (is (every? #(> (double %) 0.999) covers))
      (is (every? pos? (map #(-> % :properties :population) results))))
    (testing "and :scale therefore changes nothing, since there is nothing uncovered
              to extrapolate over"
      (is (every? true?
                  (map helper/close-to?
                       (map #(-> % :properties :population) (areal/apportion {:sources @blocks :targets @cells
                                                     :quantities {:population (areal/extensive :population)}
                                                     :on-partial-cover :scale}))
                       (map #(-> % :properties :population) results)))))))

(deftest the-blocks-partition-their-ground-and-carry-no-degenerate-geometry
  (testing "census blocks do not overlap each other, which is why a sum would have done
            for cover and why the union costs nothing here but correctness elsewhere"
    (is (= [] (check/overlapping-sources @blocks))))
  (is (= [] (check/degenerate-sources @blocks))))

(deftest planar-areas-are-safe-over-a-county
  (testing "blocks and cells this small carry a planar-area error orders below anything
            that matters, which is the case the warning has to stay quiet on"
    (is (nil? (check/planar-area-warning @blocks)))
    (is (nil? (check/planar-area-warning @cells)))
    (is (< (apply max (map #(check/planar-error-bound (:geometry %)) @blocks))
           (:areal.check/tolerance (check/planar-area-warning [(band-spanning-ten-degrees)])))
        "every block's bound is under the tolerance the warning defaults to")))

(deftest check-cover-and-apportions-cover-are-the-same-figure
  (testing "two code paths computed this before a review found they disagreed, with
            check/cover reporting above 1.0 on cells apportion clamped"
    (let [from-check (check/cover @blocks @cells)
          from-apportion (map :areal/cover (apportioned))]
      (is (every? #(<= (double %) 1.0) from-check))
      (is (every? true? (map helper/close-to? from-check from-apportion))))))
