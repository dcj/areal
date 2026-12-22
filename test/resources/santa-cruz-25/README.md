# Santa Cruz, 25 H3 cells

An end-to-end apportionment case for `com.dcj/areal`, exported from geo-grid on 2026-12-22, reproducing that repository's population-regression subset verbatim as it stood on that date.

| | |
|---|---|
| cells | 25, H3 resolution 8 |
| blocks | 356, every 2010 Decennial block intersecting any cell |
| total, truncated per block | 12,583 |
| total, exact | 12,706.899846 |

`cells.csv` carries the H3 index, the count of contributing blocks, both expected totals, and the cell as WKT. `blocks.csv` carries the GEOID, the population and the block as WKT, and nothing else: `:population` is the only property apportionment reads.

**THE TWO TOTALS DIFFER BY 123.9 AND BOTH ARE CORRECT.** The per-block column truncates each block's contribution to a long before summing, so a block loses up to one person per cell it touches. The exact column is the same arithmetic without that truncation. A library returning doubles should assert the exact column. **Both columns are fixed properties of this fixture rather than descriptions of any current caller:** what a downstream repository rounds, and when, is its own decision and changes without this file changing.

Geometries are EPSG:4269 as the source file carries them, and areas are computed planar in degrees.
