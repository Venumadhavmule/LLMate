package com.llmate.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.store.GuardedStore;
import com.llmate.store.InMemorySharedStore;
import com.llmate.store.SharedStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Remembers which {@code openai-passthrough} deployment created an OpenAI object (file, batch, vector store...), so that
 * later calls naming its id ({@code GET /v1/files/file-1}) go to the same deployment. Key
 * {@code openai:wire-id:{id}} in the {@link SharedStore}, 30 days like {@link ResponseStore}.
 */
@Component
public class WireIdAffinity {

    static final Duration TTL = Duration.ofDays(30);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ID = Pattern.compile(
            "^(file-|batch_|resp_|vs_|vsf_|vsfb_|conv_|ftjob-|ftckpt_|upload_|cntr_|cfile_)[A-Za-z0-9_-]+$");

    private final SharedStore store;

    @Autowired
    public WireIdAffinity(ObjectProvider<GuardedStore> store) {
        this(store.getIfAvailable() != null ? (SharedStore) store.getIfAvailable() : new InMemorySharedStore());
    }

    public WireIdAffinity(SharedStore store) {
        this.store = store;
    }

    public WireIdAffinity() {
        this(new InMemorySharedStore());
    }

    /** The deployment that created the first id found in the path segments, if known. */
    public Optional<String> lookup(String path) {
        for (String seg : path.split("/")) {
            Matcher m = ID.matcher(seg);
            if (m.matches()) {
                Optional<String> d = store.get("openai:wire-id:" + seg);
                if (d.isPresent()) {
                    return d;
                }
            }
        }
        return Optional.empty();
    }

    /** Records the id of a JSON answer (top-level {@code id}) for the deployment that served it. */
    public void record(byte[] body, String deploymentId) {
        if (body == null || body.length == 0 || deploymentId == null) {
            return;
        }
        try {
            Object id = MAPPER.readValue(body, Map.class).get("id");
            if (id instanceof String s && ID.matcher(s).matches()) {
                store.set("openai:wire-id:" + s, deploymentId, TTL);
            }
        } catch (java.io.IOException ignored) {
            // not a JSON object (file content, text): nothing to remember
        }
    }
}
