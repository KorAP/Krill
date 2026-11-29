import java.nio.file.Paths;
import java.util.*;
import de.ids_mannheim.korap.*;
import de.ids_mannheim.korap.query.QueryBuilder;
import de.ids_mannheim.korap.response.Result;
import de.ids_mannheim.korap.util.KrillProperties;

// Prints a TSV table (query, threads, seconds, results, texts); the first thread count is meant as warm-up.
// usage: java -cp Krill-Indexer.jar ParBench.java INDEX THREADS,THREADS,... > threads.tsv
public class ParBench {
    public static void main (String[] a) throws Exception {
        String ix = a[0];
        int[] threads = Arrays.stream(a[1].split(",")).mapToInt(Integer::parseInt).toArray();
        QueryBuilder qb = new QueryBuilder("tokens");
        Map<String, Object> queries = new LinkedHashMap<>();
        queries.put("[s:Liebe]", qb.seg("s:Liebe"));
        queries.put("[s:der]", qb.seg("s:der"));
        queries.put("[s:in][s:der]", qb.seq(qb.seg("s:in"), qb.seg("s:der")));
        queries.put("/s:.*keit/", qb.re("s:.*keit"));
        System.out.println("query\tthreads\tseconds\tresults\ttexts");
        for (Map.Entry<String, Object> q : queries.entrySet()) {
            for (int t : threads) {
                KrillProperties.searchThreads = t;
                KrillIndex ki = new KrillIndex(Paths.get(ix)); // fresh search cache
                Krill ks = new Krill((de.ids_mannheim.korap.query.wrap.SpanQueryWrapper) q.getValue());
                ks.getMeta().setCount(25);
                ks.getMeta().setTimeOut(3_600_000L);
                long t0 = System.nanoTime();
                Result kr = ks.apply(ki);
                double s = (System.nanoTime() - t0) / 1e9;
                if (kr.hasErrors() || kr.hasTimeExceeded())
                    System.err.println(q.getKey() + " " + t + ": " + kr.toJsonString());
                System.out.printf(Locale.ROOT, "%s\t%d\t%.1f\t%d\t%d%n",
                    q.getKey(), t, s, kr.getTotalResults(), kr.getTotalResources());
                ki.close();
            }
        }
        for (int t : threads) {
            KrillProperties.searchThreads = t;
            KrillIndex ki = new KrillIndex(Paths.get(ix));
            KrillCollection kc = new KrillCollection(ki);
            long t0 = System.nanoTime();
            long tokens = kc.numberOf("tokens"), sentences = kc.numberOf("base/sentences");
            // results: tokens, texts: sentences
            System.out.printf(Locale.ROOT, "statistics\t%d\t%.1f\t%d\t%d%n", t,
                (System.nanoTime() - t0) / 1e9, tokens, sentences);
            ki.close();
        }
    }
}
