<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# areal

[![Clojars Project](https://img.shields.io/clojars/v/com.dcj/areal.svg)](https://clojars.org/com.dcj/areal)
[![md-docs](https://img.shields.io/badge/md--docs-included-green)](https://github.com/dcj/codox-md)
[![build-provenance](https://img.shields.io/badge/build--provenance-included-blue)](https://github.com/dcj/build-provenance)

Areal interpolation in Clojure: move a quantity from the polygons that carry it onto the polygons you want it on. Census population from blocks onto H3 cells, employment from tracts onto a noise contour, parcel valuations onto districts.

Nothing here is implemented yet. [doc/design.md](doc/design.md) is the specification being built from.

## What it is for

```clojure
(require '[areal.core :as areal])

(areal/apportion {:sources  blocks       ; [{:geometry <JTS> :properties {...}} ...]
                  :targets  hexagons
                  :quantity (areal/extensive :population)})
```

## A quantity has a kind

Population is *extensive*: it sums over area, so half a tract holds about half of it. Average income is not. Multiplying a mean by an area fraction gives a number with no referent, and nothing downstream can tell.

```clojure
(areal/extensive :population)                    ; apportioned and summed
(areal/ratio :aggregate-income :households)      ; both apportioned, then divided
(areal/non-apportionable :median-income)         ; refuses, and says why
```

The Census publishes `B19025` aggregate household income alongside `B11001` households for exactly this reason: a mean can be rebuilt after apportionment, where `B19013` median income cannot be apportioned at all.

## Requires

Java 11 or later, and nothing but JTS. Areas are computed in whatever coordinate system the geometry arrives in; see the design document on what that means at latitude.

## License

Copyright © 2026 Clark Communications Corporation. MIT, see [LICENSE](LICENSE).
