package de.ids_mannheim.korap.upgrade;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;

import lucene5.org.apache.lucene.document.Document;
import lucene5.org.apache.lucene.index.DirectoryReader;
import lucene5.org.apache.lucene.index.DocsAndPositionsEnum;
import lucene5.org.apache.lucene.index.FieldInfo;
import lucene5.org.apache.lucene.index.FieldInfos;
import lucene5.org.apache.lucene.index.IndexOptions;
import lucene5.org.apache.lucene.index.IndexableField;
import lucene5.org.apache.lucene.index.MultiFields;
import lucene5.org.apache.lucene.index.Terms;
import lucene5.org.apache.lucene.index.TermsEnum;
import lucene5.org.apache.lucene.store.FSDirectory;
import lucene5.org.apache.lucene.util.Bits;
import lucene5.org.apache.lucene.util.BytesRef;

/**
 * Moves a KorAP index of Krill 0.x (Lucene 5) to Krill 1.x (Lucene 10)
 * when its KorAP JSON sources are not at hand.
 *
 * <ul>
 * <li><code>check</code> tells by its exit code whether an index is one
 * of Krill 1.x (0), of Krill 0.x (3), of a newer Krill (4) or missing
 * (5), e.g. for scripts that start Kustvakt.</li>
 * <li><code>upgrade</code> runs <code>export</code>, the Indexer of Krill
 * 1.x and <code>verify</code> in one go, and removes the exported
 * documents if the new index is complete.</li>
 * <li><code>export</code> turns every document of the old index back into
 * KorAP JSON for Krill (metadata from the stored fields, the token
 * stream with the original payloads from the term vectors) in zip files
 * that the Indexer of Krill 1.x reads in order (Lucene may still merge
 * them into another order).</li>
 * <li><code>verify</code> checks that every document of the new index
 * has the same terms, positions, payloads and stored fields as in the
 * old index.</li>
 * </ul>
 *
 * Only meant for indexes built by Krill, not for Lucene indexes in
 * general.
 */
public class IndexUpgrade {

    // Set by Krill when indexing
    static final Set<String> INDEX_DATES = Set.of("indexCreationDate",
            "indexLastModified");

    // Part of the data section of KorAP JSON, besides the token stream
    static final List<String> DATA = List.of("foundries", "layerInfos",
            "tokenSource");

    static final ObjectMapper MAPPER = new ObjectMapper();

    static final Pattern ESCAPE = Pattern.compile("([#\\$\\\\])");


    // The format of an index, with the exit code of check
    public enum Format {
        CURRENT(0), OLD(3), NEWER(4), NONE(5);

        public final int exit;

        Format (int exit) {
            this.exit = exit;
        };
    };


    public static void main (String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("check")) {
            Format format = check(Path.of(args[1]));
            System.out.println(describe(format, args[1]));
            System.exit(format.exit);
        }
        else if (args.length >= 2 && args.length <= 4
                && args[0].equals("upgrade")) {
            Path oldIndex = Path.of(args[1]);
            Path newIndex = args.length > 2 ? Path.of(args[2])
                    : defaultNewIndex(oldIndex);
            Format format = check(oldIndex);
            if (format != Format.OLD) {
                System.out.println(describe(format, args[1]));
                // Nothing to do for an index of Krill 1.x
                System.exit(format == Format.CURRENT ? 0 : format.exit);
            };
            Path work = args.length == 4 ? Path.of(args[3])
                    : newIndex.resolveSibling(newIndex.getFileName() + ".json");
            try {
                if (!upgrade(oldIndex, newIndex, work, System.out))
                    System.exit(1);
            }
            catch (IOException e) {
                // E.g. not enough space or a non-empty new index
                System.err.println("Unable to upgrade " + oldIndex + ": "
                        + e.getMessage());
                System.exit(1);
            };
        }
        else if (args.length >= 3 && args[0].equals("export")) {
            int perZip = args.length > 3 ? Integer.parseInt(args[3]) : 1000;
            export(Path.of(args[1]), Path.of(args[2]), perZip, System.out);
        }
        else if (args.length == 3 && args[0].equals("verify")) {
            if (!verify(Path.of(args[1]), Path.of(args[2]), System.out))
                System.exit(1);
        }
        else {
            System.err.println("""
                    Usage:
                      java -jar krill-index-upgrade.jar check <index>
                      java -jar krill-index-upgrade.jar upgrade <Krill 0.x index> [<new Krill 1.x index>, default <Krill 0.x index>-krill-1.0 [<directory for the exported documents>, default <new Krill 1.x index>.json]]
                    or step by step:
                      java -jar krill-index-upgrade.jar export <Krill 0.x index> <output directory> [documents per zip, default 1000]
                      java -jar Krill-Indexer.jar -i "<output directory>/krill-00000.zip;..." -o <Krill 1.x index> -a -t 0 --progress
                      java -jar krill-index-upgrade.jar verify <Krill 0.x index> <Krill 1.x index>""");
            System.exit(2);
        };
    };


    /**
     * Tell whether an index is one of Krill 1.x (Lucene 10), of Krill
     * 0.x (Lucene 5), of a newer Krill or missing.
     */
    public static Format check (Path index) throws IOException {
        if (!Files.isDirectory(index))
            return Format.NONE;
        try (org.apache.lucene.store.Directory dir = org.apache.lucene.store.FSDirectory
                .open(index)) {
            org.apache.lucene.index.SegmentInfos.readLatestCommit(dir);
            return Format.CURRENT;
        }
        catch (org.apache.lucene.index.IndexFormatTooOldException e) {
            return Format.OLD;
        }
        catch (org.apache.lucene.index.IndexFormatTooNewException e) {
            return Format.NEWER;
        }
        catch (org.apache.lucene.index.IndexNotFoundException e) {
            return Format.NONE;
        }
    };


    /**
     * Refuse to start without space for the exported documents (about
     * 0.8 times the old index) and the new index (about as large as the
     * old one), so that a full disk does not stop the upgrade after
     * hours.
     */
    static void checkSpace (Path oldIndex, Path newIndex, Path work)
            throws IOException {
        long size = 0;
        try (var files = Files.list(oldIndex)) {
            for (Path f : files.toList())
                size += Files.size(f);
        };
        Map<java.nio.file.FileStore, Long> need = new LinkedHashMap<>();
        Map<java.nio.file.FileStore, Path> where = new LinkedHashMap<>();
        for (Path p : List.of(work, newIndex)) {
            Path existing = p.toAbsolutePath();
            while (!Files.exists(existing))
                existing = existing.getParent();
            java.nio.file.FileStore store = Files.getFileStore(existing);
            need.merge(store, p == work ? size * 8 / 10 : size, Long::sum);
            where.putIfAbsent(store, existing);
        };
        for (var e : need.entrySet()) {
            long free = e.getKey().getUsableSpace();
            if (free < e.getValue())
                throw new IOException("Not enough space in "
                        + where.get(e.getKey()) + ": the upgrade of "
                        + oldIndex + " needs about " + gb(e.getValue())
                        + " there, but only " + gb(free) + " are free");
        };
    };


    static String gb (long bytes) {
        return bytes < 1e10 ? bytes / 1_000_000 + " MB"
                : String.format("%.1f GB", bytes / 1e9);
    };


    /**
     * The new index next to the old one, e.g. index-krill-1.0 for index.
     */
    public static Path defaultNewIndex (Path oldIndex) {
        Path old = oldIndex.toAbsolutePath().normalize();
        return old.resolveSibling(old.getFileName() + "-krill-1.0");
    };


    static String describe (Format format, String index) {
        return switch (format) {
            case CURRENT -> index + " is an index of Krill 1.x (Lucene "
                    + org.apache.lucene.util.Version.LATEST + ").";
            case OLD -> index + " is an index of Krill 0.x (Lucene 5),"
                    + " which Krill 1.x and Kustvakt 2.x cannot use."
                    + " Upgrade it to " + defaultNewIndex(Path.of(index))
                    + " with: java -jar krill-index-upgrade.jar upgrade "
                    + index;
            case NEWER -> index + " is an index of a newer Krill than Krill"
                    + " 1.x (Lucene " + org.apache.lucene.util.Version.LATEST
                    + ").";
            case NONE -> "There is no index in " + index + ".";
        };
    };


    /**
     * Move a Krill 0.x index to a new Krill 1.x index: export its
     * documents to work, index them with the Indexer of Krill 1.x on
     * all cores and verify the new index. The exported documents are
     * removed if the new index is complete, and kept otherwise.
     *
     * @return whether the new index has the same documents
     */
    public static boolean upgrade (Path oldIndex, Path newIndex, Path work,
            PrintStream log) throws IOException {
        for (Path p : List.of(newIndex, work)) {
            if (Files.isDirectory(p)) {
                try (var entries = Files.list(p)) {
                    if (entries.findAny().isPresent())
                        throw new IOException(p + " is not empty");
                };
            }
            else if (Files.exists(p))
                throw new IOException(p + " is not a directory");
        };
        checkSpace(oldIndex, newIndex, work);
        long start = System.nanoTime();
        List<Path> zips = export(oldIndex, work, 1000, log);
        if (zips.isEmpty())
            throw new IOException("There are no documents in " + oldIndex);
        log.println("Indexing the exported documents to " + newIndex);
        de.ids_mannheim.korap.index.Indexer.main(new String[] { "-i",
                String.join(";", zips.stream().map(Path::toString).toList()),
                "-o", newIndex.toString(), "-a", "-t", "0" });
        log.println("Verifying " + newIndex);
        if (!verify(oldIndex, newIndex, log)) {
            log.println("The new index differs from " + oldIndex
                    + ", the exported documents are kept in " + work);
            return false;
        };
        try (var paths = Files.walk(work)) {
            for (Path p : paths.sorted(Collections.reverseOrder()).toList())
                Files.delete(p);
        };
        log.println("Upgraded " + oldIndex + " to " + newIndex + " in "
                + (System.nanoTime() - start) / 60_000_000_000L
                + " minutes. Use " + newIndex + " as the index.");
        return true;
    };


    /**
     * Write the documents of a Krill 0.x index as KorAP JSON to zip
     * files krill-00000.zip, krill-00001.zip, ... in the order of the
     * index, one zip file for each block of perZip documents, on all
     * cores.
     */
    public static List<Path> export (Path oldIndex, Path outDir,
            int perZip, PrintStream log) throws IOException {
        Files.createDirectories(outDir);
        List<Path> zips = Collections.synchronizedList(new ArrayList<>());
        try (DirectoryReader r = DirectoryReader
                .open(FSDirectory.open(oldIndex))) {
            FieldInfos fis = MultiFields.getMergedFieldInfos(r);
            String tokenField = tokenField(fis);
            Bits live = MultiFields.getLiveDocs(r);
            AtomicInteger n = new AtomicInteger(), done = new AtomicInteger();
            int blocks = inBlocks(r.maxDoc(), perZip, (b, from, to) -> {
                Path p = outDir.resolve(String.format("krill-%05d.zip", b));
                ZipOutputStream zip = null;
                for (int i = from; i < to; i++) {
                    if (live != null && !live.get(i))
                        continue;
                    Document doc = r.document(i);
                    Map<String, Object> json = toKrillJson(r, i, doc, fis,
                            tokenField);
                    if (zip == null) {
                        zips.add(p);
                        zip = new ZipOutputStream(Files.newOutputStream(p));
                        // Compressing takes most of the time otherwise
                        zip.setLevel(Deflater.BEST_SPEED);
                    };
                    zip.putNextEntry(new ZipEntry(String.format("%08d-%s.json",
                            i, String.valueOf(doc.get("textSigle"))
                                    .replace('/', '-'))));
                    zip.write(MAPPER.writeValueAsBytes(json));
                    zip.closeEntry();
                    n.incrementAndGet();
                };
                if (zip != null)
                    zip.close();
                log.println(done.incrementAndGet() + " of "
                        + ((r.maxDoc() + perZip - 1) / perZip)
                        + " blocks exported");
            });
            Collections.sort(zips);
            log.println("Exported " + n + " documents to " + zips.size()
                    + " zip files in " + outDir + " (" + blocks + " blocks)");
        };
        return zips;
    };


    interface Block {
        void run (int block, int from, int to) throws IOException;
    };


    // Runs block for [0, size), [size, 2 * size), ... up to maxDoc on all
    // cores (the readers of Lucene 5 are thread-safe, those of Lucene 10
    // have to be fetched for each block); returns the number of blocks
    static int inBlocks (int maxDoc, int size, Block block) {
        int blocks = (maxDoc + size - 1) / size;
        IntStream.range(0, blocks).parallel().forEach(b -> {
            try {
                block.run(b, b * size, Math.min(maxDoc, (b + 1) * size));
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        return blocks;
    };


    // The field with the token stream (the only one with payloads)
    static String tokenField (FieldInfos fis) {
        String name = null;
        for (FieldInfo fi : fis) {
            if (fi.hasPayloads()) {
                if (name != null)
                    throw new IllegalStateException(
                            "Several fields with payloads: " + name + ", "
                                    + fi.name);
                name = fi.name;
            };
        };
        if (name == null)
            throw new IllegalStateException("No token stream field found");
        return name;
    };


    static Map<String, Object> toKrillJson (DirectoryReader r, int docId,
            Document doc, FieldInfos fis, String tokenField)
            throws IOException {
        String sigle = doc.get("textSigle");

        // Metadata, with the koral:field type from how Krill 0.x indexed it
        List<Map<String, Object>> fields = new ArrayList<>();
        for (IndexableField f : doc.getFields()) {
            String key = f.name();
            if (key.equals(tokenField) || INDEX_DATES.contains(key)
                    || DATA.contains(key))
                continue;
            if (doc.getFields(key).length > 1)
                throw new IllegalStateException(key + " has several values in "
                        + sigle);
            FieldInfo fi = fis.fieldInfo(key);
            Number num = f.numericValue();
            String value = num != null ? num.toString() : f.stringValue();
            Object jsonValue = value;
            String type;
            if (num instanceof Integer) {
                // Krill 0.x stores dates as integers (YYYYMMDD)
                type = "type:date";
                String d = String.format("%08d", num.intValue());
                jsonValue = d.substring(0, 4) + "-" + d.substring(4, 6) + "-"
                        + d.substring(6, 8);
            }
            else if (num != null) {
                // ... and integers as doubles
                type = "type:integer";
                jsonValue = num.intValue();
            }
            else if (fi.getIndexOptions() == IndexOptions.NONE) {
                type = value.startsWith("data:") ? "type:attachement"
                        : "type:store";
            }
            else if (fi.getIndexOptions() == IndexOptions.DOCS_AND_FREQS) {
                // As a string, so it is stored unchanged (an array of one
                // empty keyword would become " ")
                type = "type:keywords";
            }
            else if (fi.hasVectors()) {
                type = "type:text";
            }
            else {
                type = "type:string";
            };
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("@type", "koral:field");
            field.put("key", key);
            field.put("type", type);
            field.put("value", jsonValue);
            fields.add(field);
        };

        // Token stream from the term vector, with the original payload
        // bytes (including the offsets Krill puts in front of them)
        List<List<String>> stream = new ArrayList<>();
        Terms tv = r.getTermVector(docId, tokenField);
        if (tv == null)
            throw new IllegalStateException("No token stream in " + sigle);
        TermsEnum te = tv.iterator(null);
        BytesRef term;
        DocsAndPositionsEnum dp = null;
        while ((term = te.next()) != null) {
            String surface = ESCAPE.matcher(term.utf8ToString())
                    .replaceAll("\\\\$1");
            dp = te.docsAndPositions(null, dp,
                    DocsAndPositionsEnum.FLAG_PAYLOADS);
            dp.nextDoc();
            for (int n = dp.freq(); n > 0; n--) {
                int pos = dp.nextPosition();
                while (stream.size() <= pos)
                    stream.add(new ArrayList<>());
                stream.get(pos).add(surface + payload(dp.getPayload()));
            };
        };
        if (stream.isEmpty() || stream.contains(List.of()))
            throw new IllegalStateException(
                    "Token stream with gaps in " + sigle);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("text", doc.get(tokenField));
        data.put("name", tokenField);
        for (String key : DATA)
            if (doc.get(key) != null)
                data.put(key, doc.get(key));
        data.put("stream", stream);

        Map<String, Object> json = new LinkedHashMap<>();
        json.put("@context",
                "http://korap.ids-mannheim.de/ns/koral/0.4/context.jsonld");
        json.put("@type", "koral:corpus");
        json.put("fields", fields);
        json.put("data", data);
        return json;
    };


    // Payload in the notation of Krill's MultiTerm, byte by byte equal
    static String payload (BytesRef pl) {
        if (pl == null || pl.length == 0)
            return "";
        StringBuilder sb = new StringBuilder("$");
        ByteBuffer bb = ByteBuffer.wrap(pl.bytes, pl.offset, pl.length);
        while (bb.remaining() >= 4)
            sb.append("<i>").append(bb.getInt());
        while (bb.hasRemaining())
            sb.append("<b>").append(bb.get());
        return sb.toString();
    };


    /**
     * Check that the Krill 1.x index has every document of the Krill 0.x
     * index with the same terms, positions, payloads and stored fields.
     */
    public static boolean verify (Path oldIndex, Path newIndex,
            PrintStream log) throws IOException {
        Map<String, String> before = fingerprints5(oldIndex, null, null);
        Map<String, String> after = fingerprints10(newIndex, null, null);
        int differ = 0, missing = 0;
        String firstDifferent = null;
        for (Map.Entry<String, String> e : before.entrySet()) {
            String fp = after.get(e.getKey());
            if (fp == null) {
                log.println("Missing: " + e.getKey());
                missing++;
            }
            else if (!fp.equals(e.getValue())) {
                log.println("Different: " + e.getKey());
                if (firstDifferent == null)
                    firstDifferent = e.getKey();
                differ++;
            };
        };
        int added = 0;
        for (String sigle : after.keySet())
            if (!before.containsKey(sigle)) {
                log.println("Not in the old index: " + sigle);
                added++;
            };
        log.println(before.size() + " documents, " + differ + " different, "
                + missing + " missing, " + added + " added; order "
                + (List.copyOf(before.keySet())
                        .equals(List.copyOf(after.keySet())) ? "kept"
                                : "changed"));
        if (firstDifferent != null)
            showDifference(oldIndex, newIndex, firstDifferent, log);
        return differ == 0 && missing == 0 && added == 0;
    };


    // What only one of the indexes has in a document
    static void showDifference (Path oldIndex, Path newIndex, String sigle,
            PrintStream log) throws IOException {
        List<String> before = new ArrayList<>(), after = new ArrayList<>();
        fingerprints5(oldIndex, sigle, before);
        fingerprints10(newIndex, sigle, after);
        List<String> onlyBefore = new ArrayList<>(before);
        onlyBefore.removeAll(after);
        List<String> onlyAfter = new ArrayList<>(after);
        onlyAfter.removeAll(before);
        log.println("In " + sigle + " only in the old index ("
                + onlyBefore.size() + ", up to 20):");
        onlyBefore.stream().limit(20).forEach(l -> log.println("  " + l));
        log.println("... only in the new index (" + onlyAfter.size()
                + ", up to 20):");
        onlyAfter.stream().limit(20).forEach(l -> log.println("  " + l));
    };


    // Fingerprint of each document; the lines of the document detailSigle
    // go to detail
    static Map<String, String> fingerprints5 (Path index, String detailSigle,
            List<String> detail) throws IOException {
        try (DirectoryReader r = DirectoryReader
                .open(FSDirectory.open(index))) {
            String tokenField = tokenField(MultiFields.getMergedFieldInfos(r));
            Bits live = MultiFields.getLiveDocs(r);
            String[] sigles = new String[r.maxDoc()], fps = new String[r.maxDoc()];
            inBlocks(r.maxDoc(), 1000, (b, from, to) -> {
                for (int i = from; i < to; i++) {
                    if (live != null && !live.get(i))
                        continue;
                    List<String> lines = new ArrayList<>();
                    Document doc = r.document(i);
                    for (IndexableField f : doc.getFields())
                        if (!INDEX_DATES.contains(f.name()))
                            lines.add(stored(f.name(), f.numericValue(),
                                    f.stringValue()));
                    TermsEnum te = r.getTermVector(i, tokenField)
                            .iterator(null);
                    BytesRef t;
                    DocsAndPositionsEnum dp = null;
                    while ((t = te.next()) != null) {
                        dp = te.docsAndPositions(null, dp,
                                DocsAndPositionsEnum.FLAG_PAYLOADS);
                        dp.nextDoc();
                        for (int n = dp.freq(); n > 0; n--) {
                            int pos = dp.nextPosition();
                            BytesRef pl = dp.getPayload();
                            lines.add(term(t.utf8ToString(), pos,
                                    pl == null ? null
                                            : HexFormat.of().formatHex(pl.bytes,
                                                    pl.offset,
                                                    pl.offset + pl.length)));
                        };
                    };
                    sigles[i] = doc.get("textSigle");
                    fps[i] = digest(lines, sigles[i], detailSigle, detail);
                };
            });
            return inOrder(sigles, fps);
        }
    };


    static Map<String, String> fingerprints10 (Path index,
            String detailSigle, List<String> detail) throws IOException {
        try (org.apache.lucene.index.DirectoryReader r = org.apache.lucene.index.DirectoryReader
                .open(org.apache.lucene.store.FSDirectory.open(index))) {
            String tokenField = null;
            for (org.apache.lucene.index.FieldInfo fi : org.apache.lucene.index.FieldInfos
                    .getMergedFieldInfos(r))
                if (fi.hasPayloads())
                    tokenField = fi.name;
            String tf = tokenField;
            org.apache.lucene.util.Bits live = org.apache.lucene.index.MultiBits
                    .getLiveDocs(r);
            String[] sigles = new String[r.maxDoc()], fps = new String[r.maxDoc()];
            inBlocks(r.maxDoc(), 1000, (b, from, to) -> {
                org.apache.lucene.index.StoredFields sf = r.storedFields();
                org.apache.lucene.index.TermVectors tvs = r.termVectors();
                for (int i = from; i < to; i++) {
                    if (live != null && !live.get(i))
                        continue;
                    List<String> lines = new ArrayList<>();
                    org.apache.lucene.document.Document doc = sf.document(i);
                    for (org.apache.lucene.index.IndexableField f : doc
                            .getFields())
                        if (!INDEX_DATES.contains(f.name()))
                            lines.add(stored(f.name(), f.numericValue(),
                                    f.stringValue()));
                    org.apache.lucene.index.TermsEnum te = tvs.get(i, tf)
                            .iterator();
                    org.apache.lucene.util.BytesRef t;
                    org.apache.lucene.index.PostingsEnum pe = null;
                    while ((t = te.next()) != null) {
                        pe = te.postings(pe,
                                org.apache.lucene.index.PostingsEnum.PAYLOADS);
                        pe.nextDoc();
                        for (int n = pe.freq(); n > 0; n--) {
                            int pos = pe.nextPosition();
                            org.apache.lucene.util.BytesRef pl = pe
                                    .getPayload();
                            lines.add(term(t.utf8ToString(), pos,
                                    pl == null ? null
                                            : HexFormat.of().formatHex(pl.bytes,
                                                    pl.offset,
                                                    pl.offset + pl.length)));
                        };
                    };
                    sigles[i] = doc.get("textSigle");
                    fps[i] = digest(lines, sigles[i], detailSigle, detail);
                };
            });
            return inOrder(sigles, fps);
        }
    };


    // The fingerprints by sigle in the order of the index
    static Map<String, String> inOrder (String[] sigles, String[] fps) {
        Map<String, String> bySigle = new LinkedHashMap<>();
        for (int i = 0; i < sigles.length; i++)
            if (sigles[i] != null)
                bySigle.put(sigles[i], fps[i]);
        return bySigle;
    };


    // Without the index dates, which Krill sets when indexing
    static String stored (String name, Number num, String value) {
        return "S\t" + name + "\t" + (num != null ? num.toString() : value);
    };


    static String term (String term, int pos, String payloadHex) {
        return "T\t" + term + "\t" + pos + "\t"
                + (payloadHex == null ? "" : payloadHex);
    };


    static String digest (List<String> lines, String sigle,
            String detailSigle, List<String> detail) {
        Collections.sort(lines);
        if (sigle.equals(detailSigle))
            synchronized (detail) {
                detail.addAll(lines);
            };
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String line : lines)
                md.update((line + "\n").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    };
};
