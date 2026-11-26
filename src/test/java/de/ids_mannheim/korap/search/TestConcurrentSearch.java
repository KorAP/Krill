package de.ids_mannheim.korap.search;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import de.ids_mannheim.korap.Krill;
import de.ids_mannheim.korap.KrillIndex;
import de.ids_mannheim.korap.query.QueryBuilder;
import de.ids_mannheim.korap.response.Result;

/**
 * Concurrent searches on an index, including the first ones that open
 * its reader, give the same results without errors.
 */
@RunWith(JUnit4.class)
public class TestConcurrentSearch {

    @Test
    public void concurrentFirstSearches () throws Exception {
        KrillIndex ki = new KrillIndex();
        for (String d : new String[] { "00001", "00002", "00003" }) {
            ki.addDoc(getClass().getResourceAsStream("/wiki/" + d + ".json.gz"),
                    true);
            ki.commit();
        };
        Krill serial = new Krill(new QueryBuilder("tokens").seg("s:der"));
        serial.getMeta().setCount(1);
        Result sr = serial.apply(ki);
        String expected = sr.getTotalResults() + " " + sr.getTotalResources();
        for (int round = 0; round < 20; round++) {
            // The first searches of each round open the reader
            if (round % 2 == 1)
                ki.closeReader();
            ExecutorService ex = Executors.newFixedThreadPool(16);
            List<Future<String>> fs = new ArrayList<>();
            for (int c = 0; c < 16; c++)
                fs.add(ex.submit(() -> {
                    Krill ks = new Krill(
                            new QueryBuilder("tokens").seg("s:der"));
                    ks.getMeta().setCount(1);
                    Result kr = ks.apply(ki);
                    assertFalse(kr.toJsonString(), kr.hasErrors());
                    return kr.getTotalResults() + " "
                            + kr.getTotalResources();
                }));
            for (Future<String> f : fs)
                assertEquals(expected, f.get());
            ex.shutdown();
        };
    };
};
