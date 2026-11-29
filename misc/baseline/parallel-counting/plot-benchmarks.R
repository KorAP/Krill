#!/usr/bin/env Rscript
# Charts of the parallel counting benchmarks (ggplot2), from the TSV tables of
#   ParBench.java          -> threads.tsv: speedup by number of threads
#   LoadBench.java         -> load.tsv: response times and throughput with concurrent clients
#   compare-instances.R    -> *.tsv: response times of two KorAP instances per query
#
# usage: Rscript plot-benchmarks.R <results directory> [<output directory>]
#        (writes threads.svg, load.svg and one <name>.svg per comparison table)
# compare-instances.R sources this file for its --plot option.
suppressPackageStartupMessages({
  library(tidyverse)
  library(patchwork)
})

# Two categorical slots and the ink of a validated palette (light mode)
series <- c("#2a78d6", "#eb6834", "#1baf7a", "#eda100")
ink <- list(primary = "#0b0b0b", secondary = "#52514e", muted = "#898781",
            grid = "#e1e0d9", surface = "#fcfcfb")

theme_bench <- function() {
  theme_minimal(base_size = 11) +
    theme(
      text = element_text(colour = ink$primary),
      axis.text = element_text(colour = ink$secondary),
      axis.title = element_text(colour = ink$secondary),
      plot.caption = element_text(colour = ink$muted, hjust = 0),
      panel.grid.major = element_line(colour = ink$grid, linewidth = 0.3),
      panel.grid.minor = element_blank(),
      plot.background = element_rect(fill = ink$surface, colour = NA),
      legend.position = "top", legend.justification = "left",
      legend.title = element_blank()
    )
}

seconds_axis <- function(...) {
  scale_x_log10(breaks = c(0.1, 0.3, 1, 3, 10, 30, 100, 300),
                labels = \(x) paste(x, "s"), ...)
}

# Dumbbell per query: response time of instance A (old) and B (new) on a log axis, so that the
# distance is the speedup; a stopped search (timeout, failed request) is a hollow mark at the time
# it was stopped, a lower bound. Optional column `run` (e.g. cold/warm) for small multiples.
plot_comparison <- function(results, title = NULL) {
  instances <- unique(results$instance)
  d <- results |>
    mutate(instance = factor(instance, levels = instances),
           stopped = as.logical(timeExceeded) | as.logical(failed),
           run = if ("run" %in% names(results)) run else "")
  factors <- d |>
    select(run, query, instance, seconds, stopped) |>
    pivot_wider(names_from = instance, values_from = c(seconds, stopped), names_glue = "{.value}_{instance}") |>
    rename_with(\(n) str_replace(n, fixed(instances[1]), "a"), ends_with(instances[1])) |>
    rename_with(\(n) str_replace(n, fixed(instances[2]), "b"), ends_with(instances[2])) |>
    mutate(ratio = seconds_a / seconds_b,
           label = case_when(stopped_a & stopped_b ~ "",
                             stopped_a ~ paste0("> ×", signif(ratio, 2)),
                             stopped_b ~ paste0("< ×", signif(ratio, 2)),
                             ratio >= 10 ~ sprintf("×%.0f", ratio),
                             ratio >= 1 ~ sprintf("×%.1f", ratio),
                             TRUE ~ paste0("×", signif(ratio, 1))),
           query = fct_reorder(query, seconds_a))
  d <- d |> mutate(query = factor(query, levels = levels(factors$query)))
  right <- max(d$seconds, na.rm = TRUE) * 2

  ggplot(d, aes(seconds, query)) +
    geom_segment(data = factors, aes(x = seconds_b, xend = seconds_a, y = query, yend = query),
                 colour = ink$muted, linewidth = 0.5) +
    geom_point(aes(colour = instance, fill = if_else(stopped, ink$surface, series[as.integer(instance)])),
               shape = 21, size = 3, stroke = 1) +
    geom_text(data = factors, aes(x = right, y = query, label = label),
              hjust = 0, colour = ink$secondary, size = 3.5) +
    scale_colour_manual(values = series[1:2],
                        guide = guide_legend(override.aes = list(fill = series[1:2]))) +
    scale_fill_identity() +
    seconds_axis(expand = expansion(mult = c(0.05, 0.25))) +
    scale_y_discrete(expand = expansion(add = 0.6)) +
    { if (any(d$run != "")) facet_wrap(~run, nrow = 1) } +
    labs(x = "response time (log scale)", y = NULL, title = title,
         caption = if (any(d$stopped, na.rm = TRUE))
           "Hollow: search stopped (timeout) at that time; the real time is longer." else NULL) +
    theme_bench() +
    theme(panel.grid.major.y = element_blank())
}

# Speedup over one thread by number of threads (log-log), with the ideal linear speedup as reference
plot_threads <- function(threads) {
  d <- threads |>
    filter(query != "statistics") |>
    group_by(query) |>
    mutate(speedup = seconds[threads == 1] / seconds) |>
    ungroup()
  # direct labels at the last point, at least ~20 % apart (log scale) so that they do not overlap
  ends <- d |> slice_max(threads, by = query) |> arrange(speedup) |>
    mutate(label_y = accumulate(speedup, \(prev, y) max(y, prev * 1.2)))
  ggplot(d, aes(threads, speedup, colour = query)) +
    geom_line(data = tibble(threads = range(d$threads), speedup = range(d$threads)),
              aes(threads, speedup), inherit.aes = FALSE, colour = ink$muted, linetype = "dashed", linewidth = 0.4) +
    geom_line(linewidth = 0.7) +
    geom_point(size = 2.5) +
    geom_text(data = ends, aes(y = label_y, label = query), hjust = -0.15, size = 3.3,
              colour = ink$secondary, show.legend = FALSE) +
    scale_x_log10(breaks = sort(unique(d$threads)), expand = expansion(mult = c(0.05, 0.45))) +
    scale_y_log10(breaks = c(1, 2, 4, 8, 16, 32), labels = \(y) paste0("×", y)) +
    scale_colour_manual(values = series) +
    labs(x = "threads (log scale)", y = "speedup over 1 thread (log scale)",
         caption = "Dashed: ideal linear speedup.") +
    theme_bench()
}

# Response times (median, 90 % below, slowest) and throughput with concurrent clients: two charts,
# as they have different units
plot_load <- function(load) {
  d <- load |> mutate(threads = factor(threads))
  times <- ggplot(d, aes(y = threads)) +
    geom_linerange(aes(xmin = median, xmax = max), colour = ink$muted, linewidth = 0.5) +
    geom_linerange(aes(xmin = median, xmax = p90), colour = series[1], linewidth = 2.5) +
    geom_point(aes(x = median), colour = series[1], size = 3) +
    geom_text(aes(x = max, label = paste(max, "s")), hjust = -0.2, colour = ink$secondary, size = 3.3) +
    scale_x_continuous(labels = \(x) paste(x, "s"), expand = expansion(mult = c(0.02, 0.15))) +
    labs(x = "response time: median (point), 90 % below (bar), slowest (line)", y = "threads") +
    theme_bench()
  throughput <- ggplot(d, aes(throughput, threads)) +
    geom_col(fill = series[1], width = 0.5) +
    geom_text(aes(label = sprintf("%.1f", throughput)), hjust = -0.2, colour = ink$secondary, size = 3.3) +
    scale_x_continuous(expand = expansion(mult = c(0, 0.15))) +
    labs(x = "searches per second", y = NULL) +
    theme_bench() +
    theme(panel.grid.major.y = element_blank())
  (times | throughput) +
    plot_annotation(caption = sprintf("%d clients at the same time, %d different searches", d$clients[1], d$queries[1]),
                    theme = theme(plot.caption = element_text(colour = ink$muted, hjust = 0)))
}

save_chart <- function(chart, file, width = 8, height = 4.5) {
  ggsave(file, chart, width = width, height = height, bg = ink$surface)
}

if (sys.nframe() == 0) {
  args <- commandArgs(trailingOnly = TRUE)
  stopifnot("usage: plot-benchmarks.R <results directory> [<output directory>]" = length(args) >= 1)
  input <- args[1]
  output <- if (length(args) > 1) args[2] else input
  read <- \(name) read_tsv(file.path(input, name), show_col_types = FALSE)
  if (file.exists(file.path(input, "threads.tsv")))
    save_chart(plot_threads(read("threads.tsv")), file.path(output, "threads.svg"))
  if (file.exists(file.path(input, "load.tsv")))
    save_chart(plot_load(read("load.tsv")), file.path(output, "load.svg"), height = 3)
  comparisons <- setdiff(list.files(input, "\\.tsv$"), c("threads.tsv", "load.tsv"))
  walk(comparisons, \(name) {
    d <- read(name)
    save_chart(plot_comparison(d), file.path(output, str_replace(name, "\\.tsv$", ".svg")),
               height = 1 + 0.35 * n_distinct(d$query))
  })
}
