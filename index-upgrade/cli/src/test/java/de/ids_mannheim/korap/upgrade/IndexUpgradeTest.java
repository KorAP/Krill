package de.ids_mannheim.korap.upgrade;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;

import de.ids_mannheim.korap.KrillIndex;
import lucene5.org.apache.lucene.analysis.TokenStream;
import lucene5.org.apache.lucene.analysis.Analyzer;
import lucene5.org.apache.lucene.analysis.Tokenizer;
import lucene5.org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import lucene5.org.apache.lucene.analysis.tokenattributes.PayloadAttribute;
import lucene5.org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import lucene5.org.apache.lucene.document.Document;
import lucene5.org.apache.lucene.document.DoubleField;
import lucene5.org.apache.lucene.document.Field;
import lucene5.org.apache.lucene.document.FieldType;
import lucene5.org.apache.lucene.document.IntField;
import lucene5.org.apache.lucene.document.StoredField;
import lucene5.org.apache.lucene.document.StringField;
import lucene5.org.apache.lucene.document.TextField;
import lucene5.org.apache.lucene.index.IndexOptions;
import lucene5.org.apache.lucene.index.IndexWriter;
import lucene5.org.apache.lucene.index.IndexWriterConfig;
import lucene5.org.apache.lucene.index.Term;
import lucene5.org.apache.lucene.store.FSDirectory;
import lucene5.org.apache.lucene.util.BytesRef;

public class IndexUpgradeTest {

    // A token stream as indexed by Krill 0.x: {position, term, payload}
    static final Object[][] TOKENS = {
            { 0, "-:tokens", ByteBuffer.allocate(4).putInt(2).array() },
            { 0, "_0", ByteBuffer.allocate(8).putInt(0).putInt(3).array() },
            { 0, "s:Der", null },
            { 0, "<>:s$x", ByteBuffer.allocate(13).putInt(0).putInt(10)
                    .putInt(2).put((byte) -1).array() },
            { 1, "_1", ByteBuffer.allocate(8).putInt(4).putInt(10).array() },
            { 1, "s:Baum#1", null },
            { 1, "tt/p:NN", new byte[] { (byte) 200 } } };


    @Test
    public void exportIndexAndVerify () throws Exception {
        Path tmp = Files.createTempDirectory("krill-index-upgrade");
        Path oldIndex = tmp.resolve("old");
        createKrill0Index(oldIndex);

        List<Path> zips = IndexUpgrade.export(oldIndex, tmp.resolve("json"),
                1, new PrintStream(new ByteArrayOutputStream()));
        // The deleted document is left out
        assertEquals(2, zips.size());

        JsonNode doc = IndexUpgrade.MAPPER.readTree(firstEntry(zips.get(0)));
        assertEquals("Der Baum!", doc.at("/data/text").asText());
        assertEquals("tokens", doc.at("/data/name").asText());
        assertEquals("base#tokens", doc.at("/data/tokenSource").asText());
        assertEquals("base base/s", doc.at("/data/foundries").asText());
        assertEquals("s:Baum\\#1", doc.at("/data/stream/1/1").asText());
        assertEquals("<>:s\\$x$<i>0<i>10<i>2<b>-1",
                doc.at("/data/stream/0/1").asText());
        // A byte of 200 is -56 as a signed byte
        assertEquals("tt/p:NN$<b>-56", doc.at("/data/stream/1/2").asText());
        assertField(doc, "pubDate", "type:date", "\"2017-07-01\"");
        assertField(doc, "pages", "type:integer", "12");
        assertField(doc, "textClass", "type:keywords", "\"a b\"");
        assertField(doc, "nkjpType", "type:keywords", "\"\"");
        assertField(doc, "title", "type:text", "\"Bäume\"");
        assertField(doc, "textSigle", "type:string", "\"A/B/1\"");
        assertField(doc, "reference", "type:attachement", "\"data:,x\"");
        assertField(doc, "editor", "type:store", "\"ed\"");

        Path newIndex = tmp.resolve("new");
        index(zips, newIndex, json -> json);
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream());
        assertTrue(IndexUpgrade.verify(oldIndex, newIndex, quiet));

        // A changed term is noticed
        Path changed = tmp.resolve("changed");
        index(zips, changed, json -> json.replace("s:Der", "s:Die"));
        assertFalse(IndexUpgrade.verify(oldIndex, changed, quiet));
    };


    @Test
    public void checkAndUpgradeIndex () throws Exception {
        Path tmp = Files.createTempDirectory("krill-index-upgrade");
        Path oldIndex = tmp.resolve("old");
        createKrill0Index(oldIndex);
        assertEquals(IndexUpgrade.Format.OLD, IndexUpgrade.check(oldIndex));
        assertEquals(IndexUpgrade.Format.NONE,
                IndexUpgrade.check(tmp.resolve("missing")));
        Files.createDirectories(tmp.resolve("empty"));
        assertEquals(IndexUpgrade.Format.NONE,
                IndexUpgrade.check(tmp.resolve("empty")));

        Path newIndex = tmp.resolve("new"), work = tmp.resolve("new.json");
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream());
        assertTrue(IndexUpgrade.upgrade(oldIndex, newIndex, work, quiet));
        assertEquals(IndexUpgrade.Format.CURRENT,
                IndexUpgrade.check(newIndex));
        assertEquals(2, new KrillIndex(newIndex).numberOf("documents"));
        // The exported documents are removed
        assertFalse(Files.exists(work));

        assertEquals(tmp.resolve("old-krill-1.0").toAbsolutePath(),
                IndexUpgrade.defaultNewIndex(oldIndex));

        // An existing index is not overwritten
        try {
            IndexUpgrade.upgrade(oldIndex, newIndex, work, quiet);
            throw new AssertionError("Upgraded to a non-empty directory");
        }
        catch (IOException e) {
            assertTrue(e.getMessage().endsWith("is not empty"));
        };
    };


    static void assertField (JsonNode doc, String key, String type,
            String value) {
        for (JsonNode f : doc.at("/fields")) {
            if (f.get("key").asText().equals(key)) {
                assertEquals(type, f.get("type").asText());
                assertEquals(value, f.get("value").toString());
                return;
            };
        };
        throw new AssertionError("No field " + key);
    };


    static String firstEntry (Path zip) throws IOException {
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            in.getNextEntry();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    };


    static void index (List<Path> zips, Path dir, UnaryOperator<String> edit)
            throws IOException {
        KrillIndex ki = new KrillIndex(dir);
        for (Path zip : zips) {
            try (ZipInputStream in = new ZipInputStream(
                    Files.newInputStream(zip))) {
                ZipEntry e;
                while ((e = in.getNextEntry()) != null)
                    assertTrue(ki.addDoc(edit.apply(new String(
                            in.readAllBytes(), StandardCharsets.UTF_8))) != null);
            };
        };
        ki.commit();
        ki.close();
    };


    // Fields as Krill 0.x indexes them (see FieldDocument of Krill 0.68)
    static void createKrill0Index (Path dir) throws IOException {
        FieldType tv = new FieldType(TextField.TYPE_STORED);
        tv.setStoreTermVectors(true);
        tv.setStoreTermVectorPositions(true);
        tv.setStoreTermVectorPayloads(true);
        FieldType keywords = new FieldType(TextField.TYPE_STORED);
        keywords.setIndexOptions(IndexOptions.DOCS_AND_FREQS);
        FieldType text = new FieldType(TextField.TYPE_STORED);
        text.setStoreTermVectors(true);
        text.setStoreTermVectorPositions(true);

        try (IndexWriter w = new IndexWriter(FSDirectory.open(dir),
                new IndexWriterConfig(new WhitespaceAnalyzer()))) {
            for (String sigle : List.of("A/B/1", "A/B/2", "A/B/3")) {
                Document doc = new Document();
                doc.add(new StringField("textSigle", sigle, Field.Store.YES));
                doc.add(new Field("title", "Bäume", text));
                doc.add(new IntField("pubDate", 20170701, Field.Store.YES));
                doc.add(new DoubleField("pages", 12, Field.Store.YES));
                doc.add(new Field("textClass", "a b", keywords));
                doc.add(new Field("nkjpType", "", keywords));
                doc.add(new StoredField("reference", "data:,x"));
                doc.add(new StoredField("editor", "ed"));
                doc.add(new Field("foundries", "base base/s", keywords));
                doc.add(new StoredField("layerInfos", "base/s=spans"));
                doc.add(new StoredField("tokenSource", "base#tokens"));
                doc.add(new IntField("indexCreationDate", 20200304,
                        Field.Store.YES));
                Field tokens = new Field("tokens", "Der Baum!", tv);
                tokens.setTokenStream(new KrillTokens());
                doc.add(tokens);
                w.addDocument(doc);
            };
            w.deleteDocuments(new Term("textSigle", "A/B/2"));
        };
    };


    // Lucene 5 has its analyzers outside of lucene-core
    static class WhitespaceAnalyzer extends Analyzer {
        @Override
        protected TokenStreamComponents createComponents (String field) {
            return new TokenStreamComponents(new Tokenizer() {
                final CharTermAttribute term = addAttribute(
                        CharTermAttribute.class);
                String[] words;
                int i;

                @Override
                public boolean incrementToken () throws IOException {
                    if (words == null) {
                        StringBuilder sb = new StringBuilder();
                        int c;
                        while ((c = input.read()) != -1)
                            sb.append((char) c);
                        words = sb.toString().split(" ");
                    };
                    if (i == words.length)
                        return false;
                    clearAttributes();
                    term.append(words[i++]);
                    return true;
                };

                @Override
                public void reset () throws IOException {
                    super.reset();
                    words = null;
                    i = 0;
                };
            });
        };
    };


    static final class KrillTokens extends TokenStream {
        final CharTermAttribute term = addAttribute(CharTermAttribute.class);
        final PositionIncrementAttribute inc = addAttribute(
                PositionIncrementAttribute.class);
        final PayloadAttribute payload = addAttribute(PayloadAttribute.class);
        int i = 0, pos = -1;

        @Override
        public boolean incrementToken () {
            if (i == TOKENS.length)
                return false;
            clearAttributes();
            int p = (Integer) TOKENS[i][0];
            term.append((String) TOKENS[i][1]);
            inc.setPositionIncrement(p - pos);
            pos = p;
            byte[] pl = (byte[]) TOKENS[i][2];
            payload.setPayload(pl == null ? null : new BytesRef(pl));
            i++;
            return true;
        };


        @Override
        public void reset () {
            i = 0;
            pos = -1;
        };
    };
};
