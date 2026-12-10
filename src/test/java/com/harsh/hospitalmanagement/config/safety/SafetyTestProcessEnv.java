package com.harsh.hospitalmanagement.config.safety;

import java.util.Map;

/** Test-only bridge exposing thread-scoped process env overrides across test packages. */
public final class SafetyTestProcessEnv {

    private SafetyTestProcessEnv() {
    }

    public static void runWith(Map<String, String> env, Runnable action) {
        DatabaseSafetyValidator.runWithEnvironmentForTest(env, action);
    }
}
