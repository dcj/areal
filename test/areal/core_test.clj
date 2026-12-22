(ns areal.core-test
  "The arithmetic, and what the library refuses to do."
  (:require [areal.core :as areal]
            [areal.helper :as helper :refer [close-to? rect source target wkt]]
            [clojure.test :refer [deftest is testing]]))

;; A square cell of area 100 at the origin, standing in for an H3 hexagon.
(def ^:private cell (rect 0 0 10 10))

(defn- apportioned
  "Returns the one value SOURCES apportion onto `cell` under OPTS.

  Reads it back under whichever key OPTS's `:quantities` named, so a test says
  what it is apportioning and not where the answer lands."
  [sources & {:as opts}]
  (let [opts (merge {:sources sources
                     :targets [(target cell)]
                     :quantities {:population (areal/extensive :population)}}
                    opts)]
    (-> (areal/apportion opts) first :properties (get (key (first (:quantities opts)))))))

(defn- sole
  "Returns the one apportioned value on RESULT, where the call named one quantity.

  Reads whichever key it landed under, so a test states what it apportions and
  not where the answer goes."
  [result]
  (let [vs (vals (:properties result))]
    (assert (= 1 (count vs)) "sole is for a call naming exactly one quantity")
    (first vs)))

;; ---------------------------------------------------------------------------
;; The hand-computed overlaps

(def ^:private overlap-cases
  "Squares whose share of the cell is arithmetic rather than opinion.

  THE LAST TWO ARE THE DISCRIMINATING PAIR. An implementation that divides the
  intersection by the TARGET's area instead of the SOURCE's passes the first
  five and fails only these, which is how the bug was found in the
  implementation this library was carved out of. Keep them, and keep a source
  larger than the target among them."
  [["wholly inside the cell"    (rect 2 2 4 4)      1.0]
   ["wholly outside the cell"   (rect 20 20 22 22)  0.0]
   ["half inside"               (rect 5 0 15 10)    0.5]
   ["a tenth inside"            (rect 9 0 19 10)    0.1]
   ["nine tenths inside"        (rect 1 0 11 10)    0.9]
   ["twice the cell, half in"   (rect 0 0 20 10)    0.5]
   ["ten times the cell, a tenth in" (rect 0 0 100 10) 0.1]])

(deftest apportions-each-hand-computed-overlap
  (doseq [[label geometry share] overlap-cases]
    (testing label
      (is (close-to? (apportioned [(source geometry {:population 1000})])
                     (* 1000.0 (double share)))))))

(deftest a-target-holding-two-whole-sources-sums-them
  (testing "the weight is the source's own area fraction, so two whole sources add"
    (is (close-to? (apportioned [(source (rect 1 1 3 3) {:population 100})
                                 (source (rect 5 5 9 9) {:population 300})])
                   400.0))
    (testing "and the area-weighted mean of the two, which target-side normalization
              would give, is not the answer"
      (is (not (close-to? (apportioned [(source (rect 1 1 3 3) {:population 100})
                                        (source (rect 5 5 9 9) {:population 300})])
                          250.0))))))

(deftest preserves-the-total-where-the-targets-partition-the-sources
  (testing "every source fully covered, no target overlapping another: the apportioned
            total equals the published total"
    (let [sources (for [x (range 0 100 10) y (range 0 100 10)]
                    (source (rect x y (+ x 10) (+ y 10))
                            {:population (+ (* 7 x) y 1)}))
          targets (for [x (range 0 100 25) y (range 0 100 25)]
                    (target (rect x y (+ x 25) (+ y 25))))
          published (reduce + (map #(-> % :properties :population) sources))
          moved     (reduce + (map #(-> % :properties :population) (areal/apportion
                                           {:sources (vec sources)
                                            :targets (vec targets)
                                            :quantities {:population (areal/extensive :population)}})))]
      (is (pos? published))
      (is (close-to? moved published (* 1e-9 published))))))

;; ---------------------------------------------------------------------------
;; The kinds

(deftest rebuilds-a-mean-from-an-apportioned-aggregate-and-count
  (let [sources [(source (rect 0 0 10 5) {:income 600000 :households 10})
                 (source (rect 0 5 10 10) {:income 1200000 :households 100})]]
    (testing "both parts apportioned whole, so the mean is the mean of the whole"
      (is (close-to? (apportioned sources :quantities {:ratio (areal/ratio :income :households)})
                     (/ (+ 600000.0 1200000.0) (+ 10.0 100.0)))))
    (testing "half of each, which is a denominator-weighted mean of the two source means
              and not an area-weighted one"
      (let [half (apportioned [(source (rect 0 0 20 10) {:income 600000 :households 10})
                               (source (rect 0 0 20 10) {:income 1200000 :households 100})]
                              :quantities {:ratio (areal/ratio :income :households)})]
        (is (close-to? half (/ (+ 300000.0 600000.0) (+ 5.0 50.0))))
        (is (not (close-to? half (/ (+ (/ 600000.0 10) (/ 1200000.0 100)) 2.0))))))))

(deftest a-ratio-with-nothing-under-it-is-nil-rather-than-nan
  (testing "a zero denominator is published data, not a programmer error"
    (is (nil? (apportioned [(source (rect 0 0 10 10) {:income 0 :households 0})]
                           :quantities {:ratio (areal/ratio :income :households)}))))
  (testing "and so is a target no source reaches"
    (is (nil? (apportioned [(source (rect 50 50 60 60) {:income 5 :households 5})]
                           :quantities {:ratio (areal/ratio :income :households)})))))

(deftest a-median-refuses-and-names-itself
  (let [e (is (thrown? clojure.lang.ExceptionInfo
                       (apportioned [(source (rect 0 0 10 10) {:median-income 72000})]
                                    :quantities {:median-income (areal/non-apportionable :median-income)})))]
    (is (re-find #":median-income" (ex-message e)))
    (is (= :non-apportionable (:areal/kind (ex-data e))))
    (is (= :median-income (:areal/key (ex-data e))))))

(deftest refuses-a-quantity-that-is-not-one
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a quantity"
                        (apportioned [(source (rect 0 0 10 10) {:population 1})]
                                     :quantities {:population :population}))))

;; ---------------------------------------------------------------------------
;; Partial cover

(def ^:private half-covering
  "One source over the left half of the cell, holding 400 people."
  [(source (rect 0 0 5 10) {:population 400})])

(deftest partial-cover-answers-three-ways
  (testing ":as-is returns what the covered part holds"
    (is (close-to? (apportioned half-covering :on-partial-cover :as-is) 400.0)))
  (testing ":scale extends the covered part's density over the whole target"
    (is (close-to? (apportioned half-covering :on-partial-cover :scale) 800.0)))
  (testing ":nil refuses to put a number on a target it cannot see all of"
    (is (nil? (apportioned half-covering :on-partial-cover :nil))))
  (testing ":nil still answers where the cover is complete"
    (is (close-to? (apportioned [(source (rect 0 0 10 10) {:population 400})]
                                :on-partial-cover :nil)
                   400.0))))

(deftest scaling-cancels-for-a-ratio
  (let [sources [(source (rect 0 0 5 10) {:income 600000 :households 40})]
        ratio   (areal/ratio :income :households)]
    (is (close-to? (apportioned sources :quantities {:ratio ratio} :on-partial-cover :scale)
                   (apportioned sources :quantities {:ratio ratio} :on-partial-cover :as-is)))))

(deftest a-target-no-source-reaches
  (let [far [(source (rect 50 50 60 60) {:population 400})]]
    (testing ":as-is calls it zero, which areal.check/cover is how to tell from empty"
      (is (close-to? (apportioned far :on-partial-cover :as-is) 0.0)))
    (testing "and the other two will not, because there is nothing to scale from"
      (is (nil? (apportioned far :on-partial-cover :scale)))
      (is (nil? (apportioned far :on-partial-cover :nil))))))

(deftest refuses-an-on-partial-cover-it-does-not-have
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":as-is, :scale or :nil"
                        (apportioned half-covering :on-partial-cover :scale-up))))

;; ---------------------------------------------------------------------------
;; Slivers, and the small target a weight threshold would have eaten

(deftest drops-a-floating-point-sliver
  (testing "two blocks whose shared boundary differs in the last bits of a double"
    (let [x    -122.0298765
          y     36.9741234
          d      0.003
          xe    (+ x d)
          west (source (rect x y xe (+ y d)) {:population 100})
          east (target (rect (- xe (* 3 (Math/ulp xe))) y (+ x d d) (+ y d)))]
      (is (close-to? (sole (first (areal/apportion
                                     {:sources [west] :targets [east]
                                      :quantities {:population (areal/extensive :population)}})))
                     0.0))))
  (testing "and an exactly shared boundary intersects in a line with no area at all,
            so nothing needs dropping there"
    (let [x -122.0298765, y 36.9741234, d 0.003]
      (is (close-to? (sole (first (areal/apportion
                                     {:sources [(source (rect x y (+ x d) (+ y d))
                                                        {:population 100})]
                                      :targets [(target (rect (+ x d) y (+ x d d) (+ y d)))]
                                      :quantities {:population (areal/extensive :population)}})))
                     0.0))))
  (testing "a disagreement of eleven micrometers is data, not noise, and is kept"
    (let [x -122.0298765, y 36.9741234, d 0.003]
      (is (pos? (sole (first (areal/apportion
                                {:sources [(source (rect x y (+ x d) (+ y d))
                                                   {:population 100})]
                                 :targets [(target (rect (- (+ x d) 1e-10) y (+ x d d) (+ y d)))]
                                 :quantities {:population (areal/extensive :population)}}))))))))

(deftest keeps-a-small-target-lying-inside-a-large-source
  (testing "its weight is tiny and exactly right, and a threshold on the weight rather
            than on the overlap would have discarded it"
    (let [state (source (rect -124 35 -114 45) {:population 39000000})
          small (target (rect -120 40 -119.99974 40.00026))
          share (/ (.getArea (:geometry small)) (.getArea (:geometry state)))]
      (is (< share 1e-9) "the premise: this weight is below the old default")
      (is (close-to? (sole (first (areal/apportion
                                     {:sources [state] :targets [small]
                                      :quantities {:population (areal/extensive :population)}})))
                     (* 39000000.0 share))))))

;; ---------------------------------------------------------------------------
;; What comes back

(deftest returns-targets-in-order-carrying-everything-they-had
  (let [targets [(assoc (target (rect 0 0 5 5)) :id :a :note "kept")
                 (assoc (target (rect 5 5 10 10)) :id :b)
                 (assoc (target (rect 50 50 55 55)) :id :c)]
        out     (areal/apportion {:sources [(source cell {:population 100})]
                                  :targets targets
                                  :quantities {:population (areal/extensive :population)}})]
    (is (= [:a :b :c] (mapv :id out)))
    (is (= "kept" (:note (first out))))
    (is (every? #(contains? (:properties %) :population) out))))

(deftest refuses-a-property-it-cannot-read
  (testing "a missing property is not zero, because a gap in the data and nobody living
            there are different claims"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"carries no :population"
                          (apportioned [(source (rect 0 0 10 10) {:households 4})]))))
  (testing "and neither is a nil one, which is the join gap the carve-out source relied
            on an NPE to report"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a number"
                          (apportioned [(source (rect 0 0 10 10) {:population nil})]))))
  (testing "nor a string, which is how census population arrives before coercion"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a number"
                          (apportioned [(source (rect 0 0 10 10) {:population "26"})])))))

(deftest refuses-a-map-that-is-not-a-feature
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"source 1 has no :geometry"
                        (apportioned [(source (rect 0 0 1 1) {:population 1})
                                      {:properties {:population 2}}])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a JTS Geometry"
                        (apportioned [{:geometry "POLYGON ((0 0, 1 0, 1 1, 0 0))"
                                       :properties {:population 1}}]))))

;; ---------------------------------------------------------------------------
;; The transducer, and the index

(deftest without-targets-it-is-a-transducer-over-them
  (let [sources [(source (rect 1 1 3 3) {:population 100})
                 (source (rect 5 5 9 9) {:population 300})]
        opts    {:sources sources :quantities {:population (areal/extensive :population)}}
        targets [(target cell) (target (rect 0 0 5 5)) (target (rect 50 50 60 60))]
        xf      (areal/apportion opts)]
    (testing "it gives what the eager call gives"
      (is (= (areal/apportion (assoc opts :targets targets))
             (into [] xf targets))))
    (testing "and the index it closes over serves more than one reduction"
      (is (= (into [] xf targets) (into [] xf targets))))
    (testing "and it composes, so a total needs no intermediate vector"
      (is (close-to? (transduce (comp xf (map #(-> % :properties :population))) + 0.0 targets) 500.0)))))

(deftest the-index-finds-the-same-answer-the-naive-form-does
  (let [sources (vec (for [x (range 0 50 3) y (range 0 50 3)]
                       (source (rect x y (+ x 4) (+ y 4)) {:population (+ x y 1)})))
        targets (vec (for [x (range 0 50 7) y (range 0 50 7)]
                       (target (rect x y (+ x 7) (+ y 7)))))
        indexed (mapv #(-> % :properties :population) (areal/apportion {:sources sources :targets targets
                                               :quantities {:population (areal/extensive :population)}}))
        naive   (helper/naive-extensive sources targets :population)]
    (is (= (count targets) (count indexed)))
    (is (every? true? (map close-to? indexed naive)))
    (testing "the sources deliberately overlap each other here, so this also pins that
              the index does not silently deduplicate them"
      (is (pos? (reduce + naive))))))

(deftest reads-a-multipolygon-source
  (testing "census blocks arrive as MultiPolygon, not Polygon"
    (is (close-to? (apportioned
                    [(source (wkt (str "MULTIPOLYGON (((0 0, 5 0, 5 10, 0 10, 0 0)),"
                                       " ((20 0, 25 0, 25 10, 20 10, 20 0)))"))
                             {:population 200})])
                   100.0))))

;; ---------------------------------------------------------------------------
;; Things that reached a wrong answer before a review found them

(deftest an-empty-source-refuses-rather-than-vanishing
  (testing "it has no envelope, so the index would discard it and take its quantity
            with it, reading afterwards like a source outside every target"
    (let [e (is (thrown? clojure.lang.ExceptionInfo
                         (apportioned [(source (wkt "POLYGON EMPTY") {:population 999})])))]
      (is (re-find #"empty Polygon" (ex-message e)))
      (is (= :degenerate-source (:areal/kind (ex-data e))))
      (is (= 0 (:areal/index (ex-data e)))))))

(deftest a-disjoint-pair-never-contributes-however-low-the-floor
  (testing "two triangles whose envelopes meet and whose geometries do not, where a
            weighting of the caller's own cannot tell, because it never sees the overlap"
    (let [t (target (wkt "POLYGON ((0 0, 10 0, 0 10, 0 0))"))
          s (source (wkt "POLYGON ((10 10, 10 1, 1 10, 10 10))") {:population 7})]
      (is (.disjoint ^org.locationtech.jts.geom.Geometry (:geometry t)
                     ^org.locationtech.jts.geom.Geometry (:geometry s))
          "the premise: the envelopes overlap and the geometries do not")
      (doseq [floor [1e-9 0.0]]
        (is (close-to? (sole (first (areal/apportion
                                     {:sources [s] :targets [t]
                                      :quantities {:population (areal/extensive :population)}
                                      :min-overlap floor
                                      :weight (areal/by (fn [_ _] 1.0))})))
                       0.0)
            (str "at :min-overlap " floor)))
      (testing "and a floor outside [0.0 1.0] is refused rather than honored"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"a fraction in \[0.0 1.0\]"
             (areal/apportion {:sources [s] :targets [t]
                               :quantities {:population (areal/extensive :population)}
                               :min-overlap -1.0})))))))

(deftest a-geometry-collection-source-apportions-against-any-target
  (testing "Geometry.covers refuses a heterogeneous collection, and only when the other
            geometry is not axis-aligned, so this threw against a hexagon and worked
            against a square"
    (let [gc (wkt (str "GEOMETRYCOLLECTION (POLYGON ((0 0, 2 0, 2 2, 0 2, 0 0)),"
                       " POLYGON ((4 0, 6 0, 6 2, 4 2, 4 0)))"))
          hex (target (wkt "POLYGON ((0 0, 8 1, 10 5, 8 9, 2 9, -1 4, 0 0))"))]
      (is (= "GeometryCollection" (.getGeometryType gc)))
      (let [v (sole (first (areal/apportion {:sources [(source gc {:population 800})]
                                               :targets [hex]
                                               :quantities {:population (areal/extensive :population)}})))]
        (is (some? v))
        (is (< 0.0 (double v) 800.0))))))

(deftest a-second-pass-adds-to-properties-rather-than-replacing-them
  (testing "apportioning a second quantity onto the first call's results keeps the
            first, because the answers go into :properties under the keys the caller
            named. A single top-level :value key could not do this: the second pass
            overwrote the first answer with nothing said."
    (let [hexes [(target (rect 0 0 5 5))]
          once  (areal/apportion {:sources [(source cell {:population 100})]
                                  :targets hexes
                                  :quantities {:population (areal/extensive :population)}})
          twice (areal/apportion {:sources [(source cell {:jobs 40})]
                                  :targets once
                                  :quantities {:jobs (areal/extensive :jobs)}})]
      (is (close-to? (-> once first :properties :population) 25.0))
      (is (close-to? (-> twice first :properties :population) 25.0) "the first answer survives")
      (is (close-to? (-> twice first :properties :jobs) 10.0) "and the second is there too"))))

(deftest several-quantities-move-in-one-pass
  (testing "one index, one set of candidate queries, one intersection per pair, and a
            value per quantity, including a ratio whose two input keys are neither of
            the output keys"
    (let [sources [(source (rect 0 0 10 5) {:population 100 :jobs 40
                                            :aggregate-income 600000 :households 10})
                   (source (rect 0 5 10 10) {:population 300 :jobs 60
                                             :aggregate-income 1200000 :households 100})]
          out (areal/apportion
               {:sources sources
                :targets [(target cell)]
                :quantities {:population  (areal/extensive :population)
                             :jobs        (areal/extensive :jobs)
                             :mean-income (areal/ratio :aggregate-income :households)}})
          props (-> out first :properties)]
      (is (= #{:population :jobs :mean-income} (set (keys props))))
      (is (close-to? (:population props) 400.0))
      (is (close-to? (:jobs props) 100.0))
      (is (close-to? (:mean-income props) (/ (+ 600000.0 1200000.0) (+ 10.0 100.0))))
      (testing "and each agrees with apportioning it alone"
        (doseq [[k q] {:population  (areal/extensive :population)
                       :jobs        (areal/extensive :jobs)
                       :mean-income (areal/ratio :aggregate-income :households)}]
          (is (close-to? (get props k)
                         (-> (areal/apportion {:sources sources :targets [(target cell)]
                                               :quantities {k q}})
                             first :properties (get k)))
              (str k)))))))

(deftest refuses-the-options-it-cannot-act-on
  (let [ok {:sources [(source cell {:population 1})]
            :targets [(target cell)]
            :quantities {:population (areal/extensive :population)}}]
    (testing ":quantities is required, is a map, and is not empty"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a map of a property key"
                            (areal/apportion (dissoc ok :quantities))))
      (testing "and one bare quantity, which is itself a map and so passes for one,
                is named as the mistake it is"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"this is one quantity"
             (areal/apportion (assoc ok :quantities (areal/extensive :population))))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not empty"
                            (areal/apportion (assoc ok :quantities {})))))
    (testing ":sources is required, and an empty one is legal and means cover 0.0"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":sources is required"
                            (areal/apportion (dissoc ok :sources))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":sources is required"
                            (areal/apportion (assoc ok :sources nil))))
      (is (= [{:population 0.0}] (map :areal/cover (areal/apportion (assoc ok :sources []))))))
    (testing "the two fractions are numbers in [0.0 1.0], refused at the call rather
              than escaping as a ClassCastException from inside a reduction"
      (doseq [k [:min-overlap :min-cover]
              v ["x" nil 2.0 -0.5]]
        (is (thrown? clojure.lang.ExceptionInfo (areal/apportion (assoc ok k v)))
            (str k " " (pr-str v)))))))

(deftest cover-can-be-turned-off-and-its-absence-is-visible
  (let [ok {:sources [(source (rect 0 0 5 10) {:population 400})]
            :targets [(target cell)]
            :quantities {:population (areal/extensive :population)}}]
    (testing "on by default, and the value is unchanged either way"
      (let [with    (first (areal/apportion ok))
            without (first (areal/apportion (assoc ok :cover? false)))]
        (is (close-to? (-> with :areal/cover :population) 0.5))
        (is (close-to? (-> with :properties :population) 400.0))
        (is (close-to? (-> without :properties :population) 400.0))
        (testing "and off means the key is absent, not nil, so nothing has to be
                  interpreted"
          (is (not (contains? without :areal/cover))))))
    (testing ":scale and :nil read the cover, so each refuses rather than turning it
              back on behind the caller"
      (doseq [mode [:scale :nil]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs the cover fraction"
                              (areal/apportion (assoc ok :cover? false
                                                       :on-partial-cover mode)))
            (str mode))))))

(deftest a-topology-failure-names-the-pair-that-caused-it
  (testing "JTS raises TopologyException from the overlay on input its predicates
            accept, and over tens of thousands of polygons the bare exception says
            nothing about which two"
    (let [spike (source (wkt (str "POLYGON ((0 0, 5 0, 5 5, 2.5 5, 2.5 2.5000000000001,"
                                  " 2.5 5, 0 5, 0 0))"))
                        {:population 10})
          odd   (target (wkt "POLYGON ((2 2, 8 2.5, 7 9, 1 7, 2 2))"))
          e     (is (thrown? clojure.lang.ExceptionInfo
                             (areal/apportion
                              {:sources [(source (rect 20 20 21 21) {:population 1}) spike]
                               :targets [(target (rect 50 50 51 51)) odd]
                               :quantities {:population (areal/extensive :population)}})))]
      (is (= :topology (:areal/kind (ex-data e))))
      (is (= 1 (:areal/source-index (ex-data e))) "the spike, not the innocent source")
      (is (= 1 (:areal/target-index (ex-data e))) "the odd target, not the far one"))))

(deftest the-index-is-consulted-and-not-merely-present
  (testing "a weighting of the caller's own is never asked about a source whose
            envelope is nowhere near the target, which a linear scan would ask"
    (let [asked (atom #{})
          near  (source (rect 0 0 10 10) {:population 100 :id :near})
          far   (source (rect 900 900 910 910) {:population 100 :id :far})
          out   (areal/apportion
                 {:sources [near far]
                  :targets [(target (rect 1 1 2 2))]
                  :quantities {:population (areal/extensive :population)}
                  :weight (areal/by (fn [s _t]
                                      (swap! asked conj (-> s :properties :id))
                                      0.01))})]
      (is (= #{:near} @asked))
      (is (close-to? (sole (first out)) 1.0)))))

(deftest a-second-apportionment-adds-its-cover-beside-the-first
  (testing "a result is a target, so apportioning a second source set onto the first
            call's results must leave the first's evidence intact. A single :areal/cover
            key replaced it, which left a fully known population sitting next to a cover
            of 0.0 that was about something else entirely."
    (let [hexes    [(target (rect 0 0 5 5)) (target (rect 5 5 10 10))]
          blocks   [(source (rect 0 0 10 10) {:population 1000})]
          contours [(source (rect 0 0 4 4) {:events 80})]
          pass1    (areal/apportion {:sources blocks :targets hexes
                                     :quantities {:population (areal/extensive :population)}})
          pass2    (areal/apportion {:sources contours :targets pass1
                                     :quantities {:events (areal/extensive :events)}})]
      (is (= [{:population 1.0} {:population 1.0}] (mapv :areal/cover pass1)))
      (testing "both covers survive, and they disagree, which is the point"
        (is (close-to? (-> pass2 first :areal/cover :population) 1.0))
        (is (close-to? (-> pass2 first :areal/cover :events) 0.64))
        (is (close-to? (-> pass2 second :areal/cover :population) 1.0))
        (is (close-to? (-> pass2 second :areal/cover :events) 0.0)
            "nothing is known about events here, and everything about population"))
      (testing "and both values survive"
        (is (= {:population 250.0 :events 80.0} (-> pass2 first :properties)))
        (is (= {:population 250.0 :events 0.0} (-> pass2 second :properties))))
      (testing "quantities sharing one call share one weight table and so one cover"
        (let [both (areal/apportion {:sources blocks :targets [(target (rect 0 0 5 5))]
                                     :quantities {:population (areal/extensive :population)
                                                  :again (areal/extensive :population)}})]
          (is (= {:population 1.0 :again 1.0} (-> both first :areal/cover)))))
      (testing ":cover? false adds nothing and disturbs nothing already there"
        (let [off (areal/apportion {:sources contours :targets pass1 :cover? false
                                    :quantities {:events (areal/extensive :events)}})]
          (is (= {:population 1.0} (-> off first :areal/cover))))))))
