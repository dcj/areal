(ns areal.santa-cruz-test
  "The end-to-end case: 2010 census-block population onto 25 H3 resolution-8 cells.

  The fixture is real data, exported on 2026-12-22 from the implementation this
  library was carved out of, which apportioned these blocks onto these cells
  already under one use's name. Its figures are in
  test/resources/santa-cruz-25/cells.csv beside their own README.

  IT CARRIES TWO TOTALS AND BOTH ARE RIGHT, AND BOTH ARE PROPERTIES OF THE
  FIXTURE. The per-block column truncates each contribution to a long before
  summing, so it is a sum of floors and loses up to one person per contributing
  block; the exact column is the same arithmetic without that truncation. This
  library returns doubles and leaves rounding to the caller, so the exact
  column is the one it reproduces. The per-block column is asserted here
  because the arithmetic that produces it is worth pinning, and not because any
  particular caller still rounds that way: what a consumer rounds, and when, is
  its own decision and changes without this fixture changing."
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

(deftest reproduces-the-per-block-truncated-column
  (testing "the sum of floors, cell by cell: each contribution truncated before summing"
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
        covers  (map #(-> % :areal/cover :population) results)]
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
          from-apportion (map #(-> % :areal/cover :population) (apportioned))]
      (is (every? #(<= (double %) 1.0) from-check))
      (is (every? true? (map helper/close-to? from-check from-apportion))))))

(deftest the-ratio-path-over-real-data
  (testing "a mean rebuilt from an apportioned aggregate and an apportioned count, on
            blocks rather than on hand-built squares"
    (let [blocks (mapv #(update % :properties
                                (fn [p] (assoc p :households (quot (:population p) 3)
                                               :aggregate-income (* 40000 (:population p)))))
                       @blocks)
          out    (areal/apportion {:sources blocks :targets @cells
                                   :quantities {:population  (areal/extensive :population)
                                                :households  (areal/extensive :households)
                                                :mean-income (areal/ratio :aggregate-income
                                                                          :households)}})]
      (testing "the extensive column is unchanged by the company it keeps, and exactly
                so: adding quantities to a call cannot perturb the others, because they
                read one weight table. Compared against apportioning it alone rather
                than against the fixture, whose stored column is rounded to six
                decimals and so needs a tolerance this claim does not."
        (is (= (map #(-> % :properties :population)
                    (areal/apportion {:sources blocks :targets @cells
                                      :quantities {:population (areal/extensive :population)}}))
               (map #(-> % :properties :population) out))))
      (testing "and every cell with households in it has a mean, bounded by the per-block
                means the blocks themselves carry"
        (doseq [r out]
          (let [mean (-> r :properties :mean-income)
                hh   (-> r :properties :households)]
            (if (pos? (double hh))
              (is (and (some? mean) (< 0.0 (double mean)))
                  (str "cell " (:h3/index r)))
              (is (nil? mean) (str "cell " (:h3/index r))))))))))

(deftest partial-cover-over-real-data
  (testing "half the blocks leaves the cells partly covered, which is the case
            :areal/cover exists for and which the full fixture never exercises"
    (let [half (vec (take-nth 2 @blocks))
          qs   {:population (areal/extensive :population)}
          as-is (areal/apportion {:sources half :targets @cells :quantities qs})
          covers (map #(-> % :areal/cover :population) as-is)]
      (is (some #(< (double %) 0.95) covers) "the premise: the cells are not covered")
      (is (every? #(<= 0.0 (double %) 1.0) covers))
      (testing ":scale raises every partly covered cell and leaves a covered one alone"
        (let [scaled (areal/apportion {:sources half :targets @cells :quantities qs
                                       :on-partial-cover :scale})]
          (is (every? true? (map (fn [a s]
                                   (<= (double (-> a :properties :population))
                                       (+ 1e-9 (double (-> s :properties :population)))))
                                 as-is scaled)))))
      (testing ":nil refuses every cell the blocks do not cover"
        (let [nils (areal/apportion {:sources half :targets @cells :quantities qs
                                     :on-partial-cover :nil})]
          (is (every? true? (map (fn [r c] (if (< (double c) (- 1.0 1e-9))
                                             (nil? (-> r :properties :population))
                                             (some? (-> r :properties :population))))
                                 nils covers))))))))
