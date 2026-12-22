(ns areal.geometry
  "The JTS layer: the geometry operations an apportionment is built from.

  A caller wants areal.core. This namespace is the seam between that and
  org.locationtech.jts, and it is public so that areal.weight, areal.core and
  areal.check can each reach the same primitives rather than carry their own.

  Everything here takes and returns JTS geometries in whatever coordinate
  system they arrive in. Areas are planar; see areal.check."
  (:import (org.locationtech.jts.geom Geometry)
           (org.locationtech.jts.index.strtree STRtree)
           (org.locationtech.jts.operation.union UnaryUnionOp)))

;; ---------------------------------------------------------------------------
;; A geometry off a map

(defn geometry
  "Returns the JTS geometry M carries under :geometry.

  Refuses a map without one, and a :geometry that is not a JTS Geometry, since
  the alternative is a ClassCastException from inside a reduce with nothing in
  it to say which of the caller's polygons was wrong. ROLE and I name the
  offender: a keyword such as :source and its position in the sequence."
  ^Geometry [m role i]
  (let [g (:geometry m)]
    (cond
      (nil? g)
      (throw (ex-info (str (name role) " " i " has no :geometry")
                      #:areal{:kind :geometry :role role :index i :value m}))

      (not (instance? Geometry g))
      (throw (ex-info (str (name role) " " i "'s :geometry is a "
                           (.getName (class g)) ", not a JTS Geometry")
                      #:areal{:kind :geometry :role role :index i :value g}))

      :else g)))

(defn area
  "Returns G's planar area in the units of its own coordinate system, squared."
  ^double [^Geometry g]
  (.getArea g))

;; ---------------------------------------------------------------------------
;; The index

(defn index
  "Returns an STRtree over SOURCES, holding each as a [index source] pair.

  Built eagerly, because an STRtree refuses an insert after its first query, and
  so does every other call that reads it: size, depth and remove each build it
  first, so a figure logged mid-load seals the tree against the rest of the
  sources. Build once, then query.

  Sources arrive in the caller's order and the pair carries the position so a
  later refusal can name it. An EMPTY geometry is refused here rather than left
  out: it has a null envelope, which STRtree.insert discards without a word, so
  a source that is no shape at all would take its quantity with it and read
  afterwards exactly like a source that lies outside every target.
  `areal.check/degenerate-sources` finds them before this does."
  ^STRtree [sources]
  (let [tree (STRtree.)]
    (dorun
     (map-indexed (fn [i source]
                    (let [g (geometry source :source i)]
                      (when (.isEmpty g)
                        (throw (ex-info (str "source " i " is an empty "
                                             (.getGeometryType g)
                                             ", which can carry no quantity")
                                        #:areal{:kind :degenerate-source
                                                :role :source :index i
                                                :geometry-type (.getGeometryType g)
                                                :value source})))
                      (.insert tree (.getEnvelopeInternal g) [i source])))
                  sources))
    (.build tree)
    tree))

(defn candidates
  "Returns the [index source] pairs whose envelope meets TARGET's, as a vector.

  An envelope hit is not an intersection: the geometry test is still to come.
  It is the whole of what the index buys, which is that the test is run over a
  handful of sources rather than all of them."
  [^STRtree tree ^Geometry target]
  (vec (.query tree (.getEnvelopeInternal target))))

;; ---------------------------------------------------------------------------
;; The overlap

(defn geometry-collection?
  "True where G is a heterogeneous GeometryCollection rather than a Multi- type.

  It matters because `Geometry.covers` refuses one: it throws
  IllegalArgumentException, \"Operation does not support GeometryCollection
  arguments\", and only when the other geometry is not axis-aligned, since
  `covers` short-circuits on `isRectangle` first. So a collection apportions
  against a square target and throws against a hexagon. `disjoint` and
  `intersection` both handle one, so dropping the `covers` fast path is the
  whole of what it needs. MultiPolygon, which is what census blocks arrive as,
  is a subclass of GeometryCollection and is NOT this."
  [^Geometry g]
  (= "GeometryCollection" (.getGeometryType g)))

(defn clip
  "Returns the part of SOURCE lying inside TARGET, or nil where they are disjoint.

  SOURCE itself where TARGET covers it, which is both the answer and the fast
  path: a covered source needs no intersection computed. Disjoint returns nil
  rather than the empty geometry JTS would give, so a caller can skip it
  without an area test."
  ^Geometry [^Geometry target ^Geometry source]
  (cond
    (and (not (geometry-collection? target))
         (not (geometry-collection? source))
         (.covers target source))  source
    (.disjoint target source)      nil
    :else                          (.intersection source target)))

(defn covered-area
  "Returns the area of the union of CLIPPED, the parts of a target its sources reach.

  The union rather than the sum, because sources that overlap each other count
  their shared ground once in the first and twice in the second. Census blocks
  do not overlap and a sum would do; parcels, service territories and
  hand-drawn study areas do, and a cover figure over 1.0 reads as a bug in the
  library rather than in the data."
  ^double [clipped]
  (let [gs (remove nil? clipped)]
    (case (count gs)
      0 0.0
      1 (.getArea ^Geometry (first gs))
      (.getArea (UnaryUnionOp/union ^java.util.Collection (vec gs))))))

;; ---------------------------------------------------------------------------
;; Extent

(defn latitude-span
  "Returns G's extent along the y axis as [min max], or nil where G is empty.

  Named for latitude because that is what y is in the geographic coordinate
  systems this matters in, and it matters only there: see areal.check."
  [^Geometry g]
  (when-not (.isEmpty g)
    (let [e (.getEnvelopeInternal g)]
      [(.getMinY e) (.getMaxY e)])))

(defn overlap-ratio
  "Returns CLIPPED's area as a fraction of the smaller of SOURCE and TARGET.

  This is the sliver test, and it is a question about geometry rather than
  about the quantity, so it is the same question whatever the weighting.

  A SLIVER IS SMALL AGAINST BOTH POLYGONS. The weight alone cannot tell one
  apart from a small target lying wholly inside a large source, whose weight is
  also tiny and is exactly right: a target a few tens of meters across inside a
  source ten degrees on a side has a weight near 7e-10, and a threshold on the
  weight discards it along with the noise. Against the smaller polygon that
  case reads 1.0, because the target is entirely inside, while a boundary
  digitized 1e-9 degrees out of true reads about 3e-7 against both."
  ^double [^Geometry clipped ^Geometry source ^Geometry target]
  (if (nil? clipped)
    0.0
    (let [smaller (Math/min (.getArea source) (.getArea target))]
      (if (zero? smaller)
        ;; A polygon with no area is not a sliver, it is a degenerate one, and
        ;; the weighting is where that gets named rather than quietly dropped.
        1.0
        (/ (.getArea clipped) smaller)))))

(defn cover-fraction
  "Returns how much of TARGET its CLIPPED overlaps reach, as a fraction of its area.

  Clamped at 1.0. The union cannot exceed the target's own area in exact
  arithmetic, so anything over is two area computations disagreeing in their
  last bits: measured over the Santa Cruz fixture, a fully covered cell comes
  back as 1.0000000000006 before clamping. A fraction that can exceed one is
  no use to a caller deciding whether a target is covered."
  ^double [^Geometry target clipped]
  (let [whole (.getArea target)]
    (if (zero? whole)
      0.0
      (Math/min 1.0 (/ (covered-area clipped) whole)))))

(defn length
  "Returns G's planar length in the units of its own coordinate system.

  Zero for a polygon's interior and for a point, and the perimeter for a
  polygon, which is why a line ancillary has to be lines rather than the
  outlines of something."
  ^double [^Geometry g]
  (.getLength g))

(defn count-of
  "Returns how many of GEOMETRIES are not nil, for counting an ancillary's features.

  `clip` returns nil where two geometries are disjoint, so a count of what
  survives clipping is a count of the ancillary features inside a region. A
  point either is inside or is not, which is what makes counting the right
  measure for one and area the wrong one."
  ^double [geometries]
  (double (count (remove nil? geometries))))
