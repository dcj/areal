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

  F receives the two maps, not their geometries, so it can read whatever the
  caller put on them. It returns the share of the SOURCE's quantity lying in
  the target, in [0.0 1.0], under the normalization this namespace's docstring
  describes. Nothing checks that F's weights over a source's targets sum to at
  most one; that is F's to get right.

  Where F needs to do work once rather than once per overlap, such as indexing
  an ancillary layer, implement `Weighting` through metadata instead."
  [f]
  #:areal.weight{:kind :by :fn f})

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
