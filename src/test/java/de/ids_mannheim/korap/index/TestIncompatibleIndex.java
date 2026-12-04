package de.ids_mannheim.korap.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.lucene.codecs.CodecUtil;
import org.apache.lucene.index.IndexFormatTooNewException;
import org.apache.lucene.index.IndexFormatTooOldException;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexOutput;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import de.ids_mannheim.korap.Krill;
import de.ids_mannheim.korap.KrillIndex;
import de.ids_mannheim.korap.query.QueryBuilder;
import de.ids_mannheim.korap.response.Result;

/**
 * An index written by an incompatible version of Krill (Lucene) is
 * reported (to applications with getIndexFormatError, to users with an
 * error) instead of failing searches with a NullPointerException.
 */
@RunWith(JUnit4.class)
public class TestIncompatibleIndex {

    // An index whose commit has the given format version
    private Path index (int format) throws Exception {
        Path path = Files.createTempDirectory("krill-incompatible");
        try (Directory dir = FSDirectory.open(path);
                IndexOutput out = dir.createOutput("segments_1",
                        IOContext.DEFAULT)) {
            CodecUtil.writeHeader(out, "segments", format);
        };
        return path;
    };


    private void check (int format, Class<?> error) throws Exception {
        KrillIndex ki = new KrillIndex(this.index(format));
        assertTrue(error.isInstance(ki.getIndexFormatError()));
        Result kr = new Krill(new QueryBuilder("tokens").seg("s:der"))
                .apply(ki);
        assertEquals(kr.toJsonString(), 600, kr.getError(0).getCode());
        String msg = kr.toJsonString();
        assertTrue(msg, msg.contains("contact the administrators"));
    };


    @Test
    public void compatibleIndex () throws Exception {
        assertNull(new KrillIndex().getIndexFormatError());
    };


    @Test
    public void tooNewIndex () throws Exception {
        this.check(999, IndexFormatTooNewException.class);
    };


    // E.g. an index of Krill 0.67 (Lucene 5, segments format 4)
    @Test
    public void tooOldIndex () throws Exception {
        this.check(4, IndexFormatTooOldException.class);
    };
};
