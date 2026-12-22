<!--
SPDX-FileCopyrightText: 2026 Clark Communications Corporation
SPDX-License-Identifier: MIT
-->

# A quantity has a kind

Half the quantities you might want to move cannot be moved by area, and the number that comes out of moving one looks exactly like the number that comes out of moving one that can. That is the whole reason this library takes a quantity as a value rather than as a property key.

| kind | reach for it when | what it does |
|---|---|---|
| `(extensive :k)` | the quantity sums over area: a count of people, households, housing units, jobs, dollars | apportions by weight and sums |
| `(ratio :num :den)` | the quantity is a mean, a rate, a density or a share, and the two quantities it was computed from are also published | apportions numerator and denominator separately, divides at the end |
| `(non-apportionable :k)` | the quantity is a median, a percentile or a mode | refuses, naming the quantity |

## Why an average cannot be apportioned by area

Half a tract holds about half its population, so half its population is a meaningful answer. Half a tract does not hold half of its average income. Multiplying a mean by an area fraction produces a number with no referent, and nothing downstream can detect that: it has the right units, the right magnitude, and no way to announce itself.

So reach past the mean to the quantities it was built from. The Census publishes `B19025`, aggregate household income, alongside `B11001`, households, for exactly this reason. Apportion both and divide:

```clojure
{:mean-household-income (areal/ratio :B19025 :B11001)}
```

The key is the property to write and the quantity names the two to read, which for a ratio can never be one name.

`B19013`, median household income, is published too, and it is the one to avoid. No weighting recovers a median from published aggregates, because a median is a statement about the order of the values inside a tract and apportionment only ever sees their total. `(non-apportionable :B19013)` says so as a value you can hold and pass around, rather than as a warning in a docstring nobody reads.

## What the ratio reconstruction assumes

Writing `r(s)` for a source's own ratio, the result is

```text
value(t) = sum over s of num(s) * w(s,t)   /   sum over s of den(s) * w(s,t)
```

which rearranges to a mean of the source ratios `r(s)` weighted by the **denominator** each source apportions into the target. The assumption underneath is that numerator density and denominator density are each uniform within a source, which is to say that the ratio itself is constant within a source. That is the same shape of assumption area weighting already makes, and it is the one to think about when the sources are large.

This differs from the intensive form other implementations offer, which is an **area**-weighted mean of the source ratios. The two agree only where denominator density is constant across the contributing sources. Where it is not, they diverge sharply: two sources each contributing half their area, one holding 10 households and \$600,000, the other 100 households and \$1,200,000, give \$16,363.64 from the denominator-weighted form and \$36,000 from the area-weighted one. The first is the mean income of the households actually in the target; the second is the mean of two tract means, which is a figure about tracts rather than about households.

## Where the number is nil

A `ratio` returns nil when its denominator apportions to zero, which happens for a tract with no households, for a target no source reaches, and for a target whose every contribution was dropped as a sliver. A tract with no households is published data rather than a programmer error, so this is a value and not an exception.

A small nonzero denominator is the harder case: a target whose only contributions amount to a hundredth of a household yields a mean of implausible magnitude, and it arrives as an ordinary number. Read `:areal/cover` alongside the value, and treat a ratio over a thinly covered target the way you would treat any mean over a sample of one.

## The weighting is separate from the kind

A quantity's kind says how its parts combine; the weighting says what share of a source lands in a target. They are independent, and either can be changed without the other. `areal/by` takes any function of the source map and the target map, so a rule you can compute from their geometry or their `:properties` is a weighting; `areal.weight/area` and `areal.weight/dasymetric` are two that ship. See the README.

## Finding the denominator

Population density and percent of a group are ratios whose denominators are usually sitting somewhere you can reach. Density is a count over an area, and the area is something you can compute from the geometry you already hold, so `(ratio :population :area)` moves a density correctly. A percentage is a part over a whole, and the Census publishes the part and the whole as counts for most of them. Finding the denominator is the move, and it is almost always available.
