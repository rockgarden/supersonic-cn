package com.tencent.supersonic.common.trace;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified lightweight node in the QA pipeline debug trace tree.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TraceNode implements Serializable {

    private static final long serialVersionUID = 1L;

    public enum TraceStatus {
        SUCCESS,
        FAILED,
        SKIPPED,
        FALLBACK,
        INTERCEPTED
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TraceArtifact implements Serializable {
        private static final long serialVersionUID = 1L;
        private String title;
        /** Standard schema-driven renderer types: sql | sql_diff | llm_io | kv | json | text */
        private String type;
        private Object data;
    }

    private String id;
    private String stage;
    private String name;
    /** SPI | LLM | RULE | SQL | CACHE | SUB_QUESTION | PROCESSOR | PHASE */
    private String kind;
    private TraceStatus status;
    private long startTime;
    private long costMs;
    private String summary;
    private Map<String, Object> attrs;
    private List<TraceArtifact> artifacts;
    private String error;
    private List<TraceNode> children;

    public synchronized void addChild(TraceNode child) {
        if (child == null) {
            return;
        }
        if (children == null) {
            children = Collections.synchronizedList(new ArrayList<>());
        }
        children.add(child);
    }

    public synchronized void putAttr(String key, Object value) {
        if (key == null || value == null) {
            return;
        }
        if (attrs == null) {
            attrs = Collections.synchronizedMap(new LinkedHashMap<>());
        }
        attrs.put(key, value);
    }

    public synchronized void addArtifact(TraceArtifact artifact) {
        if (artifact == null) {
            return;
        }
        if (artifacts == null) {
            artifacts = Collections.synchronizedList(new ArrayList<>());
        }
        artifacts.add(artifact);
    }
}
