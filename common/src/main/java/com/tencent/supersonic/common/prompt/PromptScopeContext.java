package com.tencent.supersonic.common.prompt;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.tencent.supersonic.common.trace.PipelineTrace;
import org.apache.commons.lang3.StringUtils;

import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Request/Agent-scoped prompt profile carrier backed by {@link TransmittableThreadLocal},
 * propagating cleanly across worker pools (e.g. parallel sub-question / self-consistency tasks)
 * without polluting business method signatures.
 */
public final class PromptScopeContext {

    public static final String AUTO_PROFILE = "auto";

    private static final TransmittableThreadLocal<ScopeState> HOLDER =
            new TransmittableThreadLocal<>();

    private PromptScopeContext() {
    }

    public static Scope open(String profile, boolean autoDetectBySchema) {
        ScopeState previous = HOLDER.get();
        String normalized = normalizeProfile(profile);
        if (normalized == null && !autoDetectBySchema) {
            HOLDER.remove();
        } else {
            HOLDER.set(new ScopeState(normalized, autoDetectBySchema));
        }
        return new Scope(previous);
    }

    public static String getProfile() {
        ScopeState state = HOLDER.get();
        return state == null ? null : state.profile;
    }

    public static boolean isAutoDetectBySchema() {
        ScopeState state = HOLDER.get();
        return state != null && state.autoDetectBySchema;
    }

    public static void clear() {
        HOLDER.remove();
    }

    public static Runnable wrap(Runnable runnable) {
        if (runnable == null) {
            return null;
        }
        Runnable traceWrapped = PipelineTrace.wrap(runnable);
        ScopeState captured = HOLDER.get();
        return () -> {
            ScopeState previous = HOLDER.get();
            if (captured == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(captured);
            }
            try {
                traceWrapped.run();
            } finally {
                if (previous == null) {
                    HOLDER.remove();
                } else {
                    HOLDER.set(previous);
                }
            }
        };
    }

    public static <T> Supplier<T> wrap(Supplier<T> supplier) {
        if (supplier == null) {
            return null;
        }
        Supplier<T> traceWrapped = PipelineTrace.wrap(supplier);
        ScopeState captured = HOLDER.get();
        return () -> {
            ScopeState previous = HOLDER.get();
            if (captured == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(captured);
            }
            try {
                return traceWrapped.get();
            } finally {
                if (previous == null) {
                    HOLDER.remove();
                } else {
                    HOLDER.set(previous);
                }
            }
        };
    }

    public static Executor wrap(Executor executor) {
        if (executor == null) {
            return null;
        }
        return command -> executor.execute(wrap(command));
    }

    private static String normalizeProfile(String profile) {
        if (StringUtils.isBlank(profile)) {
            return null;
        }
        String trimmed = profile.trim();
        if (AUTO_PROFILE.equalsIgnoreCase(trimmed)) {
            return null;
        }
        return trimmed;
    }

    public static final class Scope implements AutoCloseable {
        private final ScopeState previous;
        private boolean closed;

        private Scope(ScopeState previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                HOLDER.remove();
            } else {
                HOLDER.set(previous);
            }
        }
    }

    private record ScopeState(String profile, boolean autoDetectBySchema) {
    }
}
