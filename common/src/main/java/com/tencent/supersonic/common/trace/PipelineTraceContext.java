package com.tencent.supersonic.common.trace;

import com.alibaba.ttl.TransmittableThreadLocal;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Thread-safe, TransmittableThreadLocal-backed collector for pipeline debug traces.
 * When disabled, no session is created so runtime overhead is a single ThreadLocal null check.
 */
public final class PipelineTraceContext {

    public static final int DEFAULT_MAX_FIELD_CHARS = 32_768;
    private static final String PROP_MAX_FIELD_CHARS = "s2.debug.trace.max-field-chars";
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "apikey", "api_key", "secretkey", "secret_key",
            "password", "passwd", "authorization", "accesstoken", "access_token");
    private static final Pattern BEARER_PATTERN =
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._\\-]{8,}");
    private static final Pattern SK_KEY_PATTERN =
            Pattern.compile("\\bsk-[A-Za-z0-9_\\-]{12,}\\b");

    private static final TransmittableThreadLocal<ThreadState> HOLDER =
            new TransmittableThreadLocal<>();

    private PipelineTraceContext() {
    }

    public static SessionScope open(String phase, String name, boolean enabled) {
        return open(phase, name, enabled, System.currentTimeMillis());
    }

    public static SessionScope open(String phase, String name, boolean enabled, long startTime) {
        ThreadState previous = HOLDER.get();
        if (!enabled) {
            return new SessionScope(null, previous, false);
        }
        Session session = new Session(phase, name, resolveMaxFieldChars(), startTime);
        Deque<TraceNode> stack = new ArrayDeque<>();
        stack.push(session.root);
        HOLDER.set(new ThreadState(session, stack));
        return new SessionScope(session, previous, true);
    }

    public static boolean isActive() {
        return HOLDER.get() != null;
    }

    public static TraceNode currentNode() {
        ThreadState state = HOLDER.get();
        return state == null ? null : state.stack.peek();
    }

    public static TraceNode startSpan(String stage, String name, String kind) {
        ThreadState state = HOLDER.get();
        if (state == null) {
            return null;
        }
        TraceNode node = TraceNode.builder()
                .id("n" + state.session.seq.incrementAndGet())
                .stage(stage)
                .name(name)
                .kind(kind)
                .status(TraceNode.TraceStatus.SUCCESS)
                .startTime(System.currentTimeMillis())
                .build();
        TraceNode parent = state.stack.peek();
        if (parent != null) {
            parent.addChild(node);
        }
        state.stack.push(node);
        return node;
    }

    public static void endSpan(TraceNode node, Throwable error) {
        ThreadState state = HOLDER.get();
        if (state == null || node == null) {
            return;
        }
        node.setCostMs(Math.max(0L, System.currentTimeMillis() - node.getStartTime()));
        if (error != null) {
            node.setStatus(TraceNode.TraceStatus.FAILED);
            node.setError(truncateAndMask(formatError(error), state.session.maxFieldChars));
        }
        if (state.stack.peek() == node) {
            state.stack.pop();
        } else {
            state.stack.remove(node);
        }
    }

    public static void addLeafNode(String stage, String name, String kind,
            TraceNode.TraceStatus status, long costMs, String summary,
            Map<String, Object> attrs, List<TraceNode.TraceArtifact> artifacts, String error) {
        ThreadState state = HOLDER.get();
        if (state == null) {
            return;
        }
        long now = System.currentTimeMillis();
        TraceNode leaf = TraceNode.builder()
                .id("n" + state.session.seq.incrementAndGet())
                .stage(stage)
                .name(name)
                .kind(kind)
                .status(status)
                .startTime(Math.max(0L, now - costMs))
                .costMs(Math.max(0L, costMs))
                .summary(truncateAndMask(summary, state.session.maxFieldChars))
                .error(truncateAndMask(error, state.session.maxFieldChars))
                .build();
        if (attrs != null) {
            attrs.forEach((k, v) -> leaf.putAttr(k, sanitize(v, state.session.maxFieldChars)));
        }
        if (artifacts != null) {
            for (TraceNode.TraceArtifact art : artifacts) {
                if (art != null) {
                    leaf.addArtifact(TraceNode.TraceArtifact.builder()
                            .title(art.getTitle())
                            .type(art.getType())
                            .data(sanitize(art.getData(), state.session.maxFieldChars))
                            .build());
                }
            }
        }
        TraceNode parent = state.stack.peek();
        if (parent != null) {
            parent.addChild(leaf);
        }
    }

    public static void putAttr(String key, Object value) {
        ThreadState state = HOLDER.get();
        if (state == null || key == null || value == null) {
            return;
        }
        TraceNode node = state.stack.peek();
        if (node != null) {
            node.putAttr(key, sanitize(value, state.session.maxFieldChars));
        }
    }

    public static void addArtifact(String title, String type, Object data) {
        ThreadState state = HOLDER.get();
        if (state == null || data == null) {
            return;
        }
        TraceNode node = state.stack.peek();
        if (node != null) {
            node.addArtifact(TraceNode.TraceArtifact.builder()
                    .title(title)
                    .type(type)
                    .data(sanitize(data, state.session.maxFieldChars))
                    .build());
        }
    }

    public static void setSummary(String summary) {
        ThreadState state = HOLDER.get();
        if (state == null || StringUtils.isBlank(summary)) {
            return;
        }
        TraceNode node = state.stack.peek();
        if (node != null) {
            node.setSummary(truncateAndMask(summary, state.session.maxFieldChars));
        }
    }

    public static void setStatus(TraceNode.TraceStatus status) {
        ThreadState state = HOLDER.get();
        if (state == null || status == null) {
            return;
        }
        TraceNode node = state.stack.peek();
        if (node != null) {
            node.setStatus(status);
        }
    }

    public static Runnable wrap(Runnable runnable) {
        if (runnable == null) {
            return null;
        }
        ThreadState captured = HOLDER.get();
        if (captured == null) {
            return runnable;
        }
        Session session = captured.session;
        TraceNode anchor = captured.stack.peek();
        return () -> {
            ThreadState previous = HOLDER.get();
            Deque<TraceNode> childStack = new ArrayDeque<>();
            if (anchor != null) {
                childStack.push(anchor);
            }
            HOLDER.set(new ThreadState(session, childStack));
            try {
                runnable.run();
            } finally {
                restore(previous);
            }
        };
    }

    public static <T> Supplier<T> wrap(Supplier<T> supplier) {
        if (supplier == null) {
            return null;
        }
        ThreadState captured = HOLDER.get();
        if (captured == null) {
            return supplier;
        }
        Session session = captured.session;
        TraceNode anchor = captured.stack.peek();
        return () -> {
            ThreadState previous = HOLDER.get();
            Deque<TraceNode> childStack = new ArrayDeque<>();
            if (anchor != null) {
                childStack.push(anchor);
            }
            HOLDER.set(new ThreadState(session, childStack));
            try {
                return supplier.get();
            } finally {
                restore(previous);
            }
        };
    }

    public static void clear() {
        HOLDER.remove();
    }

    private static void restore(ThreadState previous) {
        if (previous == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(previous);
        }
    }

    private static int resolveMaxFieldChars() {
        String raw = System.getProperty(PROP_MAX_FIELD_CHARS);
        if (StringUtils.isNotBlank(raw)) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed >= 512) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // fallback to default
            }
        }
        return DEFAULT_MAX_FIELD_CHARS;
    }

    public static Object sanitize(Object value, int maxChars) {
        return sanitize(value, maxChars, 0);
    }

    private static Object sanitize(Object value, int maxChars, int depth) {
        if (value == null) {
            return null;
        }
        if (depth > 6) {
            return truncateAndMask(String.valueOf(value), maxChars);
        }
        if (value instanceof String str) {
            return truncateAndMask(str, maxChars);
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                String key = String.valueOf(entry.getKey());
                if (isSensitiveKey(key)) {
                    copy.put(key, "***");
                } else {
                    copy.put(key, sanitize(entry.getValue(), maxChars, depth + 1));
                }
            }
            return copy;
        }
        if (value instanceof Iterable<?> iterable) {
            List<Object> list = new ArrayList<>();
            int count = 0;
            for (Object item : iterable) {
                if (count >= 200) {
                    list.add("...(truncated remaining items)");
                    break;
                }
                list.add(sanitize(item, maxChars, depth + 1));
                count++;
            }
            return list;
        }
        return truncateAndMask(String.valueOf(value), maxChars);
    }

    private static boolean isSensitiveKey(String key) {
        String normalized = key.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        if (SENSITIVE_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return normalized.contains("apikey") || normalized.contains("secretkey")
                || normalized.equals("password") || normalized.equals("authorization");
    }

    public static String truncateAndMask(String text, int maxChars) {
        if (text == null) {
            return null;
        }
        String masked = BEARER_PATTERN.matcher(text).replaceAll("$1***");
        masked = SK_KEY_PATTERN.matcher(masked).replaceAll("sk-***");
        if (masked.length() <= maxChars) {
            return masked;
        }
        int headLen = Math.max(256, maxChars * 3 / 4);
        int tailLen = Math.max(128, maxChars - headLen - 40);
        int omitted = masked.length() - headLen - tailLen;
        return masked.substring(0, headLen)
                + "\n...(truncated " + omitted + " chars)...\n"
                + masked.substring(masked.length() - tailLen);
    }

    private static String formatError(Throwable error) {
        String msg = error.getMessage();
        return StringUtils.isBlank(msg)
                ? error.getClass().getSimpleName()
                : error.getClass().getSimpleName() + ": " + msg;
    }

    private static final class Session {
        final TraceNode root;
        final AtomicInteger seq = new AtomicInteger(0);
        final int maxFieldChars;

        Session(String phase, String name, int maxFieldChars, long startTime) {
            this.maxFieldChars = maxFieldChars;
            this.root = TraceNode.builder()
                    .id("phase-" + phase.toLowerCase(Locale.ROOT))
                    .stage(phase)
                    .name(name)
                    .kind("PHASE")
                    .status(TraceNode.TraceStatus.SUCCESS)
                    .startTime(startTime > 0 ? startTime : System.currentTimeMillis())
                    .build();
        }
    }

    private record ThreadState(Session session, Deque<TraceNode> stack) {
    }

    public static final class SessionScope implements AutoCloseable {
        private final Session session;
        private final ThreadState previous;
        private final boolean active;
        private boolean closed;

        private SessionScope(Session session, ThreadState previous, boolean active) {
            this.session = session;
            this.previous = previous;
            this.active = active;
        }

        public boolean isActive() {
            return active;
        }

        public TraceNode getRoot() {
            return session == null ? null : session.root;
        }

        public TraceNode finish() {
            if (session != null && !closed) {
                session.root.setCostMs(Math.max(0L, System.currentTimeMillis() - session.root.getStartTime()));
            }
            return getRoot();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            finish();
            closed = true;
            if (active) {
                restore(previous);
            }
        }
    }
}
