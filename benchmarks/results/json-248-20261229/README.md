# JSON after the static plan work

This capture of [TruffleData `3990ab81`](https://github.com/elide-dev/truffledata/commit/3990ab812843040296099c74913555cad1abaa9b)
measures the one-pin JSON plan with Myna 0.31.0. The original ID
`7f1f36c9` in the manifests predates sign-off and has the same tree. It is the baseline for
the [retained reader comparison](../close-248-20261229/). See the
[plan experiments](../json-arena-20261229/) for the effect of the binder
and the [previous campaign](../myna-0.31.0/) for the controls and machines.

| Host | Scored processes | Parse and read vs fastjson2 | Retained reads vs Jackson | Retained peak RSS vs Jackson | Static vs runtime opening |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Linux amd64](linux-amd64/json/scoreboard.tsv) | 136 | 1.48× faster | 10.00× faster | +8.4% | 2.68× faster |
| [macOS arm64](macos-arm64/json/scoreboard.tsv) | 132 | 1.30× faster | 9.23× faster | +16.2% | 2.24× faster |

Each comparison uses four pairs of fresh Native Image processes with
rotating, reversed order. All engines check the same result. The original
projected reader beat all external ingest controls on each of the three
metrics in every pair. Retained reads visit 32 previously decoded rows
from a compiled guest loop. Peak RSS covers process startup, preparation,
compilation and warmup as well as the timed work. The high-water mark
does not measure the live size of the 32 documents.

Independent instrumented replays cover the two readers shown for each
workload. [Linux](linux-amd64/json/profiles.json.gz) recorded 3,073 samples
with no unresolved leaves. [macOS](macos-arm64/json/profiles.json.gz)
recorded 4,510 with 38 unresolved. On macOS the projected reader's
first-tier graph grew to 954 nodes compared with 188 for Jackson.
Jackson reads each document through a host call. The projected reader
specialized the field accesses in both tiers.

The tables use medians of ratios within each pair. The scoreboards show
the strongest rival per metric, so the RSS column there can compare
against DSL-JSON. The chart comparisons above hold the fastest external
reader by median elapsed time fixed across the three metrics.
Each manifest records the original and portable sample digests.
