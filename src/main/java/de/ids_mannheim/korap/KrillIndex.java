package de.ids_mannheim.korap;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.LocalDate;
// Java core classes
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.ConcurrentMergeScheduler;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexFormatTooNewException;
import org.apache.lucene.index.IndexFormatTooOldException;
import org.apache.lucene.index.SegmentInfos;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.Version;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.Terms;
import org.apache.lucene.index.TermsEnum;
// Lucene classes
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.Weight;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.queries.spans.SpanQuery;
import de.ids_mannheim.korap.query.spans.KrillSpans;
import de.ids_mannheim.korap.collection.QueryDocs;
import de.ids_mannheim.korap.query.spans.SpanWeights;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.FixedBitSet;
import org.apache.lucene.util.automaton.CompiledAutomaton;
import org.apache.lucene.util.automaton.RegExp;
// Log4j Logger classes
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.benmanes.caffeine.cache.*;

import com.fasterxml.jackson.databind.ObjectMapper;

// Krill classes
import de.ids_mannheim.korap.index.FieldDocument;
import de.ids_mannheim.korap.index.KeywordAnalyzer;
import de.ids_mannheim.korap.index.PositionsToOffset;
import de.ids_mannheim.korap.index.SpanInfo;
import de.ids_mannheim.korap.index.TermInfo;
import de.ids_mannheim.korap.index.TextAnalyzer;
import de.ids_mannheim.korap.index.TimeOutThread;
import de.ids_mannheim.korap.response.Match;
import de.ids_mannheim.korap.response.MatchCollector;
import de.ids_mannheim.korap.response.MetaFields;
import de.ids_mannheim.korap.response.Result;
import de.ids_mannheim.korap.response.SearchContext;
import de.ids_mannheim.korap.response.Text;
import de.ids_mannheim.korap.util.Fingerprinter;
import de.ids_mannheim.korap.util.KrillDate;
import de.ids_mannheim.korap.util.KrillProperties;
import de.ids_mannheim.korap.util.QueryException;
import de.ids_mannheim.korap.util.LeafSum;
import de.ids_mannheim.korap.util.ReaderKeys;

import static com.fasterxml.jackson.core.StreamReadConstraints.DEFAULT_MAX_STRING_LEN;

/**
 * <p>KrillIndex implements a simple API for searching in and writing
 * to a
 * Lucene index and requesting several information about the index'
 * nature.
 * Please consult {@link Krill} for the preferred use of this
 * class.</p>
 * 
 * <blockquote><pre>
 * // Create new file backed index
 * KrillIndex ki = new KrillIndex(
 * new MMapDirectory(new File("/myindex"))
 * );
 * 
 * // Add documents to the index
 * ki.addDoc(1, "{\"ID\":\"WPD-001\", ... }");
 * ki.addDoc(2, "{\"ID\":\"WPD-002\", ... }");
 * 
 * // Apply Krill searches on the index
 * String koral = "{\"@type\":"koral:group", ... }";
 * Result result = new Krill(koral).apply(ki);
 * </pre></blockquote>
 * 
 * <p>Properties can be stored in a properies file called
 * <tt>krill.properties</tt>.
 * 
 * @author diewald
 */
/*
 * Concerning parallel processing:
 * ===============================
 * Search /could/ be run in parallel on atomic readers
 * (although Lucene developers strongly discourage that).
 * Benefits are not clear and would need some benchmarks,
 * the huge drawback would be more complicated testing.
 * Aside from (probably) co-occurrence analysis, shared memory
 * is not an important thing, so I guess the preferred
 * way of using Krill on multicore machines for now is by using
 * the same mechanism as for distribution:
 * Running multiple nodes (and separated indices) per machine,
 * registered independently at the Zookeeper.
 *
 * On the other hand: Threaded indexing should be implemented!
 */
/*
  TODO: Use FieldCache!!!
  TODO: Add word count as a meta data field!
  TODO: Improve validation of document import!
  TODO: Don't store the text in the token field!
        (It has only to be lifted for match views!
        Benchmark how worse that is!)
  TODO: Support layer for specific foundries in terminfo (IMPORTANT)
  TODO: Reuse the indexreader everywhere - it should be threadsafe!
  TODO: Support document removal!
  TODO: Support document update!
  TODO: Support callback for interrupts (to stop the searching)!

  http://invertedindex.blogspot.co.il/2009/04/lucene-dociduid-mapping-and-payload.html
  see korap/search.java -> retrieveTokens

  Support frequency search with regular expressions, so multiple bookkeeping:
  c<:VVFIN:ging:gehen:past::
  c>:VVFIN:gnig:neheg:past::
  -> search for frequencies of VVFIN/gehen
  -> c:VVFIN:[^:]*?:gehen:past:...
*/
public final class KrillIndex implements IndexInfo {

    // Logger
    private final static Logger log = LoggerFactory.getLogger(KrillIndex.class);

    // This advices the java compiler to ignore all loggings
    public static final boolean DEBUG = false;

    // TODO: Use configuration instead.
    // Last line of defense against DOS
    // Keep in mind - upsert requires 2 commits
    // and isn't atomic
    private int autoCommit = 10000;
    private String version = "Unknown";
    private String name = "Unknown";

    private String indexRevision;
    
    // Temp:
    private volatile IndexReader reader;

    private volatile IndexWriter writer;
    private volatile boolean readerOpen = false;

    // Why the index cannot be read by this version (see incompatible)
    private volatile String incompatible = null;
    private volatile IOException indexFormatError = null;
    private volatile boolean writerOpen = false;

    // Writer tuning for concurrent bulk indexing (0 = Lucene defaults)
    private int writerThreads = 0;
    private double ramBufferSizeMB = 0;
    private Directory directory;

    // The commit counter is only there for
    // counting unstaged changes per thread (for bulk insertions)
    // It does not represent real unstaged documents.
    private final AtomicInteger commitCounter = new AtomicInteger(0);
    // Creates the spans of the current search
    private ObjectMapper mapper = new ObjectMapper();

    // Prelim CacheKey
    record PrelimCacheKey(int queryHash, int collHash, short itemsPerRessource) {}

    // CacheKey
    record SearchCacheKey(PrelimCacheKey prelimck, String atomicHash) {}

    // CacheValue
    record SearchCacheValue(long matchCount, long matchDocCount) {}

    Cache<SearchCacheKey, SearchCacheValue> searchCache;
    
    // private ByteBuffer bbTerm;

    // Some initializations ...
    {
        Properties prop = KrillProperties.loadDefaultProperties();
        Properties info = KrillProperties.loadInfo();
        
        if (info != null) {
            this.version = info.getProperty("krill.version");
            this.name = info.getProperty("krill.name");
        };

        // Check for auto commit value
        String autoCommitStr = null;
        String cacheSizeStr = null;
        int cacheSize = (64 * 1024 * 1024); // 64 MB 
        if (prop != null) {
            autoCommitStr = prop.getProperty("krill.index.commit.auto");
            cacheSizeStr = prop.getProperty("krill.cache.size");
        }
        
        if (autoCommitStr != null) {
            try {
                this.autoCommit = Integer.parseInt(autoCommitStr);
            }
            catch (NumberFormatException e) {
                log.error(
                        "krill.index.commit.auto expected to be a numerical value");
            };
        };

        if (cacheSizeStr != null) {
            try {
                int retVal = Integer.parseInt(cacheSizeStr);
                cacheSize = retVal;
            } catch (NumberFormatException e) {
                log.warn("krill.cache.size expected to be a numerical value");
            }
        };

        searchCache = Caffeine.newBuilder()
            .maximumWeight(cacheSize)
            .weigher((SearchCacheKey key, SearchCacheValue value) -> 80) // estimate per-entry size
            .build();
    };


    /**
     * Constructs a new KrillIndex.
     * This will be in-memory.
     * 
     * @throws IOException
     */
    public KrillIndex () throws IOException {
        this((Directory) new ByteBuffersDirectory());
    };


    /**
     * Constructs a new KrillIndex bound to a persistant index.
     * 
     * @param directory
     *            A {@link Directory} pointing to an index
     * @throws IOException
     */
    public KrillIndex (Directory directory) throws IOException {
        this.directory = directory;
        this.checkIndexFormat();
    };


    /**
     * Constructs a new KrillIndex bound to a persistant index,
     * that will be lifted as an mmap.
     * 
     * @param path
     *            A path pointing to an mmapable index
     * @throws IOException
     */
    public KrillIndex (Path path) throws IOException {
        this.directory = new MMapDirectory(path);
        this.checkIndexFormat();
    };


    /**
     * Report an index written by an incompatible version of Krill
     * (i.e. of Lucene) when the index is opened, not only with the
     * first search.
     */
    private void checkIndexFormat () {
        try {
            SegmentInfos.readLatestCommit(this.directory);
        }
        catch (IndexFormatTooOldException | IndexFormatTooNewException e) {
            this.incompatible(e);
        }
        catch (IOException e) {
            // E.g. no index yet; reported when the reader is opened
        };
    };


    // Explain how to resolve an incompatible index format
    private void incompatible (IOException e) {
        String location = this.directory instanceof FSDirectory
                ? ((FSDirectory) this.directory).getDirectory().toString()
                : this.directory.toString();
        boolean first = this.incompatible == null;
        String self = "Krill " + this.version + " (Lucene " + Version.LATEST
                + ")";
        this.indexFormatError = e;
        this.incompatible = "The index in " + location + " was built by "
                + (e instanceof IndexFormatTooNewException ? "a newer"
                        : "an older")
                + ", incompatible version of Krill than " + self
                + ". Use a version of Krill that can read it, or rebuild"
                + " the index with the Krill-Indexer of " + self
                + ". Krill 1.0 and later (Lucene 10) and earlier versions"
                + " cannot read each other's indexes (see \"Upgrading to"
                + " Krill 1.0\" in the Readme of Krill). Cause: "
                + e.getMessage();
        // Searches retry to open the index, but log it only once
        if (first)
            log.error(this.incompatible);
    };


    /**
     * The reason why the index cannot be read by this version of
     * Krill: an {@link IndexFormatTooNewException} for an index
     * written by a newer version of Krill (i.e. of Lucene), an
     * {@link IndexFormatTooOldException} for an index written by an
     * older one, or <tt>null</tt> if the format of the index is
     * readable (or there is no index yet). Applications like
     * Kustvakt use it to explain the problem in their own terms.
     */
    public IOException getIndexFormatError () {
        return this.indexFormatError;
    };


    /**
     * Get the version number of the index.
     * 
     * @return A string containing the version number.
     */
    public String getVersion () {
        return this.version;
    };

    public void setMaxStringLength(int maxStringLength) {
        if (maxStringLength < DEFAULT_MAX_STRING_LEN) {
            throw new IllegalArgumentException("Maximum string length must not be smaller than the default value: "
                    + DEFAULT_MAX_STRING_LEN);
        }

        StreamReadConstraints constraints = StreamReadConstraints.builder()
                .maxStringLength(maxStringLength)
                .build();

        JsonFactory factory = JsonFactory.builder()
                .streamReadConstraints(constraints)
                .build();

        this.mapper = new ObjectMapper(factory);
        log.info("Maximum string length set to {}.", maxStringLength);
    }

    /**
     * Get the name of the index.
     * 
     * @return A string containing the name of the index.
     */
    public String getName () {
        return this.name;
    };


    /**
     * The Lucene {@link IndexReader} object.
     * 
     * Will be opened, in case it's closed.
     * 
     * @return The {@link IndexReader} object.
     */
    public IndexReader reader () {
        // Todo: Maybe use DirectoryReader.openIfChanged(DirectoryReader)       
        if (!readerOpen)
            this.openReader();
        if (!readerOpen)
            return null;

        return this.reader;
    };


    /**
     * The Lucene {@link IndexWriter} object.
     * 
     * Will be created, in case it doesn't exist yet.
     * 
     * @return The {@link IndexWriter} object.
     * @throws IOException
     */
    public IndexWriter writer () throws IOException {
        // Open writer if not already opened
        if (!writerOpen)
            this.openWriter();
        if (!writerOpen)
            return null;
        return this.writer;
    };
    

    /** AI generated
     * 
     * Check whether JVM heap usage exceeds the configured memory limit.
     * Returns <tt>false</tt> when the limit is 0 (disabled).
     *
     * @param limitMB Maximum allowed heap usage in megabytes (0 = disabled)
     * @return <tt>true</tt> if heap usage exceeds the limit
     */
    private static boolean isMemoryExceeded (long limitMB) {
        if (limitMB <= 0)
            return false;
        Runtime rt = Runtime.getRuntime();
        long usedMB = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        return usedMB > limitMB;
    };

    /**
     * Tune the {@link IndexWriter} for concurrent bulk indexing.
     * Has to be called before the writer is opened.
     *
     * @param threads
     *            Number of threads adding documents concurrently.
     *            Values &gt; 1 raise Lucene's limit of concurrently
     *            indexing threads (default 8) and the number of
     *            merge threads.
     * @param ramBufferSizeMB
     *            Total RAM buffer of the writer in MB
     *            (shared by all indexing threads); 0 keeps
     *            Lucene's default of 16 MB.
     */
    public void configureWriter (int threads, double ramBufferSizeMB) {
        if (writerOpen)
            log.warn("Writer already open - configuration is ignored");
        this.writerThreads = threads;
        this.ramBufferSizeMB = ramBufferSizeMB;
    };


    // Open index writer
    private synchronized void openWriter () {
        if (writerOpen) {
            return;
        };

        try {

            // Add analyzers
            // This is just for legacy reasons
            Map<String, Analyzer> analyzerPerField = new HashMap<String, Analyzer>();
            analyzerPerField.put("textClass", new KeywordAnalyzer());
            analyzerPerField.put("keywords", new KeywordAnalyzer());
            analyzerPerField.put("foundries", new KeywordAnalyzer());
            PerFieldAnalyzerWrapper analyzer = new PerFieldAnalyzerWrapper(
                new TextAnalyzer(), analyzerPerField);

            // Create configuration with base analyzer
            IndexWriterConfig iwc = new IndexWriterConfig(analyzer);

            // IndexWriter has no limit on concurrent indexing threads
            // anymore (setMaxThreadStates() was removed after Lucene
            // 5.2), so the number of threads only sets the merge threads
            if (this.writerThreads > 1) {
                ConcurrentMergeScheduler cms = new ConcurrentMergeScheduler();
                int mergeThreads = Math.max(4, this.writerThreads / 4);
                cms.setMaxMergesAndThreads(mergeThreads + 5, mergeThreads);
                cms.disableAutoIOThrottle();
                iwc.setMergeScheduler(cms);
                log.info("Writer configured for {} indexing threads, {} merge threads",
                         this.writerThreads, mergeThreads);
            };

            if (this.ramBufferSizeMB > 0) {
                iwc.setRAMBufferSizeMB(this.ramBufferSizeMB);
                log.info("Writer RAM buffer set to {} MB", this.ramBufferSizeMB);
            };

            this.writer = new IndexWriter(this.directory, iwc);
            writerOpen = true;
        }

        // Failed to open writer
        catch (IOException e) {
            // e.printStackTrace();
            log.warn(e.getLocalizedMessage());
        };
    };


    // Open index reader
    // Synchronized: concurrent first searches would otherwise open (and
    // leak) one reader each
    private synchronized void openReader () {
        if (readerOpen) {
            return;
        };

        try {
            // open reader
            DirectoryReader r = DirectoryReader.open(this.directory);
            // Lucene creates the reader context lazily and not
            // thread-safely; concurrent searches would get different
            // contexts, and weights do not fit the leaves of another one
            r.getContext();
            this.reader = r;
            readerOpen = true;
        }

        catch (IndexFormatTooOldException | IndexFormatTooNewException e) {
            this.incompatible(e);
        }

        // Failed to open reader
        catch (IOException e) {
            // This is in tests most of the time
            // no problem, because the message just says
            // "No segments found", because the reader
            // is empty initially.
            log.warn(e.getLocalizedMessage());
        };
    };


    // Close index reader
    public synchronized void closeReader () throws IOException {
        if (readerOpen || this.reader != null) {
            this.reader.close();
            this.reader = null;
            readerOpen = false;
        };
    };


    // Close index writer
    public void closeWriter () throws IOException {
        if (writerOpen || this.writer != null) {
            this.writer.close();
            this.writer = null;
            writerOpen = false;
        };
    };


    /**
     * Close the associated {@link IndexReader} and the associated
     * {@link IndexWriter},
     * in case they are opened.
     * 
     * @throws IOException
     */
    public void close () throws IOException {
        this.closeWriter();
        this.closeReader();
    };


    /**
     * Commit staged data to the index,
     * if the commit counter indicates there is staged data.
     * 
     * @param force
     *            Force the commit,
     *            even if there is no staged data.
     * @throws IOException
     */
    public void commit (boolean force) throws IOException {
        // There is something to commit
        if (commitCounter.get() > 0 || force)
            this.commit();
    };


    /**
     * Commit staged data to the index.
     * 
     * @throws IOException
     */
    public void commit () throws IOException {
        log.info("Internal committing index ... ");
        this.writer().commit();
        commitCounter.set(0);
        this.closeReader();
    };


    /**
     * Get autocommit value.
     * 
     * @return The autocommit value.
     */
    public int getAutoCommit () {
        return this.autoCommit;
    };


    /**
     * Set the autocommit value.
     * 
     * @param value
     *            The autocommit value.
     */
    public void setAutoCommit (int value) {
        this.autoCommit = value;
    };
    
    /**
     * Update a document in the index as a {@link FieldDocument}
     * if it already exists (based on the textSigle), otherwise
     * insert it to the index.
     * 
     * @param doc
     *            The {@link FieldDocument} to add to the index.
     * @return The {@link FieldDocument}, which means, the same
     *         object, that was passed to the method.
     */
    public FieldDocument upsertDoc (FieldDocument doc) {
        if (doc == null)
            return doc;

        if (!hasTokenField(doc)) {
            log.error(
                "Rejecting upsert for document '{}': no token stream - "
                + "existing document (if any) will not be removed",
                doc.getTextSigle()
            );
            return doc;
        }

        // Create a filter based on the corpusID and the docID
        String textSigle = doc.getTextSigle();
        KrillDate current = new KrillDate(LocalDate.now());
        KrillDate indexCreationDate = current;
        KrillDate indexLastModified = current;
               
        // Delete the document if exists
        if (textSigle != null) {

            // First find the document
            Query query = new TermQuery(new Term("textSigle", textSigle));
            
            try {
                // Iterate over all atomic indices and find the matching document

            UPSERT:
                while (true) {

                    if (this.reader() != null) {

                        Weight weight = QueryDocs.createWeight(query,
                                this.reader().getContext());

                        for (LeafReaderContext atomic : this.reader().leaves()) {
                        
                            // The reader is closed
                            /*
                            if (this.reader.getRefCount() == 0) {

                                // Retry update
                                break;
                            };
                            */
                        
                            // Retrieve the single document of interest
                            int localDocID = firstLiveDoc(weight, atomic);

                            if (localDocID == DocIdSetIterator.NO_MORE_DOCS) {
                                continue;
                            };

                            // We've found the correct document! Hurray!
                            if (DEBUG)
                                log.trace("We've found a matching document");
                            
                            // TODO: Probably use
                            // document(int docID, StoredFieldVisitor visitor)
                            Document storedDoc = atomic.reader().storedFields()
                                    .document(localDocID);

                            // Document is loadable
                            if (storedDoc != null) {
                                IndexableField indexCreationField =
                                    storedDoc.getField("indexCreationDate");
                        
                                if (indexCreationField == null) {
                                    indexCreationDate = current;
                                }
                                else {
                                    indexCreationDate = new KrillDate(
                                        indexCreationField.numericValue().toString()
                                        );
                                };
                            };

                            this.delDocs("textSigle", textSigle);
                            break UPSERT;
                        };
                    }
                    else {
                        log.warn("Reader is null");
                    };
                    break;
                };
            }

            catch (IOException e) {
                log.error("Unable to upsert document");
            };
        };

        doc.addDate("indexCreationDate", indexCreationDate.toDisplay());
        doc.addDate("indexLastModified", indexLastModified.toDisplay());

        return this.addDoc(doc);
    };


    /**
     * Update a document in the index as a {@link FieldDocument}
     * if it already exists (based on the textSigle), otherwise
     * insert it to the index.
     * 
     * @param json
     *            The JSON document to add to the index.
     * @return The {@link FieldDocument}.
     */
    public FieldDocument upsertDoc (InputStream json, boolean gzip) {
        return this.upsertDoc(_fromFile(json, gzip));
    };  
    

    /**
     * Check if a FieldDocument has a known token stream field.
     * Checks for "tokens" first (current KorAP-XML-Krill format),
     * then falls back to "base" (legacy format).
     * A document without either field will not contribute
     * to token/sentence/paragraph statistics and cannot be searched.
     *
     * @param doc The FieldDocument to check
     * @return true if the document has a known token field with term vectors
     */
    public boolean hasTokenField (FieldDocument doc) {
        if (doc == null)
            return false;
        IndexableField field = doc.doc.getField("tokens");
        if (field == null)
            field = doc.doc.getField("base");
        return field != null && field.fieldType().storeTermVectors();
    }


    /**
     * Add a document to the index as a {@link FieldDocument}.
     * 
     * @param doc
     *            The {@link FieldDocument} to add to the index.
     * @return The {@link FieldDocument}, which means, the same
     *         object, that was passed to the method.
     */
    public FieldDocument addDoc (FieldDocument doc) {
        if (doc == null)
            return doc;

        if (!hasTokenField(doc)) {
            log.error(
                "Rejecting document '{}': no token stream - "
                + "the document would not contribute to statistics "
                + "and cannot be searched",
                doc.getTextSigle()
            );
            return doc;
        }

        try {

            // Add document to writer
            this.writer().addDocument(doc.compile());
            if (commitCounter.incrementAndGet() > autoCommit) {
                commitCounter.set(0);
                this.commit();
            };
            this.indexRevision = null;
        }

        // Failed to add document
        catch (IOException e) {
            log.error("Unable to add document");
        };
        return doc;
    };


    /**
     * Find the first document of a leaf matched by a weight
     * (see {@link QueryDocs}) that is not deleted.
     * 
     * @return The local document number, or
     *         <tt>NO_MORE_DOCS</tt> if there is no such document.
     */
    private static int firstLiveDoc (Weight weight, LeafReaderContext atomic)
            throws IOException {
        DocIdSetIterator docs = QueryDocs.iterator(weight, atomic);
        if (docs == null)
            return DocIdSetIterator.NO_MORE_DOCS;

        Bits liveDocs = atomic.reader().getLiveDocs();
        int doc = docs.nextDoc();
        while (doc != DocIdSetIterator.NO_MORE_DOCS && liveDocs != null
                && !liveDocs.get(doc))
            doc = docs.nextDoc();
        return doc;
    };


    /**
     * Delete documents of the index by passing field information.
     * 
     * @param field
     *            The meta field name.
     * @param term
     *            The meta field term.
     */
    public boolean delDocs (String field, String term) {
        if (field == null || term == null)
            return false;
        try {
            this.writer().deleteDocuments(new Term(field, term));
            if (commitCounter.incrementAndGet() > autoCommit) {
                commitCounter.set(0);
                this.commit();
            };

            this.indexRevision = null;
            return true;
        }

        // Failed to delete document
        catch (IOException e) {
            log.error("Unable to delete documents");
        };
        return false;
    };


    /**
     * Delete a document of the index by passing a UID.
     * 
     * @param uid
     *            The unique identifier of the document.
     */
    public boolean delDoc (Integer uid) {
        if (uid < 0)
            return false;
        return this.delDocs("UID", uid.toString());
    };


    /**
     * Add a document to the index as a JSON string.
     * 
     * @param json
     *            The document to add to the index as a string.
     * @return The created {@link FieldDocument}.
     * @throws IOException
     */
    public FieldDocument addDoc (String json) {
        return this.addDoc(_fromJson(json));
    };


    /**
     * Add a document to the index as a JSON string
     * with a unique integer ID (unique throughout the index
     * or even throughout the cluster of indices).
     * 
     * @param uid
     *            The unique document identifier.
     * @param json
     *            The document to add to the index as a string.
     * @return The created {@link FieldDocument}.
     * @throws IOException
     */
    public FieldDocument addDoc (Integer uid, String json) {
        FieldDocument fd = _fromJson(json);
        if (fd != null) {
            fd.setUID(uid);
            fd = this.addDoc(fd);
        };
        return fd;
    };


    /**
     * Add a document to the index as a JSON string.
     * 
     * @param json
     *            The document to add to the index as
     *            an {@link InputStream}.
     * @return The created {@link FieldDocument}.
     * @throws IOException
     */
    public FieldDocument addDoc (InputStream json) {
        return this.addDoc(_fromFile(json, false));
    };


    /**
     * Add a document to the index as a JSON string.
     * 
     * @param json
     *            The document to add to the index as
     *            an {@link InputStream}.
     * @param gzip
     *            Boolean value indicating if the file is gzipped.
     * @return The created {@link FieldDocument}.
     * @throws IOException
     */
    public FieldDocument addDoc (InputStream json, boolean gzip) {
        return this.addDoc(_fromFile(json, gzip));
    };
    

    /**
     * Add a document to the index as a JSON string
     * with a unique integer ID (unique throughout the index
     * or even throughout the cluster of indices).
     * 
     * @param uid
     *            The unique document identifier.
     * @param json
     *            The document to add to the index as
     *            an {@link InputStream}.
     * @param gzip
     *            Boolean value indicating if the file is gzipped.
     * @return The created {@link FieldDocument}.
     * @throws IOException
     */
    public FieldDocument addDoc (Integer uid, InputStream json, boolean gzip) {
        FieldDocument fd = _fromFile(json, gzip);
        if (fd != null) {
            fd.setUID(uid);
            return this.addDoc(fd);
        };
        
        return fd;
    };


    // Parse JSON document from Input stream
    private FieldDocument _fromJson (String json) {
        try {
            FieldDocument fd = this.mapper.readValue(json, FieldDocument.class);
            return fd;
        }
        catch (IOException e) {
            log.error("File json not found or unmappable: {}",
                    e.getLocalizedMessage());
        };
        return (FieldDocument) null;
    };


    // Load json document from file
    private FieldDocument _fromFile (InputStream json, boolean gzip) {
        try {
            if (gzip) {

                GZIPInputStream gzipFile = new GZIPInputStream(json);

                // Create json field document
                FieldDocument fd = this.mapper.readValue(
                        gzipFile, FieldDocument.class);
                gzipFile.close();
                return fd;
            };
            FieldDocument field = this.mapper.readValue(json, FieldDocument.class);
            json.close();
            return field;
        }

        // Fail to add json object
        catch (IOException e) {
            log.error("File {} not found", json, e);
        };
        return (FieldDocument) null;
    };


    /**
     * Search for the number of occurrences of different types,
     * e.g. <i>documents</i>, <i>sentences</i> etc.
     * 
     * @param collection
     *            The scope of the numbering by means of a
     *            {@link KrillCollection}
     * @param field
     *            The field containing the textual data and the
     *            annotations as a string.
     * @param type
     *            The type of meta information,
     *            e.g. <i>documents</i> or <i>sentences</i> as a
     *            string.
     * @return The number of the occurrences.
     * @see KrillCollection#numberOf
     */
    public long numberOf (KrillCollection collection, String field,
            String type) {

        collection.setIndex(this);
        try {
            return collection.numberOf(field, type);
        }
        catch (IOException e) {
            log.warn(e.getLocalizedMessage());
        };
        return (long) -1;
    };


    /**
     * Search for the number of occurrences of different types,
     * e.g. <i>documents</i>, <i>sentences</i> etc.
     * 
     * @param field
     *            The field containing the textual data and the
     *            annotations as a string.
     * @param type
     *            The type of meta information,
     *            e.g. <i>documents</i> or <i>sentences</i> as a
     *            string.
     * @return The number of the occurrences.
     * @see KrillCollection#numberOf
     */
    public long numberOf (String field, String type) {
        return this.numberOf(new KrillCollection(this), field, type);
    };


    /**
     * Search for the number of occurrences of different types,
     * e.g. <i>documents<i>, <i>sentences</i> etc., in the
     * <i>base</i> foundry.
     * 
     * @param type
     *            The type of meta information,
     *            e.g. <i>documents</i> or <i>sentences</i> as a
     *            string.
     * @return The number of the occurrences.
     * @see KrillCollection#numberOf
     */
    public long numberOf (String type) {
        return this.numberOf("tokens", type);
    };


    public Text getDoc (String uid) {
        // This is very similar to getMatchInfo

        Text text = new Text();

        // Rewrite parse ID
        uid = Integer.valueOf(Integer.parseInt(uid)).toString();

        Query query = new TermQuery(new Term("UID", uid));

        try {

            Weight weight = QueryDocs.createWeight(query,
                    this.reader().getContext());

            // Iterate over all atomic indices and find the matching document
            for (LeafReaderContext atomic : this.reader().leaves()) {

                // Retrieve the single document of interest
                int localDocID = firstLiveDoc(weight, atomic);

                if (localDocID == DocIdSetIterator.NO_MORE_DOCS)
                    continue;

                // We've found the correct document! Hurray!
                if (DEBUG)
                    log.trace("We've found a matching document");

                // HashSet<String> fields = (HashSet<String>) new Krill()
                //    .getMeta().getFields().clone();
                // fields.add(field);

                // Load the necessary fields of the document

                // TODO: Probably use
                // document(int docID, StoredFieldVisitor visitor)
                Document doc = atomic.reader().storedFields()
                        .document(localDocID);
                text.populateFields(doc);

                return text;
            };
        }
        catch (IOException e) {
            text.addError(600, "Unable to read index", e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());
        };

        text.addError(630, "Document not found");

        return text;
    };


    public String getMatchIDWithContext (String id) {
        /* No includeHighlights */
        return "";
    };


    public Match getMatch (String id) throws QueryException {
        return this.getMatchInfo(id,       // MatchID
                "tokens", // field
                false,    // info
                (ArrayList) null,     // foundry
                (ArrayList) null,     // layer
                false,    // includeSpans
                true,     // includeHighlights
                false     // extendToSentence
        );
    };


    // There is a good chance that some of these methods will die ...
    public Match getMatchInfo (String id, String field, String foundry,
            String layer, boolean includeSpans, boolean includeHighlights)
            throws QueryException {
        return this.getMatchInfo(id, field, true, foundry, layer, includeSpans,
                includeHighlights, false);
    };


    public Match getMatchInfo (String id, String field, String foundry,
            String layer, boolean includeSpans, boolean includeHighlights,
            boolean extendToSentence) throws QueryException {
        return this.getMatchInfo(id, field, true, foundry, layer, includeSpans,
                includeHighlights, extendToSentence);
    };


    public Match getMatchInfo (String id, String field, boolean info,
            String foundry, String layer, boolean includeSpans,
            boolean includeHighlights, boolean extendToSentence)
            throws QueryException {
        ArrayList<String> foundryList = new ArrayList<>(1);
        if (foundry != null)
            foundryList.add(foundry);
        ArrayList<String> layerList = new ArrayList<>(1);
        if (layer != null)
            layerList.add(layer);
        return this.getMatchInfo(id, field, info, foundryList, layerList,
                includeSpans, includeHighlights, extendToSentence);
    };

    public Match getMatchInfo (String idString, String field, boolean info,
                               List<String> foundry, List<String> layer, boolean includeSpans,
                               boolean includeHighlights, boolean extendToSentence)
        throws QueryException {
        return getMatchInfo(
            idString, field, info,
            foundry, layer, includeSpans,
            true, // include Snippets
            false, // include Tokens
            includeHighlights, extendToSentence, false
            );
    }

    public Match getMatchInfo (String idString, String field, boolean info,
            List<String> foundry, List<String> layer, boolean includeSpans,
                               boolean includeSnippets, boolean includeTokens,
                               boolean includeHighlights, boolean extendToSentence)
        throws QueryException {
        return getMatchInfo(
            idString, field, info,
            foundry, layer, includeSpans,
            includeSnippets, includeTokens,
            includeHighlights, extendToSentence, false
            );
    }

    /**
     * Get a match.
     */
    /*
      KorapInfo is associated with a Match and has an array with all informations
      per position in the match.
    */
    public Match getMatchInfo (String idString, String field, boolean info,
            List<String> foundry, List<String> layer, boolean includeSpans,
                               boolean includeSnippets, boolean includeTokens,
                               boolean includeHighlights, boolean extendToSentence,
                               boolean extendToMax)
            throws QueryException {

        if (DEBUG)
            log.trace("Get info on {}", idString);
        
        int maxTokenMatchSize = KrillProperties.maxTokenMatchSize;
        Match match = new Match(maxTokenMatchSize, idString, includeHighlights);

        if (this.getVersion() != null)
            match.setVersion(this.getVersion());

        if (this.getName() != null)
            match.setName(this.getName());

        if (match.getStartPos() == -1)
            return match;

        // A token response for a selected span layer also includes indexed
        // ranges. The HTML annotation format does not distinguish spans from
        // token annotations and omits spans crossing the snippet boundary.
        boolean spanView = includeTokens && !includeSnippets && includeSpans
                && foundry != null && !foundry.isEmpty()
                && layer != null && layer.size() == 1;

        if (includeTokens)
            match.hasTokens = true;

        if (includeSnippets) {
            match.hasSnippet = true;
        } else {
            includeHighlights = false;
            includeSpans = false;
            info = false;
        };
        
        // Create a filter based on the corpusID and the docID
        BooleanQuery.Builder boolBuilder = new BooleanQuery.Builder();
        if (match.getTextSigle() != null) {
            boolBuilder.add(new TermQuery(new Term("textSigle", match.getTextSigle())),
                    BooleanClause.Occur.MUST);
        }

        // <legacy>
        else if (match.getDocID() != null) {
            boolBuilder.add(new TermQuery(new Term("ID", match.getDocID())),
                    BooleanClause.Occur.MUST);
            boolBuilder.add(new TermQuery(new Term("corpusID", match.getCorpusID())),
                    BooleanClause.Occur.MUST);
        }
        // </legacy>

        // Invalid
        else {
            match.addError(730, "Invalid match identifier", idString);
            return match;
        };

        BooleanQuery bool = boolBuilder.build();

        if (DEBUG)
            log.trace("The bool query is {}", bool.toString());


        CompiledAutomaton fst = null;
        ByteBuffer bbTerm = ByteBuffer.allocate(32);

        if (info || spanView) {
            /* Create an automaton for prefixed terms of interest.
             * You can define the necessary foundry, the necessary layer,
             * in case the foundry is given, and if span annotations
             * are of interest.
             */
            StringBuilder regex = new StringBuilder();
            // TODO: Make these static
            Pattern harmlessFoundry = Pattern.compile("^[-a-zA-Z0-9_]+$");
            Pattern harmlessLayer = Pattern.compile("^[-a-zA-Z0-9_:]+$");
            Iterator<String> iter;
            int i = 0;

            if (spanView)
                regex.append("\"<>:\"");
            else if (includeSpans)
                regex.append("((\">\"|\"<\"\">\")\":\")?");

            // There is a foundry given
            if (foundry != null && foundry.size() > 0) {

                // Filter out bad foundries
                for (i = foundry.size() - 1; i >= 0; i--) {
                    if (!harmlessFoundry.matcher(foundry.get(i)).matches()) {
                        match.addError(970, "Invalid foundry requested",
                                foundry.get(i));
                        return match;
                    };
                };

                // Build regex for multiple foundries
                if (foundry.size() > 0) {
                    regex.append("(");
                    iter = foundry.iterator();
                    while (iter.hasNext()) {
                        regex.append(iter.next()).append("|");
                    };
                    regex.replace(regex.length() - 1, regex.length(), ")");
                    regex.append("\"/\"");

                    // There is a filter given
                    if (layer != null && layer.size() > 0) {

                        // Filter out bad layers
                        for (i = layer.size() - 1; i >= 0; i--) {
                            if (!harmlessLayer.matcher(layer.get(i))
                                    .matches()) {
                                throw new QueryException(
                                        "Invalid layer requested: "
                                                + layer.get(i));
                                // layer.remove(i);
                            };
                        };

                        // Build regex for multiple layers
                        if (layer.size() > 0) {
                            regex.append("(");
                            iter = layer.iterator();
                            while (iter.hasNext()) {
                                regex.append(iter.next()).append("|");
                            };
                            regex.replace(regex.length() - 1, regex.length(),
                                    ")");
                            regex.append("\":\"");
                        };
                    };
                };
            }
            else if (includeSpans) {
                // No foundries - but spans
                regex.append("([^-is]|[-is][^:])");
            }
            else {
                // No foundries - no spans
                regex.append("([^-is<>]|[-is>][^:]|<[^:>])");
            };
            regex.append(spanView ? ".+" : "(.){1,}|_[0-9]+");

            if (DEBUG)
                log.trace("The final regexString is {}", regex.toString());

            // Since Lucene 10, RegExp no longer determinizes the
            // automaton: CompiledAutomaton runs it as an NFA and
            // determinizes it lazily, which is cheaper here than
            // determinizing it up front (it is not minimized anymore)
            RegExp regexObj = new RegExp(regex.toString(), RegExp.NONE);
            fst = new CompiledAutomaton(regexObj.toAutomaton());
            if (DEBUG)
                log.trace("The final regexObj is {}", regexObj.toString());
        };

        try {

            Weight weight = QueryDocs.createWeight(bool,
                    this.reader().getContext());

            // Iterate over all atomic indices and find the matching document
            for (LeafReaderContext atomic : this.reader().leaves()) {

                // Retrieve the single document of interest
                int localDocID = firstLiveDoc(weight, atomic);

                if (DEBUG)
                    log.trace("localDocID is {}", localDocID);

                if (localDocID == DocIdSetIterator.NO_MORE_DOCS)
                    continue;

                // We've found the correct document! Hurray!
                if (DEBUG)
                    log.trace("We've found a matching document");

                // Get terms from the document
                Terms docTerms = atomic.reader().termVectors()
                        .get(localDocID, field);

				// The following fields should be lifted for the match
                List<String> fields = (ArrayList<String>) new Krill().getMeta()
                    .getFields().clone();

				// Lift all fields
				if (fields.contains("@all"))
					fields = null;

                HashSet<String> fieldsSet = new HashSet<String>(fields);

				// Lift primary field
                fieldsSet.add(field);
                
                // Load the necessary fields of the document
                StoredFields storedFields = atomic.reader().storedFields();
                Document doc = (fields != null)
                    ? storedFields.document(localDocID, fieldsSet)
                    : storedFields.document(localDocID);

                // Put some more information to the match
                PositionsToOffset pto = new PositionsToOffset(atomic, field);
                match.setPositionsToOffset(pto);
                match.setLocalDocID(localDocID);
                match.populateDocument(doc, field, (List<String>) fields);

                if (spanView && docTerms != null) {
                    collectSpanView(match, docTerms.intersect(fst, null));
                }
                if (DEBUG)
                    log.trace("The document has the id '{}' or the sigle '{}'",
                            match.getDocID(), match.getTextSigle());

                // Todo:
                SearchContext context = match.getContext();

                // Override the normal match marking
                // to have an inner match
                match.overrideMatchPosition(match.getStartPos(),
                        match.getEndPos() - 1);


                // Search for minimal surrounding sentences
                if (extendToMax) {
                    String element = "base/s:s";
                    match.expandContextToMax(element);

                    if (DEBUG)
                        log.trace("Extend to max element '{}'", element);
                }
                else if (extendToSentence) {
                    String element = "base/s:s";
                    match.expandContextToSpan(element);

                    if (DEBUG)
                        log.trace("Extend to sentence element '{}'", element);
                }
                else {
                    if (DEBUG)
                        log.trace("Don't expand context");
                };

                context.left.setToken(true).setLength(0);
                context.right.setToken(true).setLength(0);

                if (!info)
                    break;

                // Limit the terms to all the terms of interest
                TermsEnum termsEnum = docTerms.intersect(fst, null);

                PostingsEnum docs = null;

                // List of terms to populate
                SpanInfo termList = new SpanInfo(pto, localDocID);

                // Iterate over all terms in the document
                while (termsEnum.next() != null) {

                    // Get the positions and payloads of the term in the document
                    // The bitvector may look different (don't know why)
                    // and so the local ID may differ.
                    // That's why the requesting bitset is null.
                    docs = termsEnum.postings(docs, PostingsEnum.PAYLOADS);

                    // Init document iterator
                    docs.nextDoc();

                    // Should never happen ... but hell!
                    if (docs.docID() == DocIdSetIterator.NO_MORE_DOCS)
                        continue;

                    // String representation of the term
                    String termString = termsEnum.term().utf8ToString();

                    // Iterate over all occurrences
                    for (int i = 0; i < docs.freq(); i++) {

                        // Init positions and get the current
                        int pos = docs.nextPosition();

                        // Check, if the position of the term is in the area of interest
                        if (pos >= match.getStartPos()
                                && pos < match.getEndPos()) {

                            if (DEBUG)
                                log.trace(">> {}: freq:{}, pos:{}, payload:{}",
										  termString,
										  docs.freq(),
										  pos,
										  docs.getPayload());

                            BytesRef payload = docs.getPayload();

                            // Copy the payload
                            bbTerm.clear();

                            if (payload != null && payload.length <= bbTerm.capacity()) {
                                bbTerm.put(payload.bytes, payload.offset,
                                        payload.length);
                            };
                            TermInfo ti = new TermInfo(termString, pos, bbTerm)
                                    .analyze();
                            if (ti.getEndPos() < match.getEndPos()) {
                                if (DEBUG)
                                    log.trace("Add {}", ti.toString());
                                termList.add(ti);
                            };
                        };
                    };
                };

                // Add annotations based on the retrieved infos
                for (TermInfo t : termList.getTerms()) {
                    if (DEBUG)
                        log.trace(
							"Add term {}/{}:{} with char:{}(pos:{})-char:{}(pos:{})",
							t.getFoundry(), t.getLayer(), t.getValue(),
							t.getStartChar(), t.getStartPos(),
							t.getEndChar(), t.getEndPos());


					// Ignore empty types for the moment
                    if (t.getType().equals("term") || t.getType().equals("span")) {
                        match.addAnnotation(t.getStartPos(), t.getEndPos(),
                                t.getAnnotation());
					}

					// TODO:
					// else if (t.getType().equals("empty")) {
					// }

					// Use relSrc for annotation views
					else if (t.getType().equals("relSrc")) {
						// This only respects relSrc!
						// May require more information for bidirectional relations
                        match.addRelation(
							t.getStartPos(),
							t.getEndPos(),
							t.getTargetStartPos(),
							t.getTargetEndPos(),
							t.getAnnotation()
							);
					};
                };

                break;
            };
        }
        catch (IOException e) {
            match.addError(600, "Unable to read index",
                    e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());
        };

        return match;
    };

    private void collectSpanView (Match match, TermsEnum terms) throws IOException {
        int[] context = match.spanViewContext();
        Set<String> layers = new TreeSet<>();
        List<TermInfo> spans = new ArrayList<>();
        PostingsEnum docs = null;
        ByteBuffer payload = ByteBuffer.allocate(32);

        while (terms.next() != null) {
            String term = terms.term().utf8ToString();
            int separator = term.indexOf(':', 3);
            if (separator == -1)
                continue;

            String layer = term.substring(3, separator);
            layers.add(layer.contains("/") ? layer : "base/" + layer);
            docs = terms.postings(docs, PostingsEnum.PAYLOADS);
            if (docs == null || docs.nextDoc() == DocIdSetIterator.NO_MORE_DOCS)
                continue;

            for (int i = 0; i < docs.freq(); i++) {
                int position = docs.nextPosition();
                if (position >= context[1])
                    break;
                BytesRef value = docs.getPayload();
                if (value == null || value.length < 13 || value.length > payload.capacity())
                    continue;

                payload.clear();
                payload.put(value.bytes, value.offset, value.length);
                TermInfo span = new TermInfo(term, position, payload).analyze();
                if (span.getEndPos() >= context[0] && span.getType().equals("span"))
                    spans.add(span);
            }
        }
        match.setSpanView(context, layers, spans);
    }


    /**
     * Search in the index.
     */
    public Result search (SpanQuery query) {
        final Krill krill = new Krill(query);
        krill.getMeta().setSnippets(true);
        return this.search(krill);
    };


    public Result search (SpanQuery query, short count) {
        final Krill krill = new Krill(query);
        krill.getMeta().setCount(count);
        krill.getMeta().setSnippets(true);
        return this.search(krill);
    };


    @Deprecated
    public Result search (SpanQuery query, int startIndex, short count,
            boolean leftTokenContext, short leftContext,
            boolean rightTokenContext, short rightContext) {

        Krill ks = new Krill(query);
        KrillMeta meta = ks.getMeta();
        meta.setStartIndex(startIndex).setCount(count);
        meta.setContext(new SearchContext(leftTokenContext, leftContext,
                rightTokenContext, rightContext));
        meta.setSnippets(true);
        return this.search(ks);
    };


    /**
     * Search the endpoint.
     */
    public Result search (Krill ks) {
        if (DEBUG)
            log.trace("Start search");

        final KrillCollection collection = ks.getCollection();
        collection.setIndex(this);

        // Get the spanquery from the Krill object
        SpanQuery query = ks.getSpanQuery();

        // Get the field of textual data and annotations ("tokens")
        final String field = query.getField();

        final KrillMeta meta = ks.getMeta();

        // Todo: Make kr subclassing ks - so ks has a method for a new Result!
        // Or allow passing of Krill object
        final Result kr = new Result(query.toString(), meta.getStartIndex(),
                meta.getCount(), meta.getContext());

        // Copy notification info
        kr.moveNotificationsFrom(ks);

        // Users of search applications can not resolve it, the log
        // explains it to the administrators
        if (this.incompatible != null && this.reader() == null) {
            kr.addError(600, "Unable to read index",
                    "The index cannot be read by this version of the"
                            + " search engine. Please contact the"
                            + " administrators of this service.");
            return kr;
        };

        // Set version info to result
        if (this.getVersion() != null)
            kr.setVersion(this.getVersion());

        // The following fields should be lifted for matches
        List<String> fields = (ArrayList<String>) meta.getFields().clone();
        HashSet<String> fieldsSet = new HashSet<String>(fields);
        boolean snippets = meta.hasSnippets() || meta.hasTokens();

        // Lift all fields
        if (fields.contains("@all")) {
            fields = null;
        }
        else  {
            // Lift primary field
            fieldsSet.add(field);
        };
        
        // Some initializations ...
        long i = 0; // matchcount
        long j = 0; // matchdoccount
        int startIndex = kr.getStartIndex();
        int count = kr.getItemsPerPage();
        int hits = kr.getItemsPerPage() + startIndex;
        int limit = meta.getLimit();
        int itemsPerResourceCounter = 0;
        boolean cutoff = meta.doCutOff();
        short itemsPerResource = meta.getItemsPerResource();

        // Check if there is work to do at all
        // TODO: Deprecated
        if (limit > 0) {
            if (hits > limit)
                hits = limit;

            // Nah - nothing to do! Let's go shopping!
            if (limit < startIndex)
                return kr;
        };

        if (cutoff && count == 0) {
            kr.setTotalResults(-1);
            kr.setTotalResources(-1);
            return kr;
        };

        // Collect matches from atomic readers
        final ArrayList<Match> atomicMatches = new ArrayList<Match>(
                kr.getItemsPerPage());

        // Start time out thread
        final TimeOutThread tthread = new TimeOutThread();
        tthread.start();
        final long timeout = meta.getTimeOut();
        boolean stopSearching = false;
       
        // See: http://www.ibm.com/developerworks/java/library/j-benchmark1/index.html
        long t1 = System.nanoTime();

        int fromCache = 0;

        // Set by parallel counters on timeout or memory limit
        final AtomicBoolean exceeded = new AtomicBoolean();

        try {
            // Rewrite query (for regex and wildcard queries)
            // Revise!
            // Based on core/src/java/org/apache/lucene/search/IndexSearcher.java
            // and highlighter/src/java/org/apache/lucene/search/
			//   postingshighlight/PostingsHighlighter.java
            IndexSearcher searcher = new IndexSearcher(this.reader());
            for (Query rewrittenQuery = query.rewrite(searcher);
				 !rewrittenQuery.equals(query);
				 rewrittenQuery = query.rewrite(searcher)) {
                query = (SpanQuery) rewrittenQuery;
            };

			if (DEBUG)
				log.trace("Rewritten query is {}", query.toString());

            int qHash = query.toString().hashCode();
            int collHash = 0;
            Query collq = collection.toQuery();
            if (collq != null) {
                collHash = collq.toString().hashCode();
            };

            PrelimCacheKey prelim = new PrelimCacheKey(qHash, collHash, itemsPerResource);

            final SpanWeights spanWeights = new SpanWeights(searcher);

            final List<LeafReaderContext> leaves = this.reader().leaves();
            for (int leaf = 0; leaf < leaves.size(); leaf++) {
                final LeafReaderContext atomic = leaves.get(leaf);

                int oldLocalDocID = -1;

                // A document is never split across segments, so the
                // matches of a document are counted per segment
                itemsPerResourceCounter = 0;

                if (stopSearching)
                    break;

                SearchCacheKey finalCacheKey = new SearchCacheKey(prelim, ReaderKeys.of(atomic.reader()));
                SearchCacheValue foundCache = searchCache.getIfPresent(finalCacheKey);
                
                if (foundCache != null) {
                    if (DEBUG) {
                        log.trace(
                            "Found cache for Query: {}, Collection: {}, itemsPerRessource: {}, Reader: {}",
                            qHash, collHash, itemsPerResource, ReaderKeys.of(atomic.reader())
                            );
                    };

                    if (startIndex > (i + foundCache.matchCount)) {
                        fromCache += foundCache.matchCount;
                        i += foundCache.matchCount;
                        j += foundCache.matchDocCount;
                        continue;
                    };
                } else if (DEBUG) {
                    log.trace(
                        "Found no cache for Query: {}, Collection: {}, itemsPerRessource: {}, Reader: {}",
                        qHash, collHash, itemsPerResource, ReaderKeys.of(atomic.reader())
                        );
                } 

                /*
                 * Todo: There may be a way to know early if the bitset is emty
                 * by using LongBitSet - but this may not be as fast as I think.
                 */
                final FixedBitSet bitset = collection.bits(atomic);

				if (bitset.nextSetBit(0) == DocIdSetIterator.NO_MORE_DOCS) {
                    if (foundCache == null)
                        searchCache.put(
                            finalCacheKey,
                            new SearchCacheValue(0, 0)
                            );
                    
                    if (DEBUG) {
                        log.trace(
                            "Store cache (1) for Query: {}, Collection: {}, itemsPerRessource: {}, Reader: {}, store:0/0",
                            qHash,
                            collHash,
                            itemsPerResource,
                            ReaderKeys.of(atomic.reader())
                            );
                    };
					continue;
                };

                final PositionsToOffset pto = snippets ? new PositionsToOffset(atomic, field) : null;
				
                // Spans spans = NearSpansOrdered();
                final KrillSpans spans = spanWeights.getSpans(query,
                        atomic, (Bits) bitset);

                final StoredFields storedFields = atomic.reader()
                        .storedFields();
                int localDocID, docID;

                long li = i;
                long lj = j;
                
                // TODO: Get document information from Cache! Fieldcache?
                for (; i < hits; i++) {

                    if (DEBUG)
                        log.trace("Match Nr {}/{}", i, count);
                   
                    // There are no more spans to find
                    if (!spans.nextMatch()) {
                        if (foundCache == null)
                            foundCache = new SearchCacheValue(i - li, j - lj);
                            searchCache.put(
                                finalCacheKey,
                                foundCache
                                );

                        if (DEBUG) {
                            log.trace(
                                "Store cache (2) for Query: {}, Collection: {}, itemsPerRessource: {}, Reader: {}, store:{}/{}",
                                qHash,
                                collHash,
                                itemsPerResource,
                                ReaderKeys.of(atomic.reader()),
                                i - li,
                                j - lj
                                );
                        };
                        break;
                    };
                    
                    // Increment resource counter
                    itemsPerResourceCounter++;
                    
                    // Timeout!
                    if (tthread.getTime() > timeout) {
                        kr.setTimeExceeded(true);
                        stopSearching=true;
                        break;
                    };

                    // Memory limit!
                    if (isMemoryExceeded(KrillProperties.maxMemoryMB)) {
                        kr.setMemoryExceeded(true);
                        stopSearching = true;
                        break;
                    };

                    localDocID = spans.docID();

                    // IDS are identical
                    if (localDocID == oldLocalDocID
                        || oldLocalDocID == -1) {

                        // Count hits per resource
                        if (itemsPerResource > 0) {
                            
                            // End of resourcecounter is reached
                            if (itemsPerResourceCounter > itemsPerResource) {

                                // Skip to next resource
                                if (spans.advanceToMatch(localDocID + 1) != true) {
                                    break;
                                }

                                itemsPerResourceCounter = 1;
                                localDocID = spans.docID();
                            };
                        }
                    }

                    // localDoc is new
                    else
                        itemsPerResourceCounter = 1;


                    if (itemsPerResourceCounter == 1)
                        j++;

                    oldLocalDocID = localDocID;
                    
                    
                    // The next matches are not yet part of the result
                    if (startIndex > i)
                        continue;

                    docID = atomic.docBase + localDocID;

                    // Do not load all of this, in case the doc is the same!
                    final Document doc = (fields != null)
                            ? storedFields.document(localDocID, fieldsSet)
                            : storedFields.document(localDocID);
                    
                    int maxMatchSize = ks.getMaxTokenMatchSize();
                    if (maxMatchSize <= 0
                            || maxMatchSize > KrillProperties.maxTokenMatchSize) {
                        maxMatchSize = KrillProperties.maxTokenMatchSize;
                    };
                    
                    // Create new Match
                    final Match match = new Match(maxMatchSize, pto, localDocID,
                            spans.startPosition(), spans.endPosition());
                    
                    // Add snippet if existing
                    if (snippets) {
                        match.setContext(kr.getContext());
                        match.retrieveMarkers("~:base/s:pb");
                        match.retrieveMarkers("~:base/s:marker");

                        if (DEBUG)
                            log.trace("Retrieve pagebreaks from index");

                        if (spans.isPayloadAvailable())
                            match.addPayload((List<byte[]>) spans.getPayload());
                        
                        if (meta.hasSnippets()) {
                            match.hasSnippet = true;
                        };
                        
                        if (meta.hasTokens()) {
                            match.hasTokens = true;
                        };
                    };

                    // Add match to Result
                    kr.add(match);
                    
                    match.internalDocID = docID;
                    
                    // Lift certain fields
                    if (fields != null) {
                        match.populateDocument(doc, snippets ? field : null, fields);
                    }
                    // Lift all fields
                    else {
                        match.populateDocument(doc, snippets ? field : null);
                    };


                    if (DEBUG) {
                        if (match.getDocID() != null)
                            log.trace(
                                    "With DocID: I've got 1 match of {} in {}",
                                    count, match.getDocID());
                        else
                            log.trace("With UID: I've got 1 match of {} in {}",
                                    count, match.getUID());
                    };

                    atomicMatches.add(match);
                };

                // The page is full: count the matches of the remaining
                // leaves in parallel, while this thread counts the
                // rest of this leaf
                LeafSum rest = null;
                if (!cutoff && !stopSearching && i >= hits && limit <= 0
                        && KrillProperties.searchThreads > 1
                        && leaf + 1 < leaves.size()) {
                    rest = LeafSum.start(leaves, leaf + 1, 2,
                            matchCounters(query, searcher, collection,
                                    prelim, itemsPerResource, tthread,
                                    timeout, exceeded),
                            exceeded);
                };

                // Can be disabled TEMPORARILY
                while (!cutoff && !stopSearching && spans.nextMatch()) {

                    // TODO: Deprecated
                    if (limit > 0 && i >= limit)
                        break;

                    // Timeout!
                    if (tthread.getTime() > timeout) {
                        kr.setTimeExceeded(true);
                        stopSearching=true;
                        break;
                    };

                    // Memory limit!
                    if (isMemoryExceeded(KrillProperties.maxMemoryMB)) {
                        kr.setMemoryExceeded(true);
                        stopSearching = true;
                        break;
                    };

                    // Increment resource counter
                    itemsPerResourceCounter++;
                    
                    localDocID = spans.docID();

                    if (localDocID == DocIdSetIterator.NO_MORE_DOCS)
                        break;

                    // IDS are identical
                    if (localDocID == oldLocalDocID
                        || oldLocalDocID == -1) {
                                
                        if (localDocID == -1)
                            break;
                        
                        // Count hits per resource
                        if (itemsPerResource > 0) {

                            // End of resourcecounter is reached
                            if (itemsPerResourceCounter > itemsPerResource) {
                                if (spans.advanceToMatch(localDocID + 1) != true) {
                                    break;
                                };
                                itemsPerResourceCounter = 1;
                                localDocID = spans.docID();
                            };
                        }
                    }
                    // Reset counter
                    else
                        itemsPerResourceCounter = 1;

                    if (itemsPerResourceCounter == 1)
                        j++;
                    
                    oldLocalDocID = localDocID;
                    i++;
                };

                if (!stopSearching && !cutoff) {
                    if (foundCache == null) {
                        searchCache.put(
                            finalCacheKey,
                            new SearchCacheValue(i - li, j -lj)
                            );
                    
                        if (DEBUG) {
                            log.trace(
                                "Store cache (3) for Query: {}, Collection: {}, itemsPerRessource: {}, Reader: {}, store:{}/{}",
                                qHash,
                                collHash,
                                itemsPerResource,
                                ReaderKeys.of(atomic.reader()),
                                i - li,
                                j - lj
                                );
                        };
                    };
                };
                
                atomicMatches.clear();

                if (rest != null) {
                    if (stopSearching)
                        exceeded.set(true);
                    long[] counted = rest.join();
                    i += counted[0];
                    j += counted[1];
                    if (exceeded.get() && !stopSearching) {
                        if (tthread.getTime() > timeout)
                            kr.setTimeExceeded(true);
                        else
                            kr.setMemoryExceeded(true);
                    };
                    break;
                };
            };

            if (itemsPerResource > 0)
                kr.setItemsPerResource(itemsPerResource);

            kr.setTotalResults(cutoff ? (long) -1 : i);
            kr.setTotalResources(cutoff ? (long) -1 : j);
        }

        catch (IOException e) {
            kr.addError(600, "Unable to read index", e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());
		}

		catch (QueryException e) {
            kr.addError(e.getErrorCode(),e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());          
        }
        catch (IllegalArgumentException e) {
            // 104 ILLEGAL_ARGUMENT, see Kustvakt core
            // de.ids_mannheim.korap.exceptions.StatusCodes.ILLEGAL_ARGUMENT
            kr.addError(104,e.getLocalizedMessage());
            log.warn(e.getMessage());
        }
        catch (Exception e) {
            // 100 GENERAL ERROR, see Kustvakt core StatusCodes
            kr.addError(100,e.getMessage());
            log.error(e.getMessage());
            e.printStackTrace();
        }

        if (fromCache > 0)
            kr.addMessage(0, "Some results were cached", String.valueOf(fromCache));

        // Stop parallel counters left after an error
        exceeded.set(true);

        // Stop timer thread
        tthread.stopTimer();

        // Calculate time
        kr.setBenchmark(t1, System.nanoTime());

        return kr;
    };


    /**
     * Counters of the matches and matching documents of a query in a
     * leaf, counted the way {@link #search} counts them after the
     * page is full. Counts of complete leaves are cached. On timeout
     * or memory limit, <tt>exceeded</tt> is set and the partial
     * count is returned.
     */
    private Supplier<LeafSum.Counter> matchCounters (final SpanQuery query,
            final IndexSearcher searcher, final KrillCollection collection,
            final PrelimCacheKey prelim, final short itemsPerResource,
            final TimeOutThread tthread, final long timeout,
            final AtomicBoolean exceeded) {
        return () -> {
            // SpanWeights are not thread-safe: one per worker
            final SpanWeights weights = new SpanWeights(searcher);
            return atomic -> {
                SearchCacheKey key = new SearchCacheKey(prelim,
                        ReaderKeys.of(atomic.reader()));
                SearchCacheValue cached = searchCache.getIfPresent(key);
                if (cached != null)
                    return new long[] { cached.matchCount,
                            cached.matchDocCount };

                long matches = 0, docs = 0;
                final FixedBitSet bitset = collection.bits(atomic);
                if (bitset.nextSetBit(0) != DocIdSetIterator.NO_MORE_DOCS) {
                    final KrillSpans spans = weights.getSpans(query, atomic,
                            (Bits) bitset);
                    int oldLocalDocID = -1, counter = 0;
                    while (spans.nextMatch()) {
                        if (exceeded.get() || tthread.getTime() > timeout
                                || isMemoryExceeded(
                                        KrillProperties.maxMemoryMB)) {
                            exceeded.set(true);
                            return new long[] { matches, docs };
                        };
                        counter++;
                        int localDocID = spans.docID();
                        if (localDocID == DocIdSetIterator.NO_MORE_DOCS)
                            break;
                        if (localDocID == oldLocalDocID
                                || oldLocalDocID == -1) {
                            if (localDocID == -1)
                                break;
                            if (itemsPerResource > 0
                                    && counter > itemsPerResource) {
                                if (!spans.advanceToMatch(localDocID + 1))
                                    break;
                                counter = 1;
                                localDocID = spans.docID();
                            };
                        }
                        else
                            counter = 1;
                        if (counter == 1)
                            docs++;
                        oldLocalDocID = localDocID;
                        matches++;
                    };
                };
                searchCache.put(key, new SearchCacheValue(matches, docs));
                return new long[] { matches, docs };
            };
        };
    };

    public MetaFields getFields (String textSigle) {

        List hs = new ArrayList<String>();
        hs.add("@all");
        return this.getFields(textSigle, hs);
    };


	// Return field values
    public MetaFields getFields (String textSigle, List<String> fields) {

		// Create TermQuery for document
		TermQuery textSigleQuery = new TermQuery(new Term("textSigle", textSigle));


		if (fields.contains("@all"))
			fields = null;

		MetaFields metaFields = new MetaFields(textSigle);

        try {

            Weight weight = QueryDocs.createWeight(textSigleQuery,
                    this.reader().getContext());

            // Iterate over all atomic indices and find the matching document
            for (LeafReaderContext atomic : this.reader().leaves()) {

				// Retrieve the single document of interest
                int localDocID = firstLiveDoc(weight, atomic);

                if (localDocID == DocIdSetIterator.NO_MORE_DOCS)
                    continue;

                Document doc = atomic.reader().storedFields()
                        .document(localDocID);
                if (fields == null)
                    metaFields.populateFields(doc);
                else
                    metaFields.populateFields(doc, fields);

				return metaFields;
			};
		}
		catch  (IOException e) {
            metaFields.addError(600, "Unable to read index", e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());
        };

        metaFields.addError(630, "Document not found");

		return metaFields;
    };


    public void getValues (String field) {
            
    };


	/**
     * Return a fingerprint of the current state of the index.
     * Contains information about the number of segments, docs per segment
     * and deletions per segment.
     */
    public String getFingerprint () {

        // indexRevision is cached
        if (this.indexRevision != null) {
            return this.indexRevision;
        };

        // Reader is empty
        if (this.reader() == null) {
            return "null";
        }
        
        String hash = ReaderKeys.of(this.reader());
        this.indexRevision = Fingerprinter.create(hash);

        return this.indexRevision;
    };
    

    // Collect matches
    public MatchCollector collect (Krill ks, MatchCollector mc) {
        if (DEBUG)
            log.trace("Start collecting");

        KrillCollection collection = ks.getCollection();
        collection.setIndex(this);


        // Get span query
        SpanQuery query = ks.getSpanQuery();

        // Get the field of textual data and annotations
        String field = query.getField();

        // TODO: Get document information from Cache!
        // See: http://www.ibm.com/developerworks/java/library/j-benchmark1/index.html
        long t1 = System.nanoTime();

        // Only load UIDs
        HashSet<String> fields = new HashSet<>(1);
        fields.add("UID");

        // List<Match> atomicMatches = new ArrayList<Match>(10);
        try {

            // Rewrite query (for regex and wildcard queries)
            IndexSearcher searcher = new IndexSearcher(this.reader());
            for (Query rewrittenQuery = query.rewrite(
                    searcher); rewrittenQuery != (Query) query; rewrittenQuery = query
                            .rewrite(searcher)) {
                query = (SpanQuery) rewrittenQuery;
            };

            int matchcount = 0;
            String uniqueDocIDString;;
            int uniqueDocID = -1;

            final SpanWeights spanWeights = new SpanWeights(searcher);

            // start thread:
            for (LeafReaderContext atomic : this.reader().leaves()) {

                int previousDocID = -1;
                int oldLocalDocID = -1;

                // Use LongBitSet;
                Bits bitset = collection.bits(atomic);

                // PositionsToOffset pto = new PositionsToOffset(atomic, field);

                KrillSpans spans = spanWeights.getSpans(query, atomic,
                        (Bits) bitset);

                StoredFields storedFields = atomic.reader().storedFields();

                while (spans.nextMatch()) {
                    int localDocID = spans.docID();

                    // New match
                    // MatchIdentifier possibly needs more
                    /*
                      Match match = new Match();
                      match.setStartPos(spans.startPosition());
                      match.setEndPos(spans.endPosition());
                      
                      // Add payload information to match
                      if (spans.isPayloadAvailable())
                      match.addPayload(spans.getPayload());
                    */

                    if (previousDocID != localDocID) {
                        if (matchcount > 0) {
                            mc.add(uniqueDocID, matchcount);
                            matchcount = 0;
                        };

                        // Read document id from index
                        uniqueDocIDString = storedFields.document(localDocID, fields)
                                .get("UID");

                        if (uniqueDocIDString != null)
                            uniqueDocID = Integer.parseInt(uniqueDocIDString);

                        previousDocID = localDocID;
                    }
                    else {
                        matchcount++;
                    };
                };

                // Add count to collector
                if (matchcount > 0) {
                    mc.add(uniqueDocID, matchcount);
                    matchcount = 0;
                };
            };
            // end thread

            // Benchmark the collector
            mc.setBenchmark(t1, System.nanoTime());
        }
        catch (IOException e) {
            mc.addError(600, "Unable to read index", e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());
		}
		catch (QueryException e) {
            mc.addError(e.getErrorCode(),e.getLocalizedMessage());
            log.warn(e.getLocalizedMessage());			
		};

        mc.close();
        return mc;
    };
    
    public boolean isReaderOpen () {
        return readerOpen;
    }


    @Override
    public Set<String> getAllLeafFingerprints () {
        List<LeafReaderContext> leaves = this.reader().leaves();
        Set<String> fingerprints = new HashSet<>(leaves.size() * 2);
        for (LeafReaderContext context : leaves) {
            String fp = Fingerprinter.create(
                    ReaderKeys.of(context.reader()));
            fingerprints.add(fp);
        }
        return fingerprints;
    }


    // Return a vector representation of all
    // different values for a certain field.
    // This is a simplified "group" API and should in the future be
    // succeeded by group.
    public List<String> getFieldVector (String field, KrillCollection collection) {
        collection.setIndex(this);
       
        List fieldValues = new ArrayList<String>();
        String fieldValue;

        // Do not return fieldValues for token fields
        if (field.equals("tokens") || field.equals("base")) {
            return fieldValues;
        };

        
        try {
            final Query query = collection.toQuery();

            // Get from filtered index
            if (query != null) {

                final Weight weight = QueryDocs.createWeight(query,
                        this.reader().getContext());

                // Iterate over all atomic readers and collect occurrences
                for (LeafReaderContext atomic : this.reader().leaves()) {

                    StoredFields storedFields = atomic.reader().storedFields();

                    DocIdSetIterator docs = QueryDocs.iterator(weight, atomic);

                    if (docs == null)
                        continue;
                
                    while (docs.nextDoc() != DocIdSetIterator.NO_MORE_DOCS) {
                        fieldValue = storedFields.document(docs.docID()).get(field);
                        if (fieldValue != null && fieldValue != "")
                            fieldValues.add(fieldValue);
                    };
                    
                }
            } else { // Get from unfiltered index

                // Iterate over all atomic readers and collect occurrences
                for (LeafReaderContext atomic : this.reader().leaves()) {

                    LeafReader lreader = atomic.reader();
                    StoredFields storedFields = lreader.storedFields();
                    Bits live = lreader.getLiveDocs();

                    for (int i=0; i<lreader.maxDoc(); i++) {
                        if (live != null && !live.get(i))
                            continue;
                        
                        Document doc = storedFields.document(i);
                        fieldValue = doc.get(field);
                        if (fieldValue != null && fieldValue != "")
                            fieldValues.add(fieldValue);
                    };
                };
            };
        }

        // Something went wrong
        catch (IOException e) {
            log.warn(e.getLocalizedMessage());
		}

        // E.g. reference corpus not found
        catch (QueryException e) {
            log.warn(e.getLocalizedMessage());
        };

        return fieldValues;
    };
};
