package com.bareminimum.core;

import burp.api.montoya.persistence.Preferences;
import com.bareminimum.model.MinimizationConfig;

import javax.swing.Timer;

/**
 * Loads and saves {@link MinimizationConfig} in Burp's user-level extension preferences so the
 * baseline rules survive restarts. Only the user's own settings are stored, never HTTP data.
 */
public final class SettingsPersistence {
    private static final String PREFIX = "bareminimum.";
    private static final String MATCH_STATUS = PREFIX + "matchStatusCode";
    private static final String MATCH_LENGTH = PREFIX + "matchBodyLength";
    private static final String LENGTH_TOLERANCE = PREFIX + "bodyLengthTolerancePercent";
    private static final String CHECK_JSON = PREFIX + "checkJsonStructure";
    private static final String VERIFY_BASELINE = PREFIX + "verifyBaselineStability";
    private static final String REQUIRED_SUBSTRING = PREFIX + "requiredSubstring";
    private static final String FORBIDDEN_SUBSTRING = PREFIX + "forbiddenSubstring";
    private static final String PINNED_HEADERS = PREFIX + "pinnedHeaders";
    private static final String REQUEST_DELAY = PREFIX + "requestDelayMs";
    private static final String PARALLELISM = PREFIX + "parallelism";
    private static final String RESPONSE_MATCHING = PREFIX + "responseMatching";

    private SettingsPersistence() {
    }

    /** Applies any previously saved settings to {@code config}; missing or bad values are skipped. */
    public static void load(Preferences prefs, MinimizationConfig config) {
        if (prefs == null) {
            return;
        }
        try {
            Boolean matchStatus = prefs.getBoolean(MATCH_STATUS);
            if (matchStatus != null) {
                config.setMatchStatusCode(matchStatus);
            }
            Boolean matchLength = prefs.getBoolean(MATCH_LENGTH);
            if (matchLength != null) {
                config.setMatchBodyLength(matchLength);
            }
            String tolerance = prefs.getString(LENGTH_TOLERANCE);
            if (tolerance != null) {
                try {
                    config.setBodyLengthTolerancePercent(Double.parseDouble(tolerance));
                } catch (NumberFormatException ignored) {
                    // keep the default
                }
            }
            Boolean checkJson = prefs.getBoolean(CHECK_JSON);
            if (checkJson != null) {
                config.setCheckJsonStructure(checkJson);
            }
            Boolean verifyBaseline = prefs.getBoolean(VERIFY_BASELINE);
            if (verifyBaseline != null) {
                config.setVerifyBaselineStability(verifyBaseline);
            }
            String required = prefs.getString(REQUIRED_SUBSTRING);
            if (required != null) {
                config.setRequiredSubstring(required);
            }
            String forbidden = prefs.getString(FORBIDDEN_SUBSTRING);
            if (forbidden != null) {
                config.setForbiddenSubstring(forbidden);
            }
            String pinned = prefs.getString(PINNED_HEADERS);
            if (pinned != null) {
                config.setPinnedHeadersFromCsv(pinned);
            }
            Integer delay = prefs.getInteger(REQUEST_DELAY);
            if (delay != null) {
                config.setRequestDelayMs(delay);
            }
            Integer parallelism = prefs.getInteger(PARALLELISM);
            if (parallelism != null) {
                config.setParallelism(parallelism);
            }
            String matching = prefs.getString(RESPONSE_MATCHING);
            if (matching != null) {
                try {
                    config.setResponseMatching(MinimizationConfig.ResponseMatching.valueOf(matching));
                } catch (IllegalArgumentException ignored) {
                    // keep the default
                }
            }
        } catch (RuntimeException ignored) {
            // Preferences are a convenience; fall back to defaults if they cannot be read.
        }
    }

    public static void save(Preferences prefs, MinimizationConfig config) {
        if (prefs == null) {
            return;
        }
        prefs.setBoolean(MATCH_STATUS, config.isMatchStatusCode());
        prefs.setBoolean(MATCH_LENGTH, config.isMatchBodyLength());
        prefs.setString(LENGTH_TOLERANCE, Double.toString(config.getBodyLengthTolerancePercent()));
        prefs.setBoolean(CHECK_JSON, config.isCheckJsonStructure());
        prefs.setBoolean(VERIFY_BASELINE, config.isVerifyBaselineStability());
        prefs.setString(REQUIRED_SUBSTRING, config.getRequiredSubstring());
        prefs.setString(FORBIDDEN_SUBSTRING, config.getForbiddenSubstring());
        prefs.setString(PINNED_HEADERS, config.getPinnedHeadersCsv());
        prefs.setInteger(REQUEST_DELAY, config.getRequestDelayMs());
        prefs.setInteger(PARALLELISM, config.getParallelism());
        prefs.setString(RESPONSE_MATCHING, config.getResponseMatching().name());
    }

    /**
     * Debounces {@link #save(Preferences, MinimizationConfig)} using a single-shot Swing
     * {@link Timer} so rapid UI changes (such as typing in settings text fields or stepping a
     * spinner) update in-memory {@link MinimizationConfig} immediately while coalescing writes
     * to Burp's preferences store into one save after input pauses.
     */
    public static final class DebouncedSaver {
        public static final int DEFAULT_DELAY_MS = 400;

        private final Object lock = new Object();
        private final Preferences prefs;
        private final MinimizationConfig config;
        private final Timer timer;
        private boolean pending = false;
        private boolean stopped = false;

        public DebouncedSaver(Preferences prefs, MinimizationConfig config) {
            this(prefs, config, DEFAULT_DELAY_MS);
        }

        public DebouncedSaver(Preferences prefs, MinimizationConfig config, int delayMs) {
            this.prefs = prefs;
            this.config = config;
            this.timer = new Timer(Math.max(1, delayMs), e -> flushIfPending());
            this.timer.setRepeats(false);
        }

        /** Cancels any pending save and restarts the debounce timer. */
        public void scheduleSave() {
            synchronized (lock) {
                if (stopped) {
                    return;
                }
                pending = true;
                timer.restart();
            }
        }

        /** Stops the timer and immediately flushes any pending save (for extension unload). */
        public void flushAndStop() {
            boolean shouldSave;
            synchronized (lock) {
                stopped = true;
                timer.stop();
                shouldSave = pending;
                pending = false;
            }
            if (shouldSave) {
                saveQuietly();
            }
        }

        private void flushIfPending() {
            boolean shouldSave;
            synchronized (lock) {
                if (stopped || !pending) {
                    return;
                }
                pending = false;
                shouldSave = true;
            }
            if (shouldSave) {
                saveQuietly();
            }
        }

        private void saveQuietly() {
            try {
                save(prefs, config);
            } catch (RuntimeException ignored) {
                // Persisting settings is best-effort and must never break the UI.
            }
        }
    }
}
