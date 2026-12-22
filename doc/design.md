# com.dcj/areal

Areal interpolation in Clojure: move a quantity from the polygons that carry it onto the polygons you want it on.

## 1. The artifact

| | |
|---|---|
| coordinates | `com.dcj/areal` |
| repository | `github.com/dcj/areal`, working copy `~/projects/dcj-clj/repo/areal`, shadow `~/projects/dcj-clj/shadow-repo/areal` |
| namespace root | `areal` |
| scaffolding | copied from `~/projects/dcj-clj/repo/us-census` |

`areal` names the method rather than a use. `apportion` reads as the verb and would have been the alternative; `dasymetric` names one weighting scheme and would be wrong on the tin. Clojars carries nothing under any of them, queried 2026-12-22.

## 2. What it is for

A quantity is published on one set of polygons and wanted on another. Census population arrives on blocks and is wanted on H3 cells. Employment arrives on tracts and is wanted on a noise contour. Parcel valuations are wanted per district.

The operation is the same in each case, and it is the whole of the library: for each target polygon, find the sources that intersect it, compute each source's weight inside it, and combine the source values by those weights.

```clojure
(require '[areal.core :as areal])

(areal/apportion {:sources  blocks          ; [{:geometry g :properties {...}} ...]
                  :targets  hexagons
                  :quantity (areal/extensive :population)})
;; => [{:geometry <target> :value 1532} ...]
```

## 3. The distinction the library exists to enforce

**A QUANTITY HAS A KIND, AND HALF OF THEM CANNOT BE APPORTIONED BY AREA.**

An *extensive* quantity sums over area: population, households, housing units, aggregate income, a count of people in an ethnic category. Half a tract holds about half its population, so an area share is meaningful.

An *intensive* quantity does not: average income, median income, population density, percent of a group. Half a tract does not hold half of its average income. Multiplying one by an area fraction produces a number with no referent, and nothing downstream can tell that it is meaningless.

So the quantity is a value, not a key:

```clojure
(areal/extensive :population)
;; apportioned by weight and summed

(areal/ratio :aggregate-income :households)
;; numerator and denominator apportioned separately, divided at the end

(areal/non-apportionable :median-income)
;; refuses, naming the quantity and why
```

The ratio case is the one that makes the library worth publishing rather than copying. The Census publishes `B19025` aggregate household income and `B11001` households precisely so that a mean can be rebuilt after apportionment; a library that only knew how to multiply would invite the user to apportion `B19013` median income instead and would be silently wrong.

`non-apportionable` exists so that the refusal is a value a caller can hold and name, rather than a note in a docstring. A median cannot be recovered from published aggregates by any weighting, and saying so in the type is better than saying so in prose nobody reads.

## 4. The weight

Area is the default and the weakest assumption in the method: it says the quantity is uniform inside each source polygon. That is defensible for census blocks, which are small and drawn around population, and poor for tracts.

The weight is therefore a parameter:

```clojure
:weight areal/area                       ; default
:weight (areal/dasymetric ancillary)     ; weight by another layer's coverage
:weight (areal/by (fn [source target] ...))
```

`area` ships in 0.1.0. `dasymetric` is 0.2.0 and is the reason the weight is a parameter from the start: distributing by land cover, building footprints or road length is the standard improvement and it changes no other part of the call.

A WEIGHT IS NORMALIZED BY THE SOURCE, NOT BY THE TARGET. It is the share of that source's own area lying in the target, `area(source and target) / area(source)`, and nothing divides by what the target receives, so a target wholly containing two whole sources gets the sum of their values. Dividing by the target's overlaps instead returns a weighted MEAN of the source values, which is the right arithmetic for a density and the wrong arithmetic for a count; `areal.core` refuses to apportion a density at all, so this is the only normalization the library has. In the literature the property this buys is called mass preserving.

A target the sources do not cover returns what the covered part gives rather than silently scaling up. Whether that is right depends on the question, so `:on-partial-cover` chooses: `:as-is`, `:scale`, or `:nil`. `:scale` multiplies every weight by `1 / cover`; the scaled weights do not sum to one and it is not a normalization.

## 5. The data shape

**NO FEATURE TYPE.** A source is a map carrying `:geometry`, a JTS geometry, and `:properties`, a map. A target is a map carrying `:geometry`. Anything else on either map is carried through untouched.

`:properties` RATHER THAN A NAME OF OUR OWN, because that is what the maps a caller already holds are keyed on. `ovid`'s `Featurelike` extends to a plain map as `{:geometry g :properties m}`, verified at `ovid/feature.clj:259-261`, and `geo.io/read-geojson` returns `{:geometry :properties}`, verified 2026-12-22. GeoJSON names it the same. So a feature a caller has is a source without a rename, which is what makes "a plain map satisfies it" true rather than nearly true.

The library reads only the keys a quantity names, so what else sits in `:properties` is the caller's business.

That is deliberate. `geo-grid`'s version of this takes `ovid.feature` maps and calls `aurelius.jts`, both pinned to git SHAs of one person's forks, which cannot appear in a published artifact's dependencies. Taking plain maps of JTS geometries leaves the feature abstraction to the caller: an ovid user calls `feature/geometry` and `feature/properties` on the way in and `feature/update-properties` on the way out, in four lines they own.

The five JTS operations the current implementation needs are `covers`, `disjoint`, `intersects`, `intersection` and `getArea`, all methods on `org.locationtech.jts.geom.Geometry`. `aurelius.jts` wraps them and adds nothing this needs.

## 6. Dependencies

Clojure and `org.locationtech.jts/jts-core`. Nothing else.

That is what makes this publishable now. The geospatial stack design defers a general library behind PROJ; areal interpolation needs no projection, no database, no native code, so it does not sit behind that gate.

JTS version: `getExteriorRing` changed its return type between 1.16 and 1.18, which bit a consumer of this family this month. Pin a floor rather than an exact version and state the floor in the README.

## 7. Correctness, and what the library will not pretend

**AREAS ARE COMPUTED IN THE COORDINATE SYSTEM THE GEOMETRY ARRIVES IN.** JTS `getArea` is planar. In EPSG:4326 the result is square degrees, which vary with latitude, so a ratio of two such areas is near enough over a census block and wrong over a state. The library computes the ratio and says so; it does not reproject, because that is PROJ's job and PROJ is behind a gate. `areal.check/planar-area-warning` reports the latitude span of a target set so a caller can see when the assumption is thinning.

**Slivers.** Two polygons sharing a boundary produce intersections of near-zero area from floating-point noise. A weight below `:min-weight`, default 1e-9, is dropped rather than contributing.

**Truncation is the caller's.** `geo-grid` truncates an apportioned population to a long, which is right for people and wrong for income. The library returns a double and leaves rounding to the caller, who knows what the quantity is.

## 8. What is out of scope

H3 cell generation. A caller who wants hexagonal targets produces them and passes polygons; `uber/h3` and `util.hex` already do that, and taking a dependency on either would tie this to one tessellation.

Fetching anything. `com.dcj/us-census` supplies census quantities and TIGERweb geometry; this takes what it is given.

Reprojection, per section 7.

## 9. The API

| namespace | holds |
|---|---|
| `areal.core` | `apportion`, the quantity constructors, the weight constructors |
| `areal.weight` | `area`, `dasymetric`, `by`, and the normalization rules |
| `areal.geometry` | the JTS seam: reading a geometry off a map, the index and its queries, the overlap and its area, and extent |
| `areal.check` | the planar-area warning, cover reports, and the sliver threshold |

`apportion` is the only entry point a first-time caller needs. It takes one map and returns a vector of targets with their apportioned values, in the order the targets arrived.

`areal.geometry` is public because the other three require it: every call into JTS goes through it, so the dependency sits behind one namespace. The alternative was the same JTS calls written out in three places, or a cycle between `areal.core` and `areal.check`.

**A SPATIAL INDEX IS PART OF 0.1.0, NOT AN OPTIMIZATION OF IT.** The existing implementation is O(targets x sources) in geometry tests, and the measured curve is that and nothing better: 1,012 H3 resolution-8 cells against 86,365 census blocks took 12.8 s, and 8,056 cells against the same blocks took 101.6 s. Eight times the targets, eight times the cost, on an Apple M4 Max, measured 2026-12-22.

So county scale is seconds and the index is about the scale above it. Resolution 9 is seven cells for every cell at 8, which on the measured linearity projects the same area to roughly twelve minutes; that is arithmetic on the two figures above rather than a third measurement. A caller who moves one quantity onto a finer grid is the caller this library exists for, and the naive form makes them wait in proportion to the product.

JTS supplies `STRtree`; the sources go in it once and each target queries its envelope. `covers?` and `disjoint?` stay as fast paths inside the candidate set.

This follows `doc/stack-design.md` in `org.aircraft-noise/definitions`, which reaches the same conclusion for the same reason.

## 10. Migration for geo-grid

`geo-grid.population` becomes a thin adapter: convert ovid features to source maps, call `apportion`, write the result back as a property. `fractional-containment-of-feature`, `population-contribution-of-feature` and `hexagon-population` leave the repository.

It also dissolves `geogrid-epv`. That issue is that H3 index production lives in the notebook, so the pure pipeline cannot be driven from a script. With targets passed in as polygons, the pipeline takes whatever the caller produced and the question stops being the library's.

The regression that guards the move already exists in shape: the apportioned total over the Santa Cruz test set is 12,583 across 25 cells, and the before-and-after comparison is the deliverable, the same way the us-census swap was proved by snapshotting 3,994 joined populations.

## 11. Where this sits against the geo-library unification, which is TBD

**THE EXISTING PLAN PUTS AREAL INTERPOLATION SOMEWHERE ELSE, AND THAT HAS TO BE SETTLED BEFORE ANY OF THIS IS BUILT.**

`~/projects/acn/repo/definitions/doc/stack-design.md` is the family's geospatial plan. Its Scope section absorbs `ovid` whole, takes `intersects?`, `covers?`, `disjoint?`, `intersection` and `get-area` from `aurelius`, and then says areal interpolation comes in too, naming it generic and noting that only a literal property key makes the current implementation census-specific. So the unified core is already its designated home.

What that plan also records: modernizing `factual/geo` is about a dozen changed lines once `GeoCoord` becomes `LatLng` and `H3Core` becomes `H3CoreV3`, and the general library is deferred behind PROJ, which `net.willcohen/proj` 0.1.0 did not deliver as of 2026-12-07.

The two readings, and they lead to different work:

**Absorbed.** Areal interpolation is a namespace of the unified core, sharing its protocols and its JTS predicates. One home, no duplication, and it waits for the core.

**Separate, and depended on.** `com.dcj/areal` ships now against JTS alone, and the core depends on it when it arrives rather than containing it. That is consistent with the plan's own instinct to keep separate artifacts "so that the part which can rot is not in the part which cannot": this part cannot rot, since it is arithmetic over JTS and needs no PROJ, no database and no native code.

The second is why this design exists as written. It is not obviously right, and the deciding question is whether the unified core will reach Clojars before anything needs areal interpolation in public.

The five `aurelius` operations this needs are exactly the five the plan takes from `aurelius`, and the plan's "a plain map satisfies it" is the same decision as section 5's no-feature-type. So the two designs agree on substance and differ only on packaging. Nothing here forecloses absorption later.

## 12. Plan

0. Repository and shadow, scaffolding copied from `us-census`, CI green on an empty suite.
1. `areal.core/apportion` with `extensive`, `area` and the `STRtree`, and a test suite of hand-computed overlaps: wholly inside, wholly outside, half, 10%, 90%, and sources larger than the target. Those cases exist in `geo-grid`'s containment check and move here.
2. `ratio` and `non-apportionable`, with a test that a mean rebuilt from apportioned aggregate and count matches a hand-computed figure, and that a median refuses.
3. `:on-partial-cover` and the sliver threshold, with a test for a target the sources half cover.
4. `areal.check` and the planar-area warning.
5. README, CHANGELOG, cljdoc, 0.1.0 to Clojars.
6. The `geo-grid` adapter, proved by the before-and-after comparison.

0.2.0 is `dasymetric`, which changes no signature.
