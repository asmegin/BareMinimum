package com.bareminimum;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.persistence.Preferences;
import com.bareminimum.core.MinimizationJobManager;
import com.bareminimum.core.ProfileStore;
import com.bareminimum.core.SettingsPersistence;
import com.bareminimum.model.MinimizationConfig;
import com.bareminimum.ui.BareMinimumContextMenuProvider;
import com.bareminimum.ui.BareMinimumRepeaterTabProvider;
import com.bareminimum.ui.BareMinimumSuiteTab;

/**
 * Montoya API entry point for the BareMinimum extension.
 * "Does the absolute minimum required for the request to still work."
 */
public final class BareMinimumExtension implements BurpExtension {
    public static final String EXTENSION_NAME = "BareMinimum – HTTP Request Minimizer";
    static final String TAB_NAME = "BareMinimum";

    @Override
    public void initialize(MontoyaApi api) {
        api.extension().setName(EXTENSION_NAME);

        MinimizationConfig config = new MinimizationConfig();
        Preferences preferences = api.persistence().preferences();
        SettingsPersistence.load(preferences, config);
        SettingsPersistence.DebouncedSaver settingsSaver =
                new SettingsPersistence.DebouncedSaver(preferences, config);
        config.setChangeListener(settingsSaver::scheduleSave);

        ProfileStore profileStore = new ProfileStore();
        MinimizationJobManager jobManager = new MinimizationJobManager(api, config, profileStore);

        BareMinimumSuiteTab suiteTab = new BareMinimumSuiteTab(api, config, profileStore, jobManager);
        api.userInterface().applyThemeToComponent(suiteTab);
        api.userInterface().registerSuiteTab(TAB_NAME, suiteTab);

        api.userInterface().registerContextMenuItemsProvider(
                new BareMinimumContextMenuProvider(api, config, profileStore, jobManager));

        api.userInterface().registerHttpRequestEditorProvider(
                new BareMinimumRepeaterTabProvider(api, config, profileStore, jobManager));

        // Burp removes the registrations above itself; this flushes any debounced settings save,
        // stops the worker thread and any in-flight job, and drops everything held in memory.
        api.extension().registerUnloadingHandler(() -> {
            config.setChangeListener(null);
            settingsSaver.flushAndStop();
            jobManager.shutdown();
            profileStore.shutdown();
            api.logging().logToOutput(EXTENSION_NAME + " unloaded.");
        });

        api.logging().logToOutput(EXTENSION_NAME + " loaded. Right-click a request and choose"
                + " Extensions > " + EXTENSION_NAME + " to find what it actually needs.");
    }
}
