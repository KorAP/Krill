# Parallel counting in Krill 1.0: benchmarks on DeLiKo and DeReKo

Gerrit [12593](https://korap.ids-mannheim.de/gerrit/c/KorAP/Krill/+/12593): once the page of a search is full,
the matches of the remaining segments are counted by up to `krill.search.threads` threads
(default 1, i.e. serial as before). Corpus statistics are summed the same way.

Sections 1–3 (DeLiKo): korap.dnb.de (96 cores, 1.5 TB RAM, indexes on an NFS share), 29 November 2026,
with a `llama-server` of another user occupying about 45 cores throughout. Page of 25 matches,
total counted (no cutoff). Every configuration gave the same totals.

## 1. Krill alone, same index, same cache state

DeLiKo 2027-alpha index (Krill 1.0, 306,380 texts, 22.4 billion tokens, 513 segments).
A fresh `KrillIndex` per run, so Krill's own result cache is empty; a warm-up run before the
measured ones, so the OS cache is in the same state for all thread counts.

| query | 1 thread | 4 threads | 24 threads¹ | 48 threads |
|---|---:|---:|---:|---:|
| `[s:Liebe]` (4.5 M matches) | 1.4 s | 0.7 s | 0.7 s | 0.6 s |
| `[s:der]` (296 M) | 10.7 s | 1.6 s | 1.0 s | 0.8 s |
| `[s:in][s:der]` (34 M) | 21.3 s | 4.9 s | 1.7 s | 1.3 s |
| `/s:.*keit/` (19.7 M) | 27.0 s | 14.3 s | 16.1 s | 11.3 s |
| corpus statistics | 0.4 s | 0.4 s | 0.4 s | 0.3 s |

¹ From a second run right afterwards (`48,24,48`), whose 48-thread times were within 0.1–1.1 s
of those of the first run.

![Speedup by number of threads](parallel-counting/threads.svg)

Serial times vary between runs: in a run in the morning, `[s:der]` took 5.9 s serially, so the
speedup of 4 threads for it (more than 4) is overstated here. The gain levels off at about 24 threads; 48 threads help mostly with several users at once (section 2).
About 11 s of the regex query are not spent counting (presumably expanding the regex), which stays serial.

## 2. Concurrent users

32 clients at the same time, 4 queries each, 128 different queries of the form `[s:in][s:der]`
(prepositions × determiners), all uncached in Krill; the serial run was repeated after the parallel
ones, so all runs shown had the same OS cache state.

| threads | throughput | median | 90 % below | slowest |
|---:|---:|---:|---:|---:|
| 1 | 3.3 queries/s | 4.7 s | 12.1 s | 20.3 s |
| 16 | 5.5 queries/s | 5.0 s | 6.9 s | 8.1 s |
| 48 | 8.1 queries/s | 3.6 s | 4.5 s | 5.6 s |

![Response times and throughput with 32 concurrent clients](parallel-counting/load.svg)

## 3. Practical test: DeLiKo vs. DeLiKo-alpha

The public instances through their API, as a user sees them:

- **DeLiKo**: Kustvakt 1.4.1, Krill 0.67 (Lucene 5, serial), index 2026 (306,380 texts, 22.0 billion tokens);
- **DeLiKo-alpha**: Kustvakt 1.4.1 with Krill 1.0 (Lucene 10, 12575 + 12593), `krill.search.threads = 48`,
  index 2027-alpha (306,380 texts, 22.4 billion tokens).

So this compares Krill 0.67 with Krill 1.0 including parallel counting, not parallel counting alone.
Measured with an earlier Python version of `compare-instances.R --warm` (same procedure). Equal warm-up: every query first ran once on both instances in the virtual corpus `pubDate since 1000`,
which reads the same index data but is a different entry in the result caches, then once without it
(measured). Every query was new to the instances; the instance that ran first alternated. Timeout 220 s.
In the OS cache (`fincore`), DeLiKo had 100 GB of its index before, 112 GB after the warm-up and
118 GB after the measurement; DeLiKo-alpha about 500 GB throughout (it had been written and benchmarked
that day).

| query | DeLiKo | DeLiKo-alpha | factor |
|---|---:|---:|---:|
| `[orth=aber]` | 1.3 s | 0.3 s | 4 |
| `[orth=Vater]` | 0.4 s | 0.2 s | 2 |
| `[orth=Zeit]` | 0.6 s | 0.2 s | 3 |
| `[tt/l=kommen]` | 1.1 s | 0.2 s | 6 |
| `[orth=hatte][orth=er]` | 11.3 s | 0.6 s | 19 |
| `[orth=noch][orth=einmal]` | 4.2 s | 0.4 s | 11 |
| `[orth=so][orth=viel]` | 4.3 s | 0.4 s | 11 |
| `[orth=Stadt][orth=und]` | 9.3 s | 0.6 s | 16 |
| `[tt/p=VAFIN][tt/p=PPER]` (170 M matches) | 104.1 s | 5.9 s | 18 |
| `[orth=".*heit"]` (23 M matches) | timeout (22.4 M counted) | 11.1 s | > 20 |

![Response times of DeLiKo and DeLiKo-alpha per query](parallel-counting/deliko-vs-alpha-warm.svg)

Without the equal warm-up, i.e. with the DeLiKo index mostly read from the NFS share, typical
searches took 20–65 s on DeLiKo and 0.6–2.5 s on DeLiKo-alpha: most of that difference was the cache.

The number of matching texts is slightly higher on alpha also because Krill 0.67 skipped the first
matching text of every segment but the first (fixed in 12575).

## 4. Practical test on DeReKo: main instance vs. test instance

The same comparison on DeReKo at korap.ids-mannheim.de, 29–30 November 2026, two servers of the same kind
(24 cores, 125 GB RAM each, so only a small part of the 3.5 TB indexes fits into the OS cache):

- **main**: Kustvakt 1.4, Krill 0.66 (Lucene 5, serial), index 2026-08-05 on the local SSD;
- **test** (`/instance/test-docker/`): Kustvakt 1.4.1 with Krill 1.0 (12575 + 12593 + 12602),
  `krill.search.threads = 20`, index 2026-11-28 (92.8 million texts, 839 segments), first on an NFS
  share (1 Gbit/s), then copied to the local SSD.

The indexes differ in their texts, so totals differ by up to 10 %. Every query ran once per instance;
requests are stopped by the proxy after 120 s. *Cold*: queries new to both instances, without warm-up;
*warm*: with the equal warm-up of section 3.

| run | simple queries: main | test | factor | regex query: main | test |
|---|---:|---:|---:|---:|---:|
| test index on NFS, cold | 4.9–17.5 s | 65–117 s | ×0.04–0.2 | > 120 s | 109 s |
| test index local, cold¹ | 5.1–12.8 s | 0.7–2.7 s | ×3–7 | > 120 s | 4.2 s |
| test index local, warm | 4.6–9.9 s | 0.06–0.29 s | ×26–79 | > 120 s | 1.1 s |

¹ Partly warm: about 92 GB of the index that had just been copied were still in the OS cache.

![DeReKo main vs. test instance, test index local, cold](parallel-counting/dereko-local-cold.svg)

![DeReKo main vs. test instance, test index local, warm](parallel-counting/dereko-local-warm.svg)

With the index on NFS, the test instance was 5–25 times *slower*: parallel counting needs the index
data at a rate a 1 Gbit/s link (about 120 MB/s) cannot deliver, so a cold search is bound by I/O.
The main instance never answered in less than about 4.6 s, even for searches the test instance
answered in 0.1 s; its time per request seems to have a floor, which inflates the warm factors.
The tables are in [results/](parallel-counting/results/) (`dereko-*.tsv`, including the NFS run with
warm-up, during which the test instance was still partly reading from NFS).

## Reproducing

The programs are in [parallel-counting/](parallel-counting/); they write TSV tables, the measured
ones are in [parallel-counting/results/](parallel-counting/results/):

- section 1: `java -cp target/Krill-Indexer.jar ParBench.java <index> 48,1,4,48 > threads.tsv`
  (the first thread count is the warm-up run);
- section 2: `java -cp target/Krill-Indexer.jar LoadBench.java <index> 1,16,48,1 32 4 > load.tsv`
  (thread counts, clients, queries per client);
- sections 3 and 4: `Rscript compare-instances.R --warm <name>=<KorAP URL> <name>=<KorAP URL> <query>... > comparison.tsv`
  (R with RKorAPClient and tidyverse; without `--warm` it measures the instances as they are,
  `--plot <file.svg>` also draws the chart);
- charts: `Rscript plot-benchmarks.R results` draws `threads.svg`, `load.svg` and one chart per
  comparison table (ggplot2, patchwork).
