package de.ids_mannheim.korap.search;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.SegmentReader;
import org.apache.lucene.store.NIOFSDirectory;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import de.ids_mannheim.korap.Krill;
import de.ids_mannheim.korap.KrillCollection;
import de.ids_mannheim.korap.KrillIndex;
import de.ids_mannheim.korap.collection.CollectionBuilder;
import de.ids_mannheim.korap.query.QueryBuilder;
import de.ids_mannheim.korap.response.Result;
import de.ids_mannheim.korap.util.KrillProperties;

/**
 * Counting with krill.search.threads > 1 gives the same results as
 * counting in the searching thread.
 */
@RunWith(JUnit4.class)
public class TestParallelCount {

    private static final String[] DOCS = { "00001", "00002", "00003",
            "00004", "00005", "00006", "02439" };

    @After
    public void reset () {
        KrillProperties.searchThreads = Runtime.getRuntime()
                .availableProcessors();
    };


    @Test
    public void allCoresByDefault () {
        int cores = Runtime.getRuntime().availableProcessors();
        // A copy of the configuration, as updateConfigurations() resets
        // some settings that are not given
        Properties prop = new Properties();
        prop.putAll(KrillProperties.loadDefaultProperties());
        prop.setProperty("krill.search.threads", "0");
        KrillProperties.updateConfigurations(prop);
        assertEquals(cores, KrillProperties.searchThreads);
        prop.setProperty("krill.search.threads", "3");
        KrillProperties.updateConfigurations(prop);
        assertEquals(3, KrillProperties.searchThreads);
    };


    // A fresh index (and search cache) with one segment per document
    private KrillIndex index () throws IOException {
        KrillIndex ki = new KrillIndex();
        for (String d : DOCS) {
            ki.addDoc(getClass().getResourceAsStream("/wiki/" + d + ".json.gz"),
                    true);
            ki.commit();
        };
        return ki;
    };


    // Totals, matches and statistics of a set of searches
    private List<String> run (int threads) throws IOException {
        KrillProperties.searchThreads = threads;
        KrillIndex ki = this.index();
        assertTrue(ki.reader().leaves().size() > 1);

        List<String> out = new ArrayList<>();
        QueryBuilder qb = new QueryBuilder("tokens");
        for (short perResource : new short[] { 0, 1, 2 }) {
            for (int count : new int[] { 1, 3, 25 }) {
                for (int start : new int[] { 0, 2, 40 }) {
                    for (boolean vc : new boolean[] { false, true }) {
                        Krill ks = new Krill(qb.seg("s:der"));
                        if (vc) {
                            KrillCollection kc = new KrillCollection();
                            CollectionBuilder cb = new CollectionBuilder();
                            kc.fromBuilder(cb.orGroup()
                                    .with(cb.term("ID", "WPD_AAA.00002"))
                                    .with(cb.term("ID", "WPD_AAA.00005"))
                                    .with(cb.term("ID", "WPD_AAA.02439")));
                            ks.setCollection(kc);
                        };
                        ks.getMeta().setItemsPerResource(perResource);
                        ks.getMeta().setCount(count);
                        ks.getMeta().setStartIndex(start);
                        Result kr = ks.apply(ki);
                        StringBuilder sb = new StringBuilder();
                        sb.append(perResource).append('/').append(count)
                                .append('/').append(start).append('/')
                                .append(vc).append(": ")
                                .append(kr.getTotalResults()).append(' ')
                                .append(kr.getTotalResources());
                        for (int m = 0; m < kr.getMatches().size(); m++)
                            sb.append(' ').append(kr.getMatch(m).getID());
                        out.add(sb.toString());
                    };
                };
            };
        };

        KrillCollection kc = new KrillCollection(ki);
        out.add("documents " + kc.numberOf("documents"));
        out.add("tokens " + kc.numberOf("tokens"));
        out.add("sentences " + kc.numberOf("base", "sentences"));
        CollectionBuilder cb = new CollectionBuilder();
        kc.fromBuilder(cb.term("ID", "WPD_AAA.00002"));
        out.add("vc documents " + kc.docCount());
        out.add("vc tokens " + kc.numberOf("tokens"));
        return out;
    };


    // Statistics of the first document of a two-segment index, after
    // the second segment became unreadable
    private String statisticsWithFailingSegment (int threads)
            throws IOException {
        KrillProperties.searchThreads = threads;
        Path dir = Files.createTempDirectory("krill-failing-segment");
        try {
            // NIOFS, as truncating a memory-mapped file crashes the JVM
            KrillIndex ki = new KrillIndex(new NIOFSDirectory(dir));
            for (String d : new String[] { "00001", "00002" }) {
                ki.addDoc(getClass().getResourceAsStream(
                        "/wiki/" + d + ".json.gz"), true);
                ki.commit();
            };
            List<LeafReaderContext> leaves = ki.reader().leaves();
            assertEquals(2, leaves.size());

            // The open reader fails reading the second segment
            SegmentReader second = (SegmentReader) leaves.get(1).reader();
            for (String f : second.getSegmentInfo().files())
                if (f.endsWith(".cfs"))
                    try (FileChannel c = FileChannel.open(dir.resolve(f),
                            StandardOpenOption.WRITE)) {
                        c.truncate(64);
                    };

            KrillCollection kc = new KrillCollection(ki);
            CollectionBuilder cb = new CollectionBuilder();
            kc.fromBuilder(cb.orGroup().with(cb.term("ID", "WPD_AAA.00001"))
                    .with(cb.term("ID", "WPD_AAA.00002")));
            String stats = kc.docCount() + " " + kc.numberOf("tokens");
            ki.close();
            return stats;
        }
        finally {
            try (Stream<Path> files = Files.walk(dir)) {
                files.sorted(Comparator.reverseOrder())
                        .forEach(p -> p.toFile().delete());
            };
        }
    };


    @Test
    public void failingSegmentKeepsCountsOfOthers () throws IOException {
        // Counts of the first document alone
        KrillIndex ki = new KrillIndex();
        ki.addDoc(getClass().getResourceAsStream("/wiki/00001.json.gz"),
                true);
        ki.commit();
        KrillCollection kc = new KrillCollection(ki);
        String first = kc.numberOf("documents") + " "
                + kc.numberOf("tokens");
        assertTrue(first, first.startsWith("1 ") && !first.equals("1 0"));

        assertEquals(first, this.statisticsWithFailingSegment(1));
        assertEquals(first, this.statisticsWithFailingSegment(4));
    };


    @Test
    public void parallelCountEqualsSerialCount () throws IOException {
        List<String> serial = this.run(1);
        // The page fills in the first leaf, the rest is counted in
        // parallel (otherwise the test would not test anything)
        assertTrue(serial.get(0), serial.get(0).startsWith("0/1/0/false: "));
        assertTrue(Long.parseLong(serial.get(0).split(" ")[1]) > 10);
        assertEquals(serial, this.run(4));
        assertEquals(serial, this.run(64));
    };
};
