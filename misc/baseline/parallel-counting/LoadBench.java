import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;
import de.ids_mannheim.korap.*;
import de.ids_mannheim.korap.query.QueryBuilder;
import de.ids_mannheim.korap.response.Result;
import de.ids_mannheim.korap.util.KrillProperties;

// Concurrent clients, each running PER distinct (uncached) two-token sequence queries. Prints a TSV table
// (clients, threads, queries, wall, throughput, median, p90, max); seconds and queries per second.
// usage: java -cp Krill-Indexer.jar LoadBench.java INDEX THREADS,... CLIENTS,... PER > load.tsv
public class LoadBench {
    public static void main (String[] a) throws Exception {
        String[] p = {"in","an","auf","mit","von","zu","aus","nach","bei","über","unter","vor","für","durch","um","gegen","ohne","seit","bis","hinter"};
        String[] d = {"der","die","das","dem","den","einem","einer","eine","ein","seinem","ihrer","diesem","meiner","ihm","ihr","uns","sich","einen","jedem","allen"};
        List<String[]> pairs = new ArrayList<>();
        for (String x : p) for (String y : d) pairs.add(new String[]{x, y});
        Collections.shuffle(pairs, new Random(42));
        int per = Integer.parseInt(a[3]);
        System.out.println("clients\tthreads\tqueries\twall\tthroughput\tmedian\tp90\tmax");
        for (String tc : a[2].split(",")) for (String ts : a[1].split(",")) {
            int clients = Integer.parseInt(tc), threads = Integer.parseInt(ts);
            KrillProperties.searchThreads = threads;
            KrillIndex ki = new KrillIndex(Paths.get(a[0])); // empty search cache
            ExecutorService ex = Executors.newFixedThreadPool(clients);
            List<Future<double[]>> fs = new ArrayList<>();
            long t0 = System.nanoTime();
            for (int c = 0; c < clients; c++) {
                final int cc = c;
                fs.add(ex.submit(() -> {
                    double[] lat = new double[per];
                    QueryBuilder qb = new QueryBuilder("tokens");
                    for (int k = 0; k < per; k++) {
                        String[] q = pairs.get((cc * per + k) % pairs.size());
                        Krill ks = new Krill(qb.seq(qb.seg("s:" + q[0]), qb.seg("s:" + q[1])));
                        ks.getMeta().setCount(25);
                        ks.getMeta().setTimeOut(3_600_000L);
                        long s = System.nanoTime();
                        Result kr = ks.apply(ki);
                        lat[k] = (System.nanoTime() - s) / 1e9;
                        if (kr.hasErrors()) System.err.println(kr.getErrors());
                    }
                    return lat;
                }));
            }
            List<Double> all = new ArrayList<>();
            for (Future<double[]> f : fs) for (double l : f.get()) all.add(l);
            double wall = (System.nanoTime() - t0) / 1e9;
            ex.shutdown(); ki.close();
            Collections.sort(all);
            System.out.printf(Locale.ROOT, "%d\t%d\t%d\t%.1f\t%.2f\t%.1f\t%.1f\t%.1f%n",
                clients, threads, all.size(), wall, all.size() / wall, all.get(all.size() / 2), all.get((int) (all.size() * 0.9)), all.get(all.size() - 1));
        }
    }
}
