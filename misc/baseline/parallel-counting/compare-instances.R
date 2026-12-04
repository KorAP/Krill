#!/usr/bin/env Rscript
# Compares the search speed of two KorAP instances through their API, as users of RKorAPClient see it:
# every query runs once per instance and counts all hits; the instance that runs first alternates.
# Queries should be new to both instances, so that no result cache answers them.
#
# With --warm, every query first runs on both instances in the virtual corpus "pubDate since 1000",
# which reads the same index data but is a different entry in the result caches, so that both
# instances have the data of the query in memory before it is measured.
# With --plot <file>, it also draws the results (see plot-benchmarks.R).
#
# usage: Rscript compare-instances.R [--warm] [--plot <file.svg>] <name>=<KorAP URL> <name>=<KorAP URL> <query>... > results.tsv
# e.g.:  Rscript compare-instances.R --warm --plot deliko.svg DeLiKo=https://korap.dnb.de/deliko/ \
#          DeLiKo-alpha=https://korap.dnb.de/deliko-alpha/ aber Vater '[tt/l=kommen]' 'hatte er'
suppressPackageStartupMessages({
  library(RKorAPClient)
  library(tidyverse)
})

args <- commandArgs(trailingOnly = TRUE)
warm <- "--warm" %in% args
plot_file <- if ("--plot" %in% args) args[which(args == "--plot") + 1] else NA
args <- args[!args %in% c("--warm", "--plot", plot_file)]
stopifnot("usage: compare-instances.R [--warm] [--plot <file>] <name>=<URL> <name>=<URL> <query>..." =
            length(args) >= 3 && all(str_detect(args[1:2], "=")))
urls <- set_names(str_remove(args[1:2], "^[^=]*="), str_extract(args[1:2], "^[^=]*"))
queries <- args[-(1:2)]

connections <- map(urls, \(url) KorAPConnection(KorAPUrl = url, cache = FALSE, verbose = FALSE))

timed_query <- function(instance, query, vc = "") {
  failed <- FALSE
  seconds <- system.time(
    q <- withCallingHandlers(
      corpusQuery(connections[[instance]], query = query, vc = vc, metadataOnly = TRUE),
      # RKorAPClient warns (and reports 0 hits) if a request failed, e.g. with a proxy timeout
      warning = \(w) { failed <<- TRUE; invokeRestart("muffleWarning") })
  )[["elapsed"]]
  meta <- q@apiResponse$meta
  tibble(seconds = round(seconds, 2), totalResults = q@totalResults,
         krill = meta$version %||% NA_character_, timeExceeded = isTRUE(meta$timeExceeded), failed = failed)
}

runs <- tibble(query = queries, n = seq_along(queries)) |>
  cross_join(tibble(instance = names(urls))) |>
  # the first instance first for odd queries, the second one first for even ones
  arrange(n, if_else(n %% 2 == 1, instance == names(urls)[2], instance == names(urls)[1]))

if (warm) {
  walk2(runs$instance, runs$query, \(instance, query) timed_query(instance, query, vc = "pubDate since 1000"))
}

results <- runs |>
  mutate(result = map2(instance, query, timed_query)) |>
  unnest(result) |>
  select(-n)

cat(format_tsv(results))

if (!is.na(plot_file)) {
  script <- sub("^--file=", "", grep("^--file=", commandArgs(FALSE), value = TRUE))
  sys.source(file.path(dirname(script), "plot-benchmarks.R"), envir = environment())
  save_chart(plot_comparison(results), plot_file, height = 1 + 0.35 * length(queries))
}
