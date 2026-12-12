package com.bareminimum.ui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.Http;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.editor.RawEditor;
import burp.api.montoya.ui.editor.extension.EditorCreationContext;
import burp.api.montoya.ui.editor.extension.EditorMode;
import burp.api.montoya.ui.editor.extension.ExtensionProvidedHttpRequestEditor;
import com.bareminimum.FakeHttp;
import com.bareminimum.core.DeltaDebugMinimizer;
import com.bareminimum.core.MinimizationJobManager;
import com.bareminimum.core.ProfileStore;
import com.bareminimum.model.MinimizationConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Rectangle;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Run a real editor and background job with in-memory Montoya interfaces. */
class RepeaterEditorTest {
    private ByteArray contents;
    private ExtensionProvidedHttpRequestEditor editor;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void autoApplyPreservesNewEditsAndUndoBelongsToTheSameService(boolean editDuringRun) throws Exception {
        HttpRequest original = FakeHttp.request("GET", "/start?x=1", "", "Host: h");
        HttpRequest edited = original.withPath("/edited");
        RawEditor raw = proxy(RawEditor.class, (p, m, a) -> switch (m.getName()) {
            case "uiComponent" -> new JPanel();
            case "setContents" -> contents = (ByteArray) a[0];
            case "getContents" -> contents;
            case "isModified" -> false;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        UserInterface ui = proxy(UserInterface.class, (p, m, a) ->
                m.getName().equals("createRawEditor") ? raw : null);
        Http http = proxy(Http.class, (p, m, a) -> message((HttpRequest) a[0]));
        MontoyaApi api = proxy(MontoyaApi.class, (p, m, a) -> switch (m.getName()) {
            case "userInterface" -> ui;
            case "http" -> http;
            default -> null;
        });
        ProfileStore store = new ProfileStore();
        MinimizationConfig config = new MinimizationConfig();
        MinimizationJobManager jobs = new MinimizationJobManager(api, config, store);
        CountDownLatch finished = new CountDownLatch(1);
        jobs.addProgressListener(new DeltaDebugMinimizer.ProgressListener() {
            @Override
            public void onCompleted(DeltaDebugMinimizer.MinimizationResult result) {
                finished.countDown();
            }
        });
        try {
            SwingUtilities.invokeAndWait(() -> {
                EditorCreationContext context = proxy(EditorCreationContext.class, (p, m, a) -> EditorMode.DEFAULT);
                editor = new BareMinimumRepeaterTabProvider(api, config, store, jobs).provideHttpRequestEditor(context);
                editor.setRequestResponse(message(original));
                checkLayout(false);
                button(editor.uiComponent(), "All").doClick(0);
                // The completion callback cannot run until this Swing event returns.
                if (editDuringRun) {
                    contents = edited.toByteArray();
                }
            });
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            SwingUtilities.invokeAndWait(() -> {
                assertFalse(store.getProfiles().isEmpty());
                checkLayout(true);
                JButton restore = button(editor.uiComponent(), "Restore");
                if (editDuringRun) {
                    assertArrayEquals(edited.toByteArray().getBytes(), contents.getBytes());
                    assertFalse(restore.isEnabled());
                    return;
                }
                HttpRequest result = editor.getRequest();
                assertArrayEquals(original.withPath("/start").toByteArray().getBytes(), contents.getBytes());
                editor.setRequestResponse(message(result));
                assertTrue(restore.isEnabled());
                restore.doClick(0);
                assertSame(original, editor.getRequest());
                button(editor.uiComponent(), "Apply profile").doClick(0);
                assertTrue(restore.isEnabled());
                HttpService other = proxy(HttpService.class, (p, m, a) -> "other");
                HttpRequest switched = proxy(HttpRequest.class, (p, m, a) ->
                        m.getName().equals("httpService") ? other : m.invoke(result, a));
                editor.setRequestResponse(message(switched));
                assertFalse(restore.isEnabled());
            });
        } finally {
            jobs.shutdown();
        }
    }

    private void checkLayout(boolean hasProfile) {
        JPanel panel = (JPanel) editor.uiComponent();
        Container toolbar = (Container) ((BorderLayout) panel.getLayout()).getLayoutComponent(BorderLayout.NORTH);
        for (int width : new int[]{600, 320, 260, 600}) {
            panel.setSize(width, 420);
            panel.doLayout();
            layoutChildren(toolbar);
            JButton apply = button(toolbar, "Apply profile");
            assertEquals(hasProfile, apply.getParent().isVisible());
            if (hasProfile) {
                assertFits(toolbar, apply);
            }
            for (String scope : new String[]{"All", "Cookies", "Headers", "Params"}) {
                JButton button = button(toolbar, scope);
                assertEquals(scope, button.getText());
                assertTrue(button.getToolTipText().startsWith("Find required"));
                assertFits(toolbar, button);
            }
            assertFits(toolbar, button(toolbar, "Restore"));
            assertFits(toolbar, button(toolbar, "Apply checked"));
        }
    }

    private static void layoutChildren(Container container) {
        container.doLayout();
        for (Component component : container.getComponents()) {
            if (component instanceof Container child) {
                layoutChildren(child);
            }
        }
    }

    private static void assertFits(Container toolbar, JButton button) {
        Rectangle bounds = SwingUtilities.convertRectangle(button.getParent(), button.getBounds(), toolbar);
        assertTrue(bounds.width >= button.getPreferredSize().width, button.getText());
        assertTrue(new Rectangle(toolbar.getSize()).contains(bounds), button.getText());
    }

    private static HttpRequestResponse message(HttpRequest request) {
        return proxy(HttpRequestResponse.class, (p, m, a) -> switch (m.getName()) {
            case "request" -> request;
            case "response" -> FakeHttp.response(200, "ok");
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static JButton button(Component component, String prefix) {
        if (component instanceof JButton b && b.getText().startsWith(prefix)) {
            return b;
        }
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                JButton found = button(child, prefix);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
