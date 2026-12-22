(ns areal.core
  "Areal interpolation: move a quantity from the polygons that carry it onto
  the polygons you want it on.

      (apportion {:sources    blocks     ; [{:geometry <JTS> :properties {...}} ...]
                  :targets    hexagons   ; [{:geometry <JTS>} ...]
                  :quantities {:population (extensive :population)
                               :jobs       (extensive :jobs)}})
      ;; => [{:geometry   <target>
      ;;      :properties {:population 1532.0 :jobs 210.0}
      ;;      :areal/cover {:population 1.0 :jobs 1.0}} ...]

  A QUANTITY HAS A KIND, AND THAT IS WHAT THIS LIBRARY IS FOR. A count sums
  over area, so an area share of it means something. An average does not, and
  multiplying one by an area fraction produces a number with no referent that
  nothing downstream can detect. So the quantity is a value, built by
  `extensive`, `ratio` or `non-apportionable`, rather than a property key.

  A source is a map carrying :geometry, a JTS geometry, and :properties, a map.
  A target is the same shape, and the apportioned quantities are merged into
  its :properties, which is where a source's came from. So a result is a source
  for the next apportionment, and a target that already carried properties
  keeps them. The targets come back in the order they arrived, and only the
  keys the quantities name are read.

  Areas are planar, in whatever coordinate system the geometry arrives in. See
  areal.check."
  (:require [areal.geometry :as geom]
            [areal.weight :as weight])
  (:import (org.locationtech.jts.geom TopologyException)))

;; ---------------------------------------------------------------------------
;; The kinds of quantity

(defn extensive
  "A quantity that sums over area, read from :properties under K.

  Population, households, housing units, aggregate income, a count of anything.
  Half a tract holds about half its population, so an area share of it is
  meaningful and apportioning it is addition."
  [k]
  #:areal.quantity{:kind :extensive :key k})

(defn ratio
  "A quantity that is one extensive quantity over another, both in :properties.

  Apportioned as its parts and divided at the end, which is how a mean survives
  the move: half a tract holds about half its aggregate income and about half
  its households, and their quotient is the mean income of that half.

  This is why the Census publishes B19025 aggregate household income alongside
  B11001 households. A caller reaching for B19013 median income instead wants
  `non-apportionable`, which says so.

  A ratio is nil where its apportioned denominator comes to zero, whatever the
  cover: a tract with no households is published data rather than a programmer
  error, and nil beats the NaN that would propagate through a sum downstream
  without announcing itself."
  [numerator denominator]
  #:areal.quantity{:kind :ratio :numerator numerator :denominator denominator})

(defn non-apportionable
  "A quantity that cannot be moved at all, named so the refusal is a value.

  A median, a percentile, a mode. No weighting recovers one from published
  aggregates, and `apportion` refuses this quantity rather than returning a
  number. Holding the refusal as a value lets a caller carry a median through a
  pipeline of quantities and be told where it stops, instead of discovering at
  the far end that a plausible figure is meaningless."
  [k]
  #:areal.quantity{:kind :non-apportionable :key k})

;; ---------------------------------------------------------------------------
;; The weights, which areal.weight documents

(def area
  "Weight by planar area; the default. See areal.weight/area."
  weight/area)

(def ^{:arglists '([f])} by
  "Weight by a function of a source and a target. See areal.weight/by."
  weight/by)

(def ^{:arglists '([ancillary] [ancillary opts])} dasymetric
  "Weight by an ancillary layer's coverage. See areal.weight/dasymetric."
  weight/dasymetric)

;; ---------------------------------------------------------------------------
;; Reading a value

(defn- property
  "Returns the number SOURCE carries in :properties under K.

  Refuses anything else, including nil. A missing property is not zero: a block
  the quantity says nothing about and a block holding nobody are different
  claims, and only the caller knows which one a gap in the data is. Supplying
  the zero is one `update` away and saying so is not something this library can
  do on the caller's behalf."
  ^double [source k]
  (let [v (get (:properties source) k ::absent)]
    (cond
      (= ::absent v)
      (throw (ex-info (str "a source carries no " (pr-str k) " in :properties")
                      #:areal{:kind :missing-property :key k :value source}))

      (not (number? v))
      (throw (ex-info (str "a source's " (pr-str k) " is " (pr-str v)
                           ", which is not a number")
                      #:areal{:kind :non-numeric-property :key k :value source}))

      :else (double v))))

(defn- weighted-sum
  ^double [contributions k]
  (reduce (fn [^double acc [source ^double w]] (+ acc (* w (property source k))))
          0.0
          contributions))

;; ---------------------------------------------------------------------------
;; Combining a target's contributions

(defmulti ^:private combine
  "Returns one target's apportioned value from its [source weight] pairs."
  (fn [quantity _contributions] (:areal.quantity/kind quantity)))

(defmethod combine :default
  [quantity _contributions]
  (throw (ex-info (str "not a quantity: " (pr-str quantity)
                       ". Build one with extensive, ratio or non-apportionable.")
                  #:areal{:kind :quantity :value quantity})))

(defmethod combine :extensive
  [quantity contributions]
  (weighted-sum contributions (:areal.quantity/key quantity)))

(defmethod combine :ratio
  [quantity contributions]
  ;; Both sums before the test, so a numerator this cannot read is refused
  ;; whatever the denominator came to. Reading the denominator first made that
  ;; refusal depend on the data: a misspelled numerator key passed silently
  ;; wherever the denominator happened to apportion to zero.
  (let [den (weighted-sum contributions (:areal.quantity/denominator quantity))
        num (weighted-sum contributions (:areal.quantity/numerator quantity))]
    (when-not (zero? den)
      (/ num den))))

;; ---------------------------------------------------------------------------
;; One target

(def ^:private cover-options #{:as-is :scale :nil})

(defn- refuse-non-apportionable
  [k quantity]
  (when (= :non-apportionable (:areal.quantity/kind quantity))
    (throw (ex-info (str (pr-str (:areal.quantity/key quantity))
                         " cannot be apportioned: no weighting recovers a median, a "
                         "percentile or a mode from published aggregates. Apportion "
                         "the aggregates it was computed from, as a ratio.")
                    #:areal{:kind :non-apportionable
                            :key (:areal.quantity/key quantity)
                            :into k
                            :quantity quantity}))))

(defn- refuse-option
  [k v expected]
  (throw (ex-info (str k " is " expected ": got " (pr-str v))
                  #:areal{:kind :option :key k :value v})))

(defn- fraction
  "Returns V as a double, refusing anything that is not a fraction in [0.0 1.0]."
  ^double [k v]
  (when-not (number? v) (refuse-option k v "a number"))
  (let [d (double v)]
    (when-not (<= 0.0 d 1.0) (refuse-option k v "a fraction in [0.0 1.0]"))
    d))

(defn- overlaps
  "Returns [[source weight clipped] ...] for the sources reaching TARGET.

  Slivers are gone. A sliver is an overlap small against BOTH polygons, which
  is what a boundary digitized twice produces, and `areal.geometry/overlap-ratio`
  is the test; a weight is not, because a small target lying wholly inside a
  large source has a tiny weight that is exactly right.

  Every refusal raised in here gains the source's position, and a JTS
  TopologyException becomes one. JTS raises that on self-intersecting rings and
  other invalid input the predicates accept and the overlay does not, and over
  tens of thousands of polygons neither it nor a refusal from the weighting
  says anything about which source was wrong."
  [tree weight-fn target target-geometry i min-overlap]
  (let [floor (double min-overlap)]
    (into []
          (keep (fn [[j source]]
                  (try
                    (let [source-geometry (:geometry source)
                          clipped         (geom/clip target-geometry source-geometry)]
                      ;; nil is disjoint, and a pair that does not touch is never a
                      ;; contribution however low the floor is set. Without this a
                      ;; :min-overlap of 0.0 hands a `by` weighting a pair whose
                      ;; envelopes meet and whose geometries do not, and the weight
                      ;; it returns is applied in full.
                      (when (and (some? clipped)
                                 (>= (geom/overlap-ratio clipped source-geometry target-geometry)
                                     floor))
                        [source (double (weight-fn source target clipped)) clipped]))
                    (catch TopologyException e
                      (throw (ex-info (str "JTS could not intersect source " j
                                           " with target " i ": " (ex-message e))
                                      #:areal{:kind :topology :source-index j :target-index i
                                              :source source :target target}
                                      e)))
                    (catch clojure.lang.ExceptionInfo e
                      (throw (ex-info (str (ex-message e) " (source " j ", target " i ")")
                                      (merge #:areal{:source-index j :target-index i}
                                             (ex-data e))
                                      e))))))
          (geom/candidates tree target-geometry))))

(defn- contributions
  "Returns HITS as the [source weight] pairs `combine` reads, each scaled by FACTOR."
  [hits ^double factor]
  (mapv (fn [[source ^double w]] [source (* factor w)]) hits))

(defn- apportion-target
  [{:keys [quantities on-partial-cover min-overlap min-cover cover?]} tree weight-fn target i]
  (let [g     (geom/geometry target :target i)
        hits  (overlaps tree weight-fn target g i min-overlap)
        cover (if cover? (geom/cover-fraction g (map peek hits)) 1.0)
        pairs (cond
                (= :as-is on-partial-cover)                   (contributions hits 1.0)
                ;; Nothing reaches it, so there is nothing to scale from either.
                (zero? cover)                                 nil
                (and (= :nil on-partial-cover)
                     (< cover (double min-cover)))            nil
                (= :scale on-partial-cover)                   (contributions hits (/ 1.0 cover))
                :else                                         (contributions hits 1.0))]
    (-> target
        ;; Merged rather than assoc'd, and keyed the way the values are keyed, so
        ;; that apportioning a second source set onto these results adds its cover
        ;; beside the first's instead of replacing it. A result is a target.
        (cond-> cover? (update :areal/cover merge
                               (zipmap (keys quantities) (repeat cover))))
        (update :properties
                (fn [properties]
                  (reduce-kv (fn [acc k quantity]
                               (assoc acc k (when pairs (combine quantity pairs))))
                             (or properties {})
                             quantities))))))

;; ---------------------------------------------------------------------------
;; The call

(def ^:private defaults
  {:weight           weight/area
   :on-partial-cover :as-is
   :min-overlap      1e-9
   :min-cover        (- 1.0 1e-9)
   :cover?           true})

(defn- prepared
  "Returns OPTS with its defaults filled in and its index built, refusing what
  cannot be apportioned and what is not an option."
  [opts]
  (let [{:keys [sources quantities weight on-partial-cover] :as opts} (merge defaults opts)]
    (when-not (map? quantities)
      (refuse-option :quantities quantities "a map of a property key to a quantity"))
    ;; A quantity is itself a map, so it passes the test above and would then be
    ;; taken apart as one, reporting that :extensive is not a quantity.
    (when (contains? quantities :areal.quantity/kind)
      (throw (ex-info (str ":quantities is a map of a property key to a quantity, and "
                           "this is one quantity: pass {<key> " (pr-str quantities) "}, "
                           "naming the property to write it under.")
                      #:areal{:kind :option :key :quantities :value quantities})))
    (when (empty? quantities)
      (refuse-option :quantities quantities "not empty"))
    (reduce-kv (fn [_ k q] (refuse-non-apportionable k q)) nil quantities)
    (when (nil? sources)
      (refuse-option :sources sources "required, as a sequence of maps"))
    (when-not (contains? cover-options on-partial-cover)
      (refuse-option :on-partial-cover on-partial-cover ":as-is, :scale or :nil"))
    ;; :scale divides by the cover and :nil compares against it, so neither has an
    ;; answer without it. Refusing beats re-enabling it quietly, which would make
    ;; `:cover? false` change the runtime and not the result for one caller and
    ;; neither for the next.
    (when (and (not (:cover? opts)) (not= :as-is on-partial-cover))
      (throw (ex-info (str ":on-partial-cover " on-partial-cover " needs the cover "
                           "fraction, which :cover? false turns off")
                      #:areal{:kind :option :key :cover? :value false
                              :on-partial-cover on-partial-cover})))
    (assoc opts
           :min-overlap     (fraction :min-overlap (:min-overlap opts))
           :min-cover       (fraction :min-cover (:min-cover opts))
           :areal/tree      (geom/index sources)
           :areal/weight-fn (weight/prepare weight sources))))

(defn apportion
  "Returns TARGETS with the QUANTITIES apportioned into each one's `:properties`.

      (apportion {:sources    blocks
                  :targets    hexagons
                  :quantities {:population  (extensive :population)
                               :jobs        (extensive :jobs)
                               :mean-income (ratio :aggregate-income :households)}})
      ;; => [{:geometry    <target>
      ;;      :properties  {:population 1532.0 :jobs 210.0 :mean-income 84000.0}
      ;;      :areal/cover {:population 1.0 :jobs 1.0 :mean-income 1.0}} ...]

  Options, in one map:

  | key                 | default     | is                                         |
  |---------------------|-------------|--------------------------------------------|
  | `:sources`          | required    | maps of `:geometry` and `:properties`      |
  | `:targets`          | see below   | maps of `:geometry`                        |
  | `:quantities`       | required    | a map of a property key to a quantity      |
  | `:weight`           | `area`      | see areal.weight                           |
  | `:on-partial-cover` | `:as-is`    | `:as-is`, `:scale` or `:nil`               |
  | `:min-overlap`      | `1e-9`      | a fraction in [0.0 1.0]                    |
  | `:min-cover`        | `1 - 1e-9`  | a fraction in [0.0 1.0]                    |
  | `:cover?`           | `true`      | whether to compute `:areal/cover`           |

  EACH KEY IN `:quantities` IS THE PROPERTY TO WRITE AND ITS QUANTITY NAMES THE
  PROPERTIES TO READ. They are usually the same name, and for a `ratio` they
  cannot be: `{:mean-income (ratio :aggregate-income :households)}` reads two
  properties off each source and writes one onto each target.

  ALL OF THEM MOVE IN ONE PASS, which is the reason this takes a map rather
  than one quantity. The index, the candidate queries and the intersection
  geometries are what the work is, and none of them depends on the quantity.
  Measured 2026-12-22 over the Santa Cruz fixture, warmed: four quantities in
  one call cost 1.02 times one quantity, where the same four as separate calls
  cost 4.0 times one.

  The apportioned values go into the target's own `:properties`, where a
  source's came from, so a result is a source for the next apportionment and a
  target that already carried properties keeps them. The targets come back in
  the order they arrived, carrying everything else they had, and a value is a
  double or nil. Rounding is the caller's: truncating an apportioned population
  to a whole person is right and truncating an apportioned income is not, and
  only the caller knows which it has.

  EVERY RESULT CARRIES `:areal/cover`, a map from each key in `:quantities` to
  the fraction of the target the sources behind it reached, because a value
  alone cannot be judged. A 0.0 means nobody lives there when the cover is 1.0
  and means nothing is known when the cover is 0.0, and under `:scale` a value
  extrapolated from a cover of 1e-4 is a thousandfold guess that looks exactly
  like an answer.

      (get-in result [:areal/cover :population])

  A MAP RATHER THAN A NUMBER BECAUSE A RESULT IS A TARGET. Every quantity in
  one call shares one weight table and therefore one cover, so the entries from
  a single call are equal; apportioning a second source set onto these results
  merges its own cover in beside them rather than replacing them, which is what
  a single number did and what made the first pass's evidence disappear. It
  sits beside `:properties` rather than in it, so `:properties` holds the
  quantities and nothing else.

  AND IT IS MOST OF THE COST. The cover is the area of the UNION of a target's
  overlaps, which is one overlay per target on top of the intersections the
  weighting needed anyway. Measured 2026-12-22 over the Santa Cruz fixture,
  where a cell meets between four and forty-one blocks, it is 67% of the
  runtime: 38.6 ms with it against 12.8 ms without. That share scales with how
  many sources meet each target, so it is a property of the resolution ratio
  rather than a constant; on a run where each target met about four sources it
  was a far smaller part of 1.05 s.

  `:cover? false` turns it off and leaves the key off the result, so its
  absence is visible rather than a nil to interpret. `:on-partial-cover`
  `:scale` and `:nil` both read the cover, so each refuses when it is off
  instead of quietly turning it back on.

  THE SUM OF THE OVERLAPS WOULD BE NEARLY FREE AND IS NOT THE SAME NUMBER. It
  double-counts ground two sources share: two covering 0.6 and 0.55 of a target
  with 0.3 in common sum to 1.15, clamp to 1.0, and report a target that is
  genuinely 85% covered as covered, which is the one case `:nil` exists to
  catch. Census geography partitions its parent so the sum would be exact for
  blocks and tracts, and parcels, service territories and study areas overlap.
  The cheap test for pairwise disjointness is envelope disjointness, and
  adjacent blocks share a boundary, so their envelopes touch and the test
  cannot certify the common case.

  WITHOUT `:targets` IT RETURNS A TRANSDUCER over targets, so a target sequence
  larger than memory can be apportioned without being held:

      (into [] (apportion {:sources blocks :quantities qs}) hexagons)

  The sources are indexed once when the transducer is built and the index is
  then read-only, so one transducer serves any number of reductions, including
  concurrent ones.

  WHAT A TARGET'S SOURCES DO NOT COVER is `:on-partial-cover`'s question, and
  it has no default answer in the method, only in the library. `:as-is` returns
  what the covered part holds, which understates a target the sources reach
  halfway. `:scale` extends the density of the covered part over the whole
  target by dividing each weight by the covered fraction, which extrapolates
  past the data rather than assuming uniformity within a source as the method
  otherwise does; it cancels entirely for a `ratio`, where it scales numerator
  and denominator alike. `:nil` returns nil below `:min-cover` rather than a
  number the caller would have to know not to trust. A target no source reaches
  apportions an `extensive` quantity to 0.0 under `:as-is`, and everything else
  to nil.

  `:min-cover` governs `:nil` alone. `:scale` extrapolates from whatever cover
  it finds, however little, so a caller using it should read `:areal/cover` and
  decide: scaling a quantity up ten-thousandfold is arithmetic the library can
  do and not a conclusion it can stand behind.

  `:min-overlap` is the overlap's area as a fraction of the SMALLER of the two
  polygons, so it is CRS-independent and it does not discard a small target
  lying inside a large source, whose weight alone would look like noise.

  ITS DEFAULT IS A FLOATING-POINT NOISE FLOOR AND NOT A SLIVER POLICY, and the
  two differ by orders. Measured 2026-12-22 on census-block geometry at
  longitude -122, where the spacing between doubles is 1.4e-14 degrees, for two
  blocks sharing a boundary that was digitized twice:

  | the boundaries differ by | the overlap is | at the default |
  |--------------------------|----------------|----------------|
  | nothing                  | a line, no area| dropped        |
  | 1 ulp, 1.4e-14 deg       | 4.7e-12        | dropped        |
  | 1000 ulp, 1.4e-11 deg    | 4.7e-9         | kept           |
  | 1e-7 deg, about 1 cm     | 3.3e-5         | kept           |
  | 6e-5 deg, about 7 m      | 2.0e-2         | kept           |

  So the default discards disagreement at the last few bits of a double and
  keeps everything a surveyor or a vintage could account for. Raise it to drop
  those too, knowing that dropping them loses the quantity they carried rather
  than moving it, and that a TIGER vintage shift of a few meters is a couple of
  percent of a block.

  THE WEIGHTS ARE NORMALIZED BY THE SOURCE, which is areal weighting and is
  `tobler`'s `allocate_total=False`. A caller arriving from `tobler`'s default,
  which restricts each source to the part the target layer covers, will get
  different numbers here. areal.weight says why this is the one."
  [opts]
  (let [{:areal/keys [tree weight-fn] :as opts} (prepared opts)
        xf (map-indexed (fn [i target]
                          (apportion-target opts tree weight-fn target i)))]
    (if (contains? opts :targets)
      (into [] xf (:targets opts))
      xf)))
