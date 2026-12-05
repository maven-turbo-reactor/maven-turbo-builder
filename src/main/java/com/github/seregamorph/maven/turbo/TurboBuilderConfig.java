package com.github.seregamorph.maven.turbo;

import org.apache.maven.execution.MavenSession;

/**
 * @author Sergey Chernov
 */
public class TurboBuilderConfig {

    private static final String LOAD_DEPS_AHEAD_THREADS = "turboLoadDepsAheadThreads";

    private final boolean turboTestCompile;
    private final boolean loadDepsAhead;
    private final int loadDepsAheadThreads;

    static TurboBuilderConfig fromSession(MavenSession session) {
        String turboTestCompile = MavenPropertyUtils.getProperty(session, "turboTestCompile");
        String loadDepsAhead = MavenPropertyUtils.getProperty(session, "turboLoadDepsAhead");
        boolean isLoadDepsAhead = MavenPropertyUtils.isTrue(loadDepsAhead);
        // only validated when the feature is enabled
        int loadDepsAheadThreads = isLoadDepsAhead
            ? parseThreads(MavenPropertyUtils.getProperty(session, LOAD_DEPS_AHEAD_THREADS)) : 1;
        return new TurboBuilderConfig(MavenPropertyUtils.isTrue(turboTestCompile), isLoadDepsAhead,
            loadDepsAheadThreads);
    }

    private static int parseThreads(/*@Nullable*/ String value) {
        if (value == null) {
            return 1;
        }
        int threads;
        try {
            threads = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            threads = 0;
        }
        if (threads < 1) {
            throw new IllegalArgumentException(LOAD_DEPS_AHEAD_THREADS + " should be a positive integer, got: "
                + value);
        }
        return threads;
    }

    TurboBuilderConfig(boolean turboTestCompile, boolean loadDepsAhead, int loadDepsAheadThreads) {
        this.turboTestCompile = turboTestCompile;
        this.loadDepsAhead = loadDepsAhead;
        this.loadDepsAheadThreads = loadDepsAheadThreads;
    }

    public boolean isTurboTestCompile() {
        return turboTestCompile;
    }

    public boolean isLoadDepsAhead() {
        return loadDepsAhead;
    }

    public int getLoadDepsAheadThreads() {
        return loadDepsAheadThreads;
    }

    @Override
    public String toString() {
        return "TurboBuilderConfig{" +
            "turboTestCompile=" + turboTestCompile +
            ", loadDepsAhead=" + loadDepsAhead +
            ", loadDepsAheadThreads=" + loadDepsAheadThreads +
            '}';
    }
}
