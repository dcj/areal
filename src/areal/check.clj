(ns areal.check
  "What to look at before trusting an apportionment.

  Each function here takes the same source and target maps `areal.core/apportion`
  takes and returns a report rather than raising. Run them once over a new data
  set; they answer questions apportionment itself cannot, because a number that
  came out of a weighted sum looks the same whether or not the weights meant
  anything."
  (:require [areal.geometry :as geom]
            [areal.weight :as weight])
  (:import (org.locationtech.jts.geom Geometry)))

;; ---------------------------------------------------------------------------
;; Planar areas

(defn- density-ratio
  "Returns true areal density over planar density at latitude Y, inside a band
  spanning [Y0 Y1].

  In a geographic coordinate system a degree of longitude is cos(latitude) of a
  degree at the equator, so a square degree is not a constant area. This is the
  factor by which JTS's planar area under-reads or over-reads at one latitude,
  relative to the band's average."
  ^double [^double y0 ^double y1 ^double y]
  (let [num (* (Math/cos (Math/toRadians y))
               (- (Math/toRadians y1) (Math/toRadians y0)))
        den (- (Math/sin (Math/toRadians y1)) (Math/sin (Math/toRadians y0)))]
    (/ num den)))

(defn planar-error-bound
  "Returns the most a planar area ratio inside G can be wrong, as a fraction of itself.

  Zero where G spans no latitude, and exact rather than linearized: the planar
  density is flat across G while the true density follows cos(latitude), so any
  part of G carries a true share somewhere between the extremes of that ratio,
  and the bound is the further extreme from 1. A linearization, tan(latitude)
  times the span in radians over two, is not a bound: it understates the error
  at high latitude and reports zero at the equator, where the real error comes
  from the curvature the linear term drops. areal.check-test holds it against
  exact spherical integration, over every span from a census block to fifteen
  degrees at latitude 80 and over sub-regions at each end of the source.

  Worth having in mind, from the same arithmetic:

  | a source spanning | at latitude | planar weight off by up to |
  |-------------------|-------------|----------------------------|
  | 0.003 deg, a block| 37          | 0.002%                     |
  | 1 deg, a county   | 37          | 0.7%                       |
  | 10 deg            | 40          | 7.6%                       |
  | 15 deg            | 80          | 75%                        |

  So the span that matters is each POLYGON's OWN, not the extent of the set: ten
  thousand census blocks spread across a continent each carry a block's error,
  while one state-sized source carries a state's."
  ^double [^Geometry g]
  (if-let [[y0 y1] (geom/latitude-span g)]
    (if (== (double y0) (double y1))
      0.0
      (let [ys (cond-> [y0 y1]
                 (< (double y0) 0.0 (double y1)) (conj 0.0))
            rs (mapv #(density-ratio y0 y1 %) ys)]
        (max (Math/abs (- 1.0 (double (apply min rs))))
             (Math/abs (- 1.0 (double (apply max rs)))))))
    0.0))

(defn planar-area-warning
  "Returns nil where planar areas are safe over FEATURES, else what is wrong with them.

      (planar-area-warning sources)
      (planar-area-warning sources {:tolerance 0.001})

  `:tolerance` is the largest relative error to accept and defaults to 0.01, one
  percent, which passes a county and fails a set of states.

  THIS ASSUMES THE GEOMETRIES ARE IN A GEOGRAPHIC COORDINATE SYSTEM, degrees of
  longitude and latitude, because that is the one JTS mis-measures and the one
  census and TIGER data arrive in. Geometries already in a projected system have
  no such error and nothing here can tell the two apart from the coordinates
  alone, so a warning over projected data is this function being wrong, not the
  data.

  The report carries the worst polygon, its latitude span, its bound and its
  position, so the answer to a warning is usually to look at that one polygon."
  ([features] (planar-area-warning features {}))
  ([features {:keys [tolerance] :or {tolerance 0.01}}]
   (let [tolerance (double tolerance)
         bounds    (into []
                         (comp (map-indexed (fn [i f]
                                              {:index i
                                               :latitude-span (geom/latitude-span (geom/geometry f :feature i))
                                               :error (planar-error-bound (geom/geometry f :feature i))}))
                               (filter #(> (double (:error %)) tolerance)))
                         features)]
     (when (seq bounds)
       (let [worst (apply max-key :error bounds)]
         #:areal.check{:kind      :planar-area
                       :tolerance tolerance
                       :worst     worst
                       :over      (count bounds)
                       :message   (format (str "a planar area ratio inside %d of these polygons is off "
                                               "by more than %s of itself; the worst is at index %d, "
                                               "spanning %s, off by up to %s")
                                          (count bounds)
                                          (format "%.3g" tolerance)
                                          (:index worst)
                                          (pr-str (:latitude-span worst))
                                          (format "%.3g" (double (:error worst))))})))))

;; ---------------------------------------------------------------------------
;; Cover

(defn- cover-of
  "Returns the fraction of TARGET's area the indexed sources reach."
  ^double [tree target i]
  (let [g (geom/geometry target :target i)]
    (geom/cover-fraction g (map (fn [[_i source]] (geom/clip g (:geometry source)))
                                (geom/candidates tree g)))))

(defn cover
  "Returns, for each target in order, the fraction of its area the SOURCES reach.

  1.0 where the sources cover the target, 0.0 where none reaches it, and
  anything between where they reach part of it. Reading it first is how a
  caller decides which of `:on-partial-cover`'s three answers they want, and
  how to tell an `:as-is` value of 0.0 apart from a target whose sources hold
  nobody.

  This is the cover before any `:min-overlap` filtering, so for a target whose
  only overlaps are slivers it reports them where `areal.core/apportion`, which
  drops them first, reports 0.0. Below 1e-9 of a target the two differ and no
  decision either of them documents reads the difference.

  Measured as the area of the UNION of the overlaps, so sources overlapping one
  another cannot push a target over 1.0. See `overlapping-sources`, which is
  how to find out whether they do. This is the same figure, from the same
  computation, that `areal.core/apportion` returns under `:areal/cover`.

  WITHOUT TARGETS IT RETURNS A TRANSDUCER over them, as `areal.core/apportion`
  does and for the same reason."
  ([sources]
   (let [tree (geom/index sources)]
     (map-indexed (fn [i target] (cover-of tree target i)))))
  ([sources targets]
   (into [] (cover sources) targets)))

;; ---------------------------------------------------------------------------
;; Sources that cannot carry a weight

(defn degenerate-sources
  "Returns the positions of SOURCES whose geometry has no area, with their types.

  A point, a line, an empty geometry, or a polygon whose ring closes on itself.
  `areal.core/apportion` refuses every one of them rather than returning a NaN
  that propagates silently through a sum, and it refuses them in two places: an
  EMPTY geometry when the index is built, since it has no envelope to index and
  would otherwise take its quantity with it, and the rest when the weighting
  divides by a source's own area. Running this first is how to see them all at
  once and decide what they are: a data error to fix upstream, or rows to
  drop."
  [sources]
  (into []
        (comp (map-indexed (fn [i source]
                             (let [g (geom/geometry source :source i)]
                               (when (zero? (geom/area g))
                                 {:index i
                                  :geometry-type (.getGeometryType g)
                                  :empty? (.isEmpty g)}))))
              (remove nil?))
        sources))

(defn overlapping-sources
  "Returns the positions of SOURCES that overlap each other, as [i j] pairs, i < j.

  Census blocks, tracts and any other census geography partition their parent,
  so this is empty for them and a pair in it means the data is not what the
  caller thinks. Parcels, service territories and hand-drawn study areas do
  overlap, and for those the pairs are information rather than an error: ground
  inside two sources contributes both their quantities, so an apportioned total
  can exceed the published total by as much as the overlap carries.

  Takes `:min-overlap`'s default floor, and for the same reason: a boundary
  digitized twice overlaps by a few bits of a double, and reporting that as a
  data error under a docstring saying the data is not what the caller thinks
  would be the library contradicting itself. Two blocks whose shared boundary
  differs by one ulp at longitude -122 overlap by 1.4e-12 of themselves,
  measured 2026-12-22, three orders below the floor.

  Uses the same index apportionment does, so it costs one geometry test per
  pair of envelopes that meet, not one per pair of sources."
  ([sources] (overlapping-sources sources 1e-9))
  ([sources min-overlap]
   (let [floor (double min-overlap)
         tree  (geom/index sources)]
     (into []
           (comp (map-indexed
                  (fn [i source]
                    (let [g (geom/geometry source :source i)]
                      (into []
                            (comp (filter (fn [[j _]] (< i (long j))))
                                  (keep (fn [[j other]]
                                          (let [o ^Geometry (:geometry other)]
                                            (when (>= (geom/overlap-ratio (geom/clip g o) g o)
                                                      floor)
                                              [i j])))))
                            (geom/candidates tree g)))))
                 cat)
           sources))))

(defn empty-ancillary-sources
  "Returns the positions of SOURCES that ANCILLARY measures zero over.

      (empty-ancillary-sources blocks land-cover)
      (empty-ancillary-sources blocks roads {:measure :length})

  A block entirely over water under a land-cover layer, or one with no
  buildings under a footprint layer. `areal.weight/dasymetric` divides by this
  measure, so a source in this list has no denominator and the weighting has no
  answer for it: it refuses by default, and `:on-empty-source :area` weights
  that source by area instead. Reading this first is how to choose between them
  over a whole data set rather than on whichever source the run reached first.

  MEASURE is a key of `areal.weight/measures` or a function, and it has to be
  the one `dasymetric` will be given: a road network measures zero by area over
  every source there is."
  ([sources ancillary] (empty-ancillary-sources sources ancillary {}))
  ([sources ancillary {:keys [measure] :or {measure :area}}]
   (let [measure-in (weight/ancillary-measurer ancillary measure)]
     (into []
           (comp (map-indexed (fn [i source]
                                (when (zero? (measure-in (geom/geometry source :source i)))
                                  i)))
                 (remove nil?))
           sources))))
