<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# areal

[![Clojars Project](https://img.shields.io/clojars/v/com.dcj/areal.svg)](https://clojars.org/com.dcj/areal)
[![cljdoc](https://cljdoc.org/badge/com.dcj/areal)](https://cljdoc.org/d/com.dcj/areal/CURRENT)
[![md-docs](https://img.shields.io/badge/md--docs-included-green)](https://github.com/dcj/codox-md)
[![build-provenance](https://img.shields.io/badge/build--provenance-included-blue)](https://github.com/dcj/build-provenance)

Areal interpolation in Clojure: move a quantity from the polygons that carry it onto the polygons you want it on. Census population from blocks onto H3 cells, employment from tracts onto a noise contour, parcel valuations onto districts.

```clojure
(require '[areal.core :as areal])

(areal/apportion {:sources    blocks     ; [{:geometry <JTS> :properties {...}} ...]
                  :targets    hexagons   ; [{:geometry <JTS>} ...]
                  :quantities {:population  (areal/extensive :population)
                               :jobs        (areal/extensive :jobs)
                               :mean-income (areal/ratio :aggregate-income :households)}})
;; => [{:geometry    <target>
;;      :properties  {:population 1532.4 :jobs 210.0 :mean-income 84000.0}
;;      :areal/cover {:population 1.0 :jobs 1.0 :mean-income 1.0}} ...]
```

A source is a plain map of a JTS geometry under `:geometry` and a map under `:properties`, which is what [`ovid`](https://github.com/willcohen/ovid)'s `Featurelike` extends a map to and what `geo.io/read-geojson` returns, so a feature you already hold is a source with no rename. A target is the same shape, and the apportioned quantities are merged into its `:properties`, where a source's came from, so a result is a source for the next apportionment. Targets come back in the order they arrived, carrying everything else they had.

Each key in `:quantities` is the property to write and its quantity names the properties to read. They are usually the same name, and for a `ratio` they cannot be. All of them move in one pass: the index, the candidate queries and the intersection geometries are what the work is and none of them depends on the quantity. Measured 2026-12-22 over the Santa Cruz fixture, warmed, four quantities in one call cost 1.02 times one quantity where the same four as separate calls cost 4.0 times one.

## Install

```clojure
com.dcj/areal {:mvn/version "0.1.0"}
```

## A quantity has a kind

Population is *extensive*: it sums over area, so half a tract holds about half of it. Average income is not. Multiplying a mean by an area fraction gives a number with no referent, and nothing downstream can tell.

```clojure
(areal/extensive :population)                    ; apportioned and summed
(areal/ratio :aggregate-income :households)      ; both apportioned, then divided
(areal/non-apportionable :median-income)         ; refuses, and says why
```

The Census publishes `B19025` aggregate household income alongside `B11001` households for exactly this reason: a mean can be rebuilt after apportionment, where `B19013` median income cannot be apportioned at all. [doc/quantity-kinds.md](doc/quantity-kinds.md) works through which to reach for and what the ratio reconstruction assumes.

## Weights are normalized by the source

Each source's weight is its own area fraction inside the target, `area(source ∩ target) / area(source)`. Weights are **not** normalized across the sources a target receives, so a target wholly containing two whole sources receives the sum of their values rather than a weighted mean of them. This is areal weighting, and it is what `tobler`'s `allocate_total=False` and the R `areal` package's `weight="total"` compute. A caller arriving from `tobler`'s default, which instead restricts each source to the part the target layer covers, will get different numbers here.

## The weighting is a hook

**`areal/by` is the mechanism; `area` and `dasymetric` are two weightings that happen to ship with it.** Any rule you can write as a function is a weighting:

```clojure
:weight (areal/by (fn [source target] ...))
```

The function receives the source map and the target map **in full** — geometry, `:properties`, and anything else the caller put on either — and returns the share of that *source's* quantity lying in that target, a fraction in `[0.0 1.0]` under the normalization above. So a rule like "distribute a tract's population across hexagons in proportion to each hexagon's own building count" is a weighting, and so is anything else you can compute from the two maps.

The library trusts what the function returns. Nothing checks that one source's weights over its targets sum to at most one; that is the function's to get right, and getting it wrong is how a quantity is invented or lost.

Two things `by` does not do, and what to reach for instead. It does not receive the geometry of the overlap itself, so a rule that needs `source ∩ target` would have to recompute it. And it is called once per overlap, so a scheme that needs to index an ancillary layer would index it repeatedly. Both are what `areal.weight/Weighting` is for: implemented through metadata, it does setup once per run and its function receives the clipped geometry alongside the two maps.

`dasymetric` was written against that hook and nothing else before it shipped, in about fifteen lines, which is the evidence that the hook is the real surface rather than a convenience on the side of one.

## Weighting by where the quantity actually sits

```clojure
:weight (areal/dasymetric land-cover)
:weight (areal/dasymetric roads {:measure :length})
:weight (areal/dasymetric building-points {:measure :count})
```

`dasymetric` replaces one term, `area(s ∩ t) / area(s)` becoming `anc(s ∩ t) / anc(s)`, where `anc` measures a layer that says where the quantity is. A tract that is mostly empty land with a town in one corner has its population spread across the whole of it by area weighting; weighted by the town it goes to the town. Which `:measure` is right is decided by what the ancillary is, not by preference: area for land cover or building footprints, length for a road network, count for building centroids. A road network measured by area is zero everywhere.

An ancillary that finds nothing inside a source has no denominator, and `dasymetric` refuses rather than losing that source's quantity. `areal.check/empty-ancillary-sources` finds them up front, and `:on-empty-source :area` weights those sources by area instead. Nothing can tell whether the ancillary was a good choice: one that correlates poorly makes this worse than area weighting, and only ground truth says which happened.

## What a target's sources do not cover

`:on-partial-cover` chooses, because the method has no answer and only the caller knows the question. `:as-is` returns what the covered part holds. `:scale` extends the covered part's density over the whole target. `:nil` returns nil below `:min-cover`.

Every result carries `:areal/cover`, a map from each key in `:quantities` to the fraction of the target the sources behind it reached, because a value cannot be judged without it: a 0.0 at cover 1.0 means nobody lives there, and a 0.0 at cover 0.0 means nothing is known. A map rather than a number because a result is a target: apportioning a second source set onto these results merges its cover in beside the first's instead of replacing it. It sits beside `:properties` rather than in it, so `:properties` holds the quantities and nothing else.

## Over more targets than fit in memory

Leave `:targets` out and `apportion` returns a transducer over them. The sources are indexed once when it is built, and the index is read-only after that, so one transducer serves any number of reductions.

```clojure
(transduce (comp (areal/apportion {:sources blocks
                                   :quantities {:population (areal/extensive :population)}})
                 (map #(-> % :properties :population)))
           + 0.0
           hexagons)
```

`areal.check/cover` takes the same shape.

## Before trusting a result

`areal.check` answers what apportionment cannot, since a number out of a weighted sum looks the same whether or not the weights meant anything: `planar-area-warning` and `planar-error-bound` for how much the planar areas cost, `cover` for what the sources reached, `degenerate-sources` for geometry that cannot carry a weight, and `overlapping-sources` for sources that would double-count their quantity.

## Areas are planar

`getArea` is planar, and the library computes it in whatever coordinate system the geometry arrives in rather than reprojecting. In a geographic system that is square degrees, which vary with latitude, so a ratio of two of them is near enough over a census block and wrong over a state. The error is bounded by each polygon's *own* latitude span, not by the extent of the set, which is why ten thousand blocks spread across a continent are fine and one state-sized source is not:

| a source spanning  | at latitude | the weight is off by up to |
|--------------------|-------------|----------------------------|
| 0.003°, a block    | 37°         | 0.002%                     |
| 1°, a county       | 37°         | 0.7%                       |
| 10°                | 40°         | 7.6%                       |
| 15°                | 80°         | 75%                        |

`areal.check/planar-error-bound` computes it for a geometry you hold, and `planar-area-warning` reports the polygons past a tolerance that defaults to one percent.

## Requires

Clojure and JTS, which is the whole of it. CI runs the suite on Java 21 and 25.

Built and tested against `org.locationtech.jts/jts-core` 1.18.1. tools.deps has no version ranges, so this cannot enforce a floor; a consumer pinning an older `jts-core` at top level wins. 1.17.1 is the version that matters to such a consumer, since `Polygon.getExteriorRing` narrowed from `LineString` to `LinearRing` there, and nothing in this library calls it.

## License

Copyright © 2026 Clark Communications Corporation. MIT, see [LICENSE](LICENSE).
