(ns areal.weight-test
  "The weighting schemes, and how a caller brings their own."
  (:require [areal.core :as areal]
            [areal.geometry :as geom]
            [areal.helper :refer [close-to? rect source target wkt]]
            [areal.weight :as weight]
            [clojure.test :refer [deftest is testing]]))

(def ^:private cell (rect 0 0 10 10))

(deftest area-is-the-default
  (testing "naming it explicitly changes nothing, and areal.core re-exports the same value"
    (let [opts {:sources [(source (rect 5 0 15 10) {:population 1000})]
                :targets [(target cell)]
                :quantities {:population (areal/extensive :population)}}]
      (is (= weight/area areal/area))
      (is (= (areal/apportion opts)
             (areal/apportion (assoc opts :weight weight/area))
             (areal/apportion (assoc opts :weight areal/area)))))))

(deftest by-takes-a-function-of-the-two-maps
  (testing "it reads whatever the caller put on them, not only the geometry"
    (is (close-to? (-> (areal/apportion
                        {:sources [(source (rect 5 0 15 10) {:population 1000 :share 0.25})]
                         :targets [(target cell)]
                         :quantities {:population (areal/extensive :population)}
                         :weight (areal/by (fn [s _t] (-> s :properties :share)))})
                       first :properties :population)
                   250.0))))

(deftest by-refuses-something-that-is-not-a-function
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes a function"
                        (areal/apportion {:sources [(source cell {:population 1})]
                                          :targets [(target cell)]
                                          :quantities {:population (areal/extensive :population)}
                                          :weight (areal/by 0.5)}))))

(deftest refuses-a-weight-that-is-not-one
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a weight"
                        (areal/apportion {:sources [(source cell {:population 1})]
                                          :targets [(target cell)]
                                          :quantities {:population (areal/extensive :population)}
                                          :weight {:my/kind :invented}}))))

(deftest a-caller-extends-weighting-through-metadata
  (testing "the scheme does its setup once, when the weight is prepared, rather than
            once per overlap"
    (let [preparations (atom 0)
          halve (with-meta {:my/kind :halve}
                  {`weight/-prepare (fn [_weight _sources]
                                      (swap! preparations inc)
                                      (fn [_s _t _clipped] 0.5))})
          out (areal/apportion {:sources [(source (rect 1 1 3 3) {:population 1000})
                                          (source (rect 5 5 9 9) {:population 1000})]
                                :targets [(target cell) (target cell)]
                                :quantities {:population (areal/extensive :population)}
                                :weight halve})]
      (is (= [1000.0 1000.0] (mapv #(-> % :properties :population) out)))
      (is (= 1 @preparations)
          "prepared once for the whole run, not once per target or per overlap")))
  (testing "satisfies? answers false for a metadata extension, which is why prepare
            looks in the metadata itself"
    (is (not (satisfies? weight/Weighting (with-meta {} {`weight/-prepare identity}))))))

(deftest a-source-with-no-area-cannot-apportion-by-area
  (doseq [[label geometry] [["a point" (wkt "POINT (5 5)")]
                            ["a line"  (wkt "LINESTRING (0 0, 10 10)")]]]
    (testing label
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"zero area"
                            (areal/apportion {:sources [(source geometry {:population 10})]
                                              :targets [(target cell)]
                                              :quantities {:population (areal/extensive :population)}}))))))

(deftest weighting-extends-by-type-as-well-as-by-metadata
  (let [opts {:sources [(source (rect 0 0 10 10) {:population 100})]
              :targets [(target cell)]
              :quantities {:population (areal/extensive :population)}}
        half (fn [_weight _sources] (fn [_s _t _clipped] 0.5))]
    (testing "reify, which satisfies? reports true for"
      (let [r (reify weight/Weighting (-prepare [w s] (half w s)))]
        (is (satisfies? weight/Weighting r))
        (is (close-to? (-> (areal/apportion (assoc opts :weight r)) first :properties :population) 50.0))))
    (testing "and metadata, which it reports false for"
      (let [m (with-meta {:my/kind :halve} {`weight/-prepare half})]
        (is (not (satisfies? weight/Weighting m)))
        (is (close-to? (-> (areal/apportion (assoc opts :weight m)) first :properties :population) 50.0))
        (testing "surviving an assoc, since Clojure's own functions preserve metadata"
          (is (close-to? (-> (areal/apportion (assoc opts :weight (assoc m :my/extra true)))
                              first :properties :population)
                         50.0)))))))

;; ---------------------------------------------------------------------------
;; Dasymetric

(def ^:private tract [(source (rect 0 0 10 10) {:population 1000})])
(def ^:private halves [(target (rect 0 0 5 10)) (target (rect 5 0 10 10))])

(defn- halved
  "Returns the population the two halves of the tract receive under WEIGHT."
  [weight]
  (mapv #(-> % :properties :population)
        (areal/apportion {:sources tract :targets halves
                          :quantities {:population (areal/extensive :population)}
                          :weight weight})))

(deftest dasymetric-puts-the-quantity-where-the-ancillary-is
  (testing "area weighting spreads a tract's population evenly, which puts 500 people
            in a half that the ancillary says is empty"
    (is (= [500.0 500.0] (halved weight/area))))
  (testing "a polygon ancillary, measured by area: a town in the eastern fifth"
    (is (= [0.0 1000.0] (halved (weight/dasymetric [{:geometry (rect 8 0 10 10)}])))))
  (testing "a line ancillary, measured by length: a road wholly in the east"
    (is (= [0.0 1000.0]
           (halved (weight/dasymetric [{:geometry (wkt "LINESTRING (6 5, 10 5)")}]
                                      {:measure :length})))))
  (testing "a point ancillary, measured by count: one building west, three east"
    (is (= [250.0 750.0]
           (halved (weight/dasymetric (mapv #(hash-map :geometry (wkt %))
                                            ["POINT (1 1)" "POINT (7 7)"
                                             "POINT (8 2)" "POINT (9 9)"])
                                      {:measure :count})))))
  (testing "a function, for an ancillary none of the three fit"
    (is (= [0.0 1000.0]
           (halved (weight/dasymetric [{:geometry (rect 8 0 10 10)}]
                                      {:measure (fn [clipped]
                                                  (reduce + 0.0 (map #(if % 1.0 0.0) clipped)))}))))))

(deftest the-measure-has-to-match-what-the-ancillary-is
  (testing "a road measured by area is zero everywhere, which is not a weighting but a
            refusal waiting to happen"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"ancillary measures zero"
         (halved (weight/dasymetric [{:geometry (wkt "LINESTRING (6 5, 10 5)")}])))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":measure is"
                        (halved (weight/dasymetric [{:geometry (rect 8 0 10 10)}]
                                                   {:measure :volume})))))

(deftest an-ancillary-that-finds-nothing-in-a-source-has-two-answers
  (let [two  [(source (rect 0 0 5 10) {:population 400})
              (source (rect 5 0 10 10) {:population 600})]
        land [{:geometry (rect 0 0 2 10)}]
        cell [(target (rect 0 0 10 10))]
        run  (fn [weight] (-> (areal/apportion {:sources two :targets cell
                                                :quantities {:population (areal/extensive :population)}
                                                :weight weight})
                              first :properties :population))]
    (testing "refusing is the default, and it names the source rather than losing it"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (run (weight/dasymetric land))))]
        (is (= :empty-ancillary-source (:areal/kind (ex-data e))))
        (is (= 1 (:areal/source-index (ex-data e))))
        (is (re-find #"empty-ancillary-sources" (ex-message e))
            "the message names the function that finds them all at once")))
    (testing ":area keeps the run going by weighting that source by area alone"
      (is (close-to? (run (weight/dasymetric land {:on-empty-source :area})) 1000.0)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":on-empty-source is"
                          (run (weight/dasymetric land {:on-empty-source :shrug}))))))

(deftest the-source-denominator-is-measured-once-per-source
  (testing "it does not depend on the target, so measuring it per overlap would repeat
            it once for every target the source meets"
    (let [calls   (atom 0)
          counting (fn [clipped] (swap! calls inc)
                     (reduce + 0.0 (map #(if % (geom/area %) 0.0) clipped)))
          two     [(source (rect 0 0 5 10) {:population 400})
                   (source (rect 5 0 10 10) {:population 600})]
          targets (vec (for [i (range 10)] (target (rect i 0 (inc i) 10))))]
      (areal/apportion {:sources two :targets targets
                        :quantities {:population (areal/extensive :population)}
                        :weight (weight/dasymetric [{:geometry (rect 0 0 10 10)}]
                                                   {:measure counting})})
      (testing "ten overlaps, so ten clip measurements and two source measurements"
        (is (= 12 @calls))))))
