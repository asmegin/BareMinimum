package com.bareminimum.core;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.extension.Extension;
import burp.api.montoya.extension.ExtensionUnloadingHandler;
import burp.api.montoya.internal.MontoyaObjectFactory;
import burp.api.montoya.internal.ObjectFactoryLocator;
import burp.api.montoya.logging.Logging;
import burp.api.montoya.persistence.Persistence;
import burp.api.montoya.persistence.Preferences;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.editor.RawEditor;
import com.bareminimum.BareMinimumExtension;
import com.bareminimum.model.MinimizationConfig;
import com.bareminimum.ui.BareMinimumSuiteTab;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Container;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsPersistenceTest {
    private static final int PREF_KEYS_PER_SAVE = 11;
    private static MontoyaObjectFactory previousFactory;

    @BeforeAll
    static void installByteArrayFactory() {
        previousFactory = ObjectFactoryLocator.FACTORY;
        if (ObjectFactoryLocator.FACTORY == null) {
            ObjectFactoryLocator.FACTORY = proxy(MontoyaObjectFactory.class, (p, m, a) -> switch (m.getName()) {
                case "byteArray" -> {
                    byte[] bytes = a != null && a.length == 1 && a[0] instanceof byte[] b ? b : new byte[0];
                    yield proxy(ByteArray.class, (bp, bm, ba) -> switch (bm.getName()) {
                        case "getBytes" -> bytes;
                        case "length" -> bytes.length;
                        default -> null;
                    });
                }
                default -> null;
            });
        }
    }

    @AfterAll
    static void restoreByteArrayFactory() {
        ObjectFactoryLocator.FACTORY = previousFactory;
    }

    @Test
    void typingInSettingsFieldsUpdatesConfigImmediatelyAndDebouncesPreferenceSaves() throws Exception {
        Map<String, Object> stored = new ConcurrentHashMap<>();
        AtomicInteger writeCalls = new AtomicInteger();
        CountDownLatch saved = new CountDownLatch(1);
        Preferences prefs = recordingPreferences(stored, writeCalls, saved);

        MinimizationConfig config = new MinimizationConfig();
        SettingsPersistence.DebouncedSaver saver = new SettingsPersistence.DebouncedSaver(prefs, config, 80);
        config.setChangeListener(saver::scheduleSave);

        ProfileStore store = new ProfileStore();
        MontoyaApi api = stubApi(prefs, null, null, null);
        MinimizationJobManager jobs = new MinimizationJobManager(api, config, store);
        try {
            SwingUtilities.invokeAndWait(() -> {
                BareMinimumSuiteTab tab = new BareMinimumSuiteTab(api, config, store, jobs);
                List<JTextField> fields = findTextFields(tab);
                assertEquals(3, fields.size());

                // Simulate typing character-by-character into all three settings text fields.
                typeInto(fields.get(0), "Welcome");
                assertEquals("Welcome", config.getRequiredSubstring());

                typeInto(fields.get(1), "Unauthorized");
                assertEquals("Unauthorized", config.getForbiddenSubstring());

                typeInto(fields.get(2), "Host, Content-Length, Authorization");
                assertTrue(config.isHeaderPinned("Authorization"));

                // All keystrokes must update in-memory config immediately without writing preferences yet.
                assertEquals(0, writeCalls.get(), "Preferences must not be written synchronously on keystrokes");
            });

            assertTrue(saved.await(3, TimeUnit.SECONDS), "Debounced save should fire after typing stops");
            // Allow any trailing EDT events to settle, then confirm only a single save occurred.
            SwingUtilities.invokeAndWait(() -> {});
            assertEquals(PREF_KEYS_PER_SAVE, writeCalls.get(),
                    "Rapid typing across all three fields should coalesce into one save");
            assertEquals("Welcome", stored.get("bareminimum.requiredSubstring"));
            assertEquals("Unauthorized", stored.get("bareminimum.forbiddenSubstring"));
            assertEquals("host, content-length, authorization", stored.get("bareminimum.pinnedHeaders"));
        } finally {
            saver.flushAndStop();
            jobs.shutdown();
            store.shutdown();
        }
    }

    @Test
    void flushAndStopPersistsPendingChangesImmediatelyAndBlocksLaterWrites() throws Exception {
        Map<String, Object> stored = new ConcurrentHashMap<>();
        AtomicInteger writeCalls = new AtomicInteger();
        Preferences prefs = recordingPreferences(stored, writeCalls, null);

        MinimizationConfig config = new MinimizationConfig();
        SettingsPersistence.DebouncedSaver saver = new SettingsPersistence.DebouncedSaver(prefs, config, 5_000);
        config.setChangeListener(saver::scheduleSave);

        config.setForbiddenSubstring("Forbidden");
        assertEquals("Forbidden", config.getForbiddenSubstring());
        assertEquals(0, writeCalls.get());

        saver.flushAndStop();
        assertEquals(PREF_KEYS_PER_SAVE, writeCalls.get());
        assertEquals("Forbidden", stored.get("bareminimum.forbiddenSubstring"));

        // Further scheduleSave calls after stop must be ignored.
        config.setForbiddenSubstring("AfterUnload");
        saver.flushAndStop();
        assertEquals(PREF_KEYS_PER_SAVE, writeCalls.get());
    }

    @Test
    void extensionRegistersDescriptiveNameAndFlushesOnUnload() throws Exception {
        Map<String, Object> stored = new ConcurrentHashMap<>();
        AtomicInteger writeCalls = new AtomicInteger();
        Preferences prefs = recordingPreferences(stored, writeCalls, null);
        AtomicReference<String> extensionName = new AtomicReference<>();
        AtomicReference<String> suiteTabName = new AtomicReference<>();
        AtomicReference<ExtensionUnloadingHandler> unloadingHandler = new AtomicReference<>();

        MontoyaApi api = stubApi(prefs, extensionName, suiteTabName, unloadingHandler);
        BareMinimumExtension extension = new BareMinimumExtension();

        SwingUtilities.invokeAndWait(() -> extension.initialize(api));
        assertEquals("BareMinimum – HTTP Request Minimizer", extensionName.get());
        assertEquals("BareMinimum", suiteTabName.get());
        assertEquals(0, writeCalls.get());

        // Unloading cleanly stops the debouncer and background workers.
        unloadingHandler.get().extensionUnloaded();
        assertEquals(0, writeCalls.get());
    }

    private static void typeInto(JTextField field, String text) {
        field.setText("");
        StringBuilder typed = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            typed.append(text.charAt(i));
            field.setText(typed.toString());
        }
    }

    private static List<JTextField> findTextFields(Component root) {
        List<JTextField> result = new ArrayList<>();
        collectTextFields(root, result);
        return result;
    }

    private static void collectTextFields(Component component, List<JTextField> out) {
        if (component.getClass() == JTextField.class) {
            out.add((JTextField) component);
            return;
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                collectTextFields(child, out);
            }
        }
    }

    private static Preferences recordingPreferences(
            Map<String, Object> stored,
            AtomicInteger writeCalls,
            CountDownLatch onSaveComplete) {
        return proxy(Preferences.class, (p, m, a) -> switch (m.getName()) {
            case "setBoolean", "setString", "setInteger" -> {
                stored.put((String) a[0], a[1]);
                int count = writeCalls.incrementAndGet();
                if (onSaveComplete != null && count >= PREF_KEYS_PER_SAVE) {
                    onSaveComplete.countDown();
                }
                yield null;
            }
            case "getBoolean" -> stored.get(a[0]);
            case "getString" -> stored.get(a[0]);
            case "getInteger" -> stored.get(a[0]);
            default -> null;
        });
    }

    private static MontoyaApi stubApi(
            Preferences prefs,
            AtomicReference<String> extensionName,
            AtomicReference<String> suiteTabName,
            AtomicReference<ExtensionUnloadingHandler> unloadingHandler) {
        RawEditor raw = proxy(RawEditor.class, (p, m, a) -> switch (m.getName()) {
            case "uiComponent" -> new JPanel();
            default -> null;
        });
        UserInterface ui = proxy(UserInterface.class, (p, m, a) -> switch (m.getName()) {
            case "createRawEditor" -> raw;
            case "registerSuiteTab" -> {
                if (suiteTabName != null) {
                    suiteTabName.set((String) a[0]);
                }
                yield null;
            }
            default -> null;
        });
        Extension ext = proxy(Extension.class, (p, m, a) -> switch (m.getName()) {
            case "setName" -> {
                if (extensionName != null) {
                    extensionName.set((String) a[0]);
                }
                yield null;
            }
            case "registerUnloadingHandler" -> {
                if (unloadingHandler != null) {
                    unloadingHandler.set((ExtensionUnloadingHandler) a[0]);
                }
                yield null;
            }
            default -> null;
        });
        Persistence persistence = proxy(Persistence.class, (p, m, a) ->
                m.getName().equals("preferences") ? prefs : null);
        Logging logging = proxy(Logging.class, (p, m, a) -> null);
        return proxy(MontoyaApi.class, (p, m, a) -> switch (m.getName()) {
            case "userInterface" -> ui;
            case "extension" -> ext;
            case "persistence" -> persistence;
            case "logging" -> logging;
            default -> null;
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
