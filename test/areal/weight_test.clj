(ns areal.weight-test
  "The weighting schemes, and how a caller brings their own."
  (:require [areal.core :as areal]
            [areal.helper :refer [close-to? rect source target wkt]]
            [areal.weight :as weight]
            [clojure.test :refer [deftest is testing]]))

(def ^:private cell (rect 0 0 10 10))

(deftest area-is-the-default
  (testing "naming it explicitly changes nothing, and areal.core re-exports the same value"
    (let [opts {:sources [(source (rect 5 0 15 10) {:population 1000})]
                :targets [(target cell)]
                :quantities {:population (areal/extensive :population)}}]
      (is (identical? weight/area areal/area))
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
