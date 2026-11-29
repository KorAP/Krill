package de.ids_mannheim.korap.index;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Paths;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import de.ids_mannheim.korap.KrillCollection;
import de.ids_mannheim.korap.KrillIndex;

/**
 * Documents with tokenSource in their data (e.g. FOLK) and documents
 * with tokenSource as a koral:field of type:string (most corpora) can
 * be in the same index: since Lucene 9, a field must be indexed the
 * same way in all documents of an index.
 */
@RunWith(JUnit4.class)
public class TestTokenSourceField {

    @Test
    public void tokenSourceInDataAndInFields () throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String json = new String(Files.readAllBytes(Paths.get(getClass()
                .getResource("/others/KYC-MAI-001888-censored.json").toURI())));

        // tokenSource as a koral:field of type:string
        ObjectNode inFields = (ObjectNode) mapper.readTree(json);
        String tokenSource = inFields.with("data").remove("tokenSource")
                .asText();
        ObjectNode field = ((ArrayNode) inFields.get("fields")).addObject();
        field.put("@type", "koral:field");
        field.put("type", "type:string");
        field.put("key", "tokenSource");
        field.put("value", tokenSource);

        // tokenSource as a koral:field of type:store
        ObjectNode stored = inFields.deepCopy();
        for (com.fasterxml.jackson.databind.JsonNode f : stored.get("fields"))
            if (f.get("key").asText().equals("tokenSource"))
                ((ObjectNode) f).put("type", "type:store");

        KrillIndex ki = new KrillIndex();
        ki.addDoc(mapper.writeValueAsString(inFields));
        ki.addDoc(json);
        ki.addDoc(mapper.writeValueAsString(stored));
        ki.commit();
        assertEquals(3, new KrillCollection(ki).numberOf("documents"));

        // Still stored
        String textSigle = null;
        for (com.fasterxml.jackson.databind.JsonNode f : inFields.get("fields"))
            if (f.get("key").asText().equals("textSigle"))
                textSigle = f.get("value").asText();
        assertTrue(ki.getFields(textSigle).toJsonString()
                .contains("\"" + tokenSource + "\""));
    };
};
