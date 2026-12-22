# Santa Cruz, 25 H3 cells

An end-to-end apportionment case for `com.dcj/areal`, exported from geo-grid on 2026-12-22 by `scripts/export_areal_fixture.clj`, which reproduces `test/geo_grid/population_regression.clj`'s subset verbatim.

| | |
|---|---|
| cells | 25, H3 resolution 8 |
| blocks | 356, every 2010 Decennial block intersecting any cell |
| total, truncated per block | 12,583 |
| total, exact | 12,706.899846 |

`cells.csv` carries the H3 index, the count of contributing blocks, both expected totals, and the cell as WKT. `blocks.csv` carries the GEOID, the population and the block as WKT, and nothing else: `:population` is the only property apportionment reads.

**THE TWO TOTALS DIFFER BY 123.9 AND BOTH ARE CORRECT.** geo-grid truncates each block's contribution to a long before summing, in `population-contribution-of-feature`, so each of the 356 blocks loses up to one person per cell it touches. The exact column is the same arithmetic without that truncation. A library returning doubles should assert the exact column; 12,583 is what geo-grid reproduces and what its regression prints.

Geometries are EPSG:4269 as the source file carries them, and areas are computed planar in degrees, which is what geo-grid does.
