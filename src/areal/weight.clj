(ns areal.weight
  "What share of a source's quantity lands in a target, and how that is decided.

  A WEIGHT IS NORMALIZED BY THE SOURCE, NOT BY THE TARGET. It answers how much
  of this source's quantity lies inside this target, so a target wholly
  containing two whole sources receives the sum of their values. Dividing
  instead by the overlaps a target receives would return a weighted mean of the
  two, which is the right arithmetic for a density and the wrong arithmetic for
  a count. areal.core refuses to apportion a density at all, so this is the
  only normalization the library has.

  In the literature this is areal weighting, and the property it buys is called
  mass preserving or volume preserving. In other implementations the same
  choice is `tobler`'s `allocate_total=False` and the R `areal` package's
  `weight=\"total\"`.

  A weight is a value, and `prepare` turns it into the function apportion
  calls. The two stages exist so that a weighting scheme which has to read an
  ancillary layer can index it once for the whole run rather than once per
  target."
  (:require [areal.geometry :as geom])
  (:import (org.locationtech.jts.geom Geometry)))

;; ---------------------------------------------------------------------------
;; The contract

(defprotocol Weighting
  "A weighting scheme of a caller's own.

  Extended through metadata rather than by type, because a weight is a plain
  map and a type extension would claim every map in the consumer's process.
  Attach an implementation to the value, not to its class:

      (def near-the-coast
        (with-meta {:my/kind :coastal}
          {`areal.weight/-prepare
           (fn [_weight sources]
                       (let [coast (index-the-coastline)]
                         (fn [source target clipped] ...)))}))

  THE KEY MUST BE THE FULLY QUALIFIED SYMBOL. A bare `` `-prepare `` inside
  another namespace syntax-quotes to that namespace's own `-prepare`, which
  this cannot find and which fails without a word at definition, so write
  `` `areal.weight/-prepare `` as above.

  `satisfies?` answers false for a value extended through metadata, which is
  why `prepare` looks in the metadata itself. Extending by type with
  `defrecord`, `reify` or `extend-type` works too, and `prepare` takes that
  route first."
  :extend-via-metadata true
  (-prepare [weight sources]
    "Returns the function apportion calls for each candidate overlap."))

;; ---------------------------------------------------------------------------
;; The weights this library ships

(def area
  "Weight by planar area: the fraction of the source's area inside the target.

  The default, and the weakest assumption in the method, since it says the
  quantity is spread evenly inside each source polygon. That holds well for
  census blocks, which are small and drawn around population, and poorly for
  tracts. Where it will not do, weight by something else."
  #:areal.weight{:kind :area})

(defn by
  "Weight by F, a function of a source and a target returning a fraction.

  THIS IS THE HOOK, and `area` and `dasymetric` are two weightings that happen
  to ship with it. Any rule expressible as a function of the two maps is a
  weighting:

      (by (fn [_source target]
            (/ (-> target :properties :buildings) total-buildings)))

  F receives the source map and the target map whole, geometry and
  `:properties` and whatever else the caller put on them, and returns the share
  of that SOURCE's quantity lying in that target, in [0.0 1.0], under the
  normalization this namespace's docstring describes.

  The library trusts the answer. Nothing checks that one source's weights over
  its targets sum to at most one, and that is how a quantity gets invented or
  lost rather than moved.

  TWO THINGS THIS DOES NOT DO. F is not given the geometry of the overlap, so a
  rule needing `source and target` would recompute it; and F is called once per
  overlap, so a scheme needing an index of its own would rebuild it. Both are
  what `Weighting` is for, which does its setup once per run and whose function
  receives the clipped geometry alongside the two maps."
  [f]
  #:areal.weight{:kind :by :fn f})

(def measures
  "The three things measuring an ancillary layer inside a region can mean.

  Which one is right is decided by what the ancillary IS, not by preference: a
  land-cover or building-footprint layer is measured by area, a road network by
  length, and a layer of building centroids by counting, because a point has no
  area and a count of polygons answers a different question from their extent."
  {:area   (fn ^double [clipped] (reduce + 0.0 (map #(if % (geom/area %) 0.0) clipped)))
   :length (fn ^double [clipped] (reduce + 0.0 (map #(if % (geom/length %) 0.0) clipped)))
   :count  (fn ^double [clipped] (geom/count-of clipped))})

(defn dasymetric
  "Weight by ANCILLARY's coverage rather than by raw area.

      (dasymetric land-cover)
      (dasymetric roads {:measure :length})
      (dasymetric building-points {:measure :count :on-empty-source :area})

  Area weighting says a quantity is spread evenly inside each source. That is
  defensible for a census block, small and drawn around population, and poor
  for a tract: a rural tract that is mostly empty land with a town in one
  corner has its population spread across the whole of it. Dasymetric
  weighting replaces one term, `area(s and t) / area(s)` becoming
  `anc(s and t) / anc(s)`, where `anc` measures a layer that says where the
  quantity actually sits: developed land cover, building footprints, road
  length, impervious surface.

  ANCILLARY is a sequence of maps carrying `:geometry`, the same shape a source
  takes, and nothing reads its `:properties`.

  `:measure` is `:area`, the default, or `:length` or `:count`, and what makes
  one right is what the ancillary is rather than what reads best; see
  `measures`. A function of the clipped ancillary geometries may be given
  instead.

  `:on-empty-source` answers the case the method has no answer for: an
  ancillary that finds nothing in a source at all, which is a block entirely
  over water under a land-cover layer, or one with no buildings under a
  footprint layer. `:refuse`, the default, throws and names the source.
  `:area` falls back to area weighting for that source alone, which keeps the
  run going at the cost of a result computed two ways with no record of which
  was used where. `areal.check/empty-ancillary-sources` finds them up front,
  which is the way to choose rather than discovering it mid-run.

  NOTHING HERE CAN TELL WHETHER THE ANCILLARY WAS A GOOD CHOICE. A layer that
  correlates poorly with the quantity makes this worse than area weighting, and
  only ground truth the caller holds can say which happened."
  ([ancillary] (dasymetric ancillary {}))
  ([ancillary {:keys [measure on-empty-source]
               :or   {measure :area on-empty-source :refuse}}]
   #:areal.weight{:kind :dasymetric
                  :ancillary ancillary
                  :measure measure
                  :on-empty-source on-empty-source}))

;; ---------------------------------------------------------------------------
;; Preparing one

(defmulti prepare-kind
  "Returns the weight function for one of the kinds this library ships.

  Dispatches on :areal.weight/kind, and exists so that a weight is data a
  caller can print, store and read back. Reach for `Weighting` rather than a
  `defmethod` here: adding a method to this multimethod changes a var in a
  library the consumer does not own, and metadata on the weight changes
  nothing outside the value itself."
  (fn [weight _sources] (:areal.weight/kind weight)))

(defn prepare
  "Returns the function apportion calls for each candidate overlap.

  That function takes a source map, a target map and the clipped geometry (the
  part of the source inside the target, which the caller has already computed,
  or nil where the two are disjoint) and returns a double in [0.0 1.0].

  SOURCES is the whole source sequence, so a scheme that needs its own index
  builds it here, once."
  [weight sources]
  (cond
    (satisfies? Weighting weight)          (-prepare weight sources)
    (contains? (meta weight) `-prepare)    (-prepare weight sources)
    :else                                  (prepare-kind weight sources)))

(defmethod prepare-kind :default
  [weight _sources]
  (throw (ex-info (str ":weight is not a weight: " (pr-str weight)
                       ". Pass areal.weight/area, areal.weight/by, or a value "
                       "implementing Weighting, by type or under the metadata key "
                       (pr-str `-prepare) ".")
                  #:areal{:kind :weight :value weight :expected-key `-prepare})))

(defmethod prepare-kind :area
  [_weight _sources]
  (fn area-weight [source _target ^Geometry clipped]
    (if (nil? clipped)
      0.0
      (let [whole (geom/area (:geometry source))]
        (when (zero? whole)
          (throw (ex-info "a source with zero area cannot apportion by area"
                          #:areal{:kind :degenerate-source
                                  :geometry-type (.getGeometryType ^Geometry (:geometry source))
                                  :value source})))
        (/ (geom/area clipped) whole)))))

(defmethod prepare-kind :by
  [weight _sources]
  (let [f (:areal.weight/fn weight)]
    (when-not (ifn? f)
      (throw (ex-info (str "areal.weight/by takes a function: got " (pr-str f))
                      #:areal{:kind :weight :value f})))
    (fn by-weight [source target _clipped]
      (double (f source target)))))

(defn ancillary-measurer
  "Returns a function measuring ANCILLARY inside one region, over an index built
  once for the whole run.

  MEASURE is a key of `measures` or a function of the clipped ancillary
  geometries. `areal.check/empty-ancillary-sources` uses this, so that what it
  reports and what `dasymetric` divides by are one computation."
  [ancillary measure]
  (let [f    (if (keyword? measure)
               (or (get measures measure)
                   (throw (ex-info (str ":measure is " (pr-str (vec (keys measures)))
                                        " or a function: got " (pr-str measure))
                                   #:areal{:kind :option :key :measure :value measure})))
               measure)
        tree (geom/index ancillary)]
    (fn measure-in [^Geometry region]
      (double (f (map (fn [[_i a]] (geom/clip region (:geometry a)))
                      (geom/candidates tree region)))))))

(defmethod prepare-kind :dasymetric
  [weight sources]
  (let [{:areal.weight/keys [ancillary measure on-empty-source]} weight
        measure-in (ancillary-measurer ancillary measure)
        ;; EAGER, AND ONCE PER SOURCE. The denominator is the ancillary measured
        ;; over the whole source, and it does not depend on the target, so
        ;; computing it per overlap would repeat it once for every target the
        ;; source meets: up to forty-one times each over the Santa Cruz fixture.
        ;; An immutable map built here is also safely shared, which a lazy memo
        ;; would not be, and one prepared weight serves concurrent reductions.
        wholes     (into {} (map (fn [source] [source (measure-in (:geometry source))])) sources)]
    (when-not (contains? #{:refuse :area} on-empty-source)
      (throw (ex-info (str ":on-empty-source is :refuse or :area: got "
                           (pr-str on-empty-source))
                      #:areal{:kind :option :key :on-empty-source :value on-empty-source})))
    (fn dasymetric-weight [source _target ^Geometry clipped]
      (if (nil? clipped)
        0.0
        (let [whole (double (get wholes source 0.0))]
          (if (pos? whole)
            (/ (measure-in clipped) whole)
            (case on-empty-source
              :refuse
              (throw (ex-info (str "the ancillary measures zero over a source, so "
                                   "dasymetric weighting has no denominator for it. "
                                   "Pass :on-empty-source :area to weight that source "
                                   "by area instead, after reading "
                                   "areal.check/empty-ancillary-sources.")
                              #:areal{:kind :empty-ancillary-source :value source}))
              :area
              (let [own (geom/area (:geometry source))]
                (if (zero? own) 0.0 (/ (geom/area clipped) own))))))))))
