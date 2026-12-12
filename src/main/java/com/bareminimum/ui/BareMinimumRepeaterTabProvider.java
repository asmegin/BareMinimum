package com.bareminimum.ui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.ui.Selection;
import burp.api.montoya.ui.editor.EditorOptions;
import burp.api.montoya.ui.editor.RawEditor;
import burp.api.montoya.ui.editor.extension.EditorCreationContext;
import burp.api.montoya.ui.editor.extension.EditorMode;
import burp.api.montoya.ui.editor.extension.ExtensionProvidedHttpRequestEditor;
import burp.api.montoya.ui.editor.extension.HttpRequestEditorProvider;
import com.bareminimum.core.MinimizationJobManager;
import com.bareminimum.core.ProfileStore;
import com.bareminimum.core.RequestMutator;
import com.bareminimum.model.MinimizationConfig;
import com.bareminimum.model.MinimizationProfile;
import com.bareminimum.model.MinimizationTarget;
import com.bareminimum.model.RemovableItem;

import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.table.AbstractTableModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Provides the "BareMinimum" tab inside Burp Repeater (and other request editors).
 * Features:
 * - "Apply profile" button that enacts the currently selected saved profile (e.g., "GET - ALL 1")
 * - Profile selector dropdown synced with the right-click context menu
 * - One-click discovery buttons (Find Cookies, Find Headers, Find Params, Find ALL)
 * - Interactive item checklist + embedded Raw Request preview
 * - One-click "Restore" undo button
 */
public final class BareMinimumRepeaterTabProvider implements HttpRequestEditorProvider {
    private final MontoyaApi api;
    private final MinimizationConfig config;
    private final ProfileStore profileStore;
    private final MinimizationJobManager jobManager;

    public BareMinimumRepeaterTabProvider(
            MontoyaApi api,
            MinimizationConfig config,
            ProfileStore profileStore,
            MinimizationJobManager jobManager) {
        this.api = api;
        this.config = config;
        this.profileStore = profileStore;
        this.jobManager = jobManager;
    }

    @Override
    public ExtensionProvidedHttpRequestEditor provideHttpRequestEditor(EditorCreationContext creationContext) {
        return new BareMinimumRequestEditor(creationContext);
    }

    private final class BareMinimumRequestEditor implements ExtensionProvidedHttpRequestEditor {
        private final boolean editable;
        private final JPanel mainPanel;
        private final DefaultComboBoxModel<MinimizationProfile> profileComboModel;
        private final JComboBox<MinimizationProfile> profileCombo;
        private final JPanel profileRow;
        private final JButton minimizeButton;
        private final JButton restoreButton;
        private final JCheckBox autoApplyCheckBox;
        private final JLabel statusLabel;
        private final CandidateTableModel tableModel;
        private final RawEditor rawPreviewEditor;
        // Held in a field: ProfileStore only keeps a weak reference to it.
        private final Runnable profileListener = this::refreshProfileCombo;

        /** The request currently shown in this tab (after any minimization applied here). */
        private HttpRequest currentEditorRequest;
        /** The request as it was before this tab first changed it; null when nothing can be restored. */
        private HttpRequest backupOriginalRequest;
        /** Bytes of the last request this tab produced, to recognise Burp handing it back to us. */
        private byte[] lastProducedBytes;
        /** Incremented whenever Burp shows a different request, so stale job results are not applied. */
        private int requestGeneration;
        private boolean modified = false;
        private boolean updatingCombo = false;

        BareMinimumRequestEditor(EditorCreationContext creationContext) {
            this.editable = creationContext.editorMode() != EditorMode.READ_ONLY;
            // Scope comes first. Full descriptions stay in tooltips and the context menu.
            JPanel topContainer = new JPanel(new BorderLayout(0, 5));
            JPanel discoveryRow = new JPanel(new BorderLayout(6, 0));
            JLabel discover = new JLabel("Discover:");
            discoveryRow.add(discover, BorderLayout.WEST);
            GridLayout scopes = new GridLayout(1, 0, 5, 4);
            JPanel buttons = new JPanel(scopes);
            for (MinimizationTarget target : List.of(MinimizationTarget.ALL, MinimizationTarget.COOKIES,
                    MinimizationTarget.HEADERS, MinimizationTarget.PARAMETERS)) {
                String label = switch (target) {
                    case ALL -> "All";
                    case COOKIES -> "Cookies";
                    case HEADERS -> "Headers";
                    case PARAMETERS -> "Params";
                };
                JButton button = toolbarButton(label, "Find required " + target.itemNoun());
                button.addActionListener(e -> runDiscovery(target));
                buttons.add(button);
            }
            discoveryRow.add(buttons, BorderLayout.CENTER);
            topContainer.add(discoveryRow, BorderLayout.NORTH);

            this.profileRow = new JPanel(new BorderLayout(6, 0));
            this.profileComboModel = new DefaultComboBoxModel<>();
            this.profileCombo = new JComboBox<>(profileComboModel);
            JLabel profileLabel = new JLabel("Profile:") {
                @Override
                public Dimension getPreferredSize() {
                    return discover.getPreferredSize();
                }
            };
            profileLabel.setLabelFor(profileCombo);
            profileRow.add(profileLabel, BorderLayout.WEST);
            profileCombo.addActionListener(e -> {
                if (!updatingCombo) {
                    MinimizationProfile selected = (MinimizationProfile) profileCombo.getSelectedItem();
                    if (selected != null && selected != profileStore.getActiveProfile()) {
                        profileStore.setActiveProfile(selected);
                    }
                    updateProfileControls();
                }
            });
            profileRow.add(profileCombo, BorderLayout.CENTER);
            this.minimizeButton = toolbarButton("Apply profile", "Minimize this request using the selected profile");
            minimizeButton.addActionListener(e -> applySelectedProfile());
            profileRow.add(minimizeButton, BorderLayout.EAST);
            topContainer.add(profileRow, BorderLayout.CENTER);

            this.autoApplyCheckBox = new JCheckBox("Auto-apply", editable);
            autoApplyCheckBox.setToolTipText("Apply the result when discovery finishes if the request is unchanged");
            JButton applyChecked = toolbarButton("Apply checked", "Keep the checked items in this request");
            applyChecked.addActionListener(e -> applyCheckedTableItems());
            this.restoreButton = toolbarButton("Restore", "Restore the original request before changes in this tab");
            restoreButton.setEnabled(false);
            restoreButton.addActionListener(e -> restoreBackupRequest());
            JPanel actions = new JPanel(new BorderLayout(5, 0));
            actions.add(applyChecked, BorderLayout.CENTER);
            actions.add(restoreButton, BorderLayout.EAST);
            JPanel options = new JPanel(new BorderLayout(6, 4));
            options.add(autoApplyCheckBox, BorderLayout.WEST);
            options.add(actions, BorderLayout.EAST);
            if (editable) {
                topContainer.add(options, BorderLayout.SOUTH);
            }

            this.mainPanel = new JPanel(new BorderLayout(6, 6)) {
                @Override
                public void doLayout() {
                    // Measure with Burp's current font and theme before BorderLayout sizes the toolbar.
                    int width = getWidth() - getInsets().left - getInsets().right;
                    int cellWidth = 0;
                    for (Component button : buttons.getComponents()) {
                        cellWidth = Math.max(cellWidth, button.getPreferredSize().width);
                    }
                    int available = width - discover.getPreferredSize().width - 6;
                    int columns = buttons.getComponentCount();
                    scopes.setRows(available >= columns * cellWidth + (columns - 1) * scopes.getHgap() ? 1 : 2);
                    boolean stack = width < autoApplyCheckBox.getPreferredSize().width + actions.getPreferredSize().width + 6;
                    BorderLayout layout = (BorderLayout) options.getLayout();
                    String position = stack ? BorderLayout.NORTH : BorderLayout.WEST;
                    if (!position.equals(layout.getConstraints(autoApplyCheckBox))) {
                        options.add(autoApplyCheckBox, position);
                    }
                    super.doLayout();
                }
            };
            mainPanel.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
            mainPanel.add(topContainer, BorderLayout.NORTH);

            // Center SplitPane: Left = checklist of items in request, Right = Raw HTTP request editor
            this.tableModel = new CandidateTableModel(editable);
            JTable table = new JTable(tableModel);
            table.getColumnModel().getColumn(0).setMaxWidth(65);
            table.getColumnModel().getColumn(1).setPreferredWidth(110);
            table.getColumnModel().getColumn(2).setPreferredWidth(160);
            table.getColumnModel().getColumn(3).setPreferredWidth(260);

            this.rawPreviewEditor = api.userInterface().createRawEditor(
                    editable ? new EditorOptions[0] : new EditorOptions[]{EditorOptions.READ_ONLY});

            JSplitPane splitPane = new JSplitPane(
                    JSplitPane.HORIZONTAL_SPLIT,
                    new JScrollPane(table),
                    rawPreviewEditor.uiComponent());
            splitPane.setResizeWeight(0.45);
            mainPanel.add(splitPane, BorderLayout.CENTER);

            // Bottom status bar
            this.statusLabel = SafeRendering.plainText(new JLabel(
                    "Discovery replays this request. Only use it if safe to repeat."));
            mainPanel.add(statusLabel, BorderLayout.SOUTH);

            api.userInterface().applyThemeToComponent(mainPanel);

            // Installed after theming so the plain-text renderers are the ones left in place.
            SafeRendering.harden(table);
            SafeRendering.harden(profileCombo);

            // Sync with ProfileStore changes using a weak reference so closed Repeater tabs are GC'd cleanly
            profileStore.addWeakListener(profileListener);
            refreshProfileCombo();
        }

        private void refreshProfileCombo() {
            updatingCombo = true;
            try {
                profileComboModel.removeAllElements();
                List<MinimizationProfile> profiles = profileStore.getProfiles();
                for (MinimizationProfile p : profiles) {
                    profileComboModel.addElement(p);
                }
                MinimizationProfile active = profileStore.getActiveProfile();
                if (active != null) {
                    profileComboModel.setSelectedItem(active);
                }
                updateProfileControls();
            } finally {
                updatingCombo = false;
            }
        }

        private JButton toolbarButton(String text, String description) {
            JButton button = new JButton(text);
            button.setMargin(new Insets(2, 6, 2, 6));
            button.setToolTipText(description);
            button.getAccessibleContext().setAccessibleDescription(description);
            return button;
        }

        private void updateProfileControls() {
            boolean selected = profileCombo.getSelectedItem() != null;
            profileRow.setVisible(editable && selected);
            minimizeButton.setEnabled(selected && currentEditorRequest != null);
        }

        private void applySelectedProfile() {
            MinimizationProfile selected = (MinimizationProfile) profileCombo.getSelectedItem();
            HttpRequest base = getLatestRequestFromEditor();
            if (selected == null || base == null || !editable) {
                return;
            }
            HttpRequest minimized;
            try {
                minimized = RequestMutator.applyProfile(base, selected, config);
            } catch (RuntimeException e) {
                statusLabel.setText("Could not apply profile: " + e);
                return;
            }
            rememberBackup(base);
            showProducedRequest(minimized);
            statusLabel.setText("Applied profile '" + selected.getName() + "' (" + selected.getShortSummary() + ").");
        }

        private void restoreBackupRequest() {
            if (backupOriginalRequest != null && editable) {
                HttpRequest original = backupOriginalRequest;
                backupOriginalRequest = null;
                restoreButton.setEnabled(false);
                produce(original);
                statusLabel.setText("Restored original pre-minimized request.");
            }
        }

        private void applyCheckedTableItems() {
            HttpRequest base = getLatestRequestFromEditor();
            if (base == null || !editable) {
                return;
            }
            HttpRequest mutated;
            int keptCount;
            int totalCount;
            try {
                // Re-read the request in case it was edited by hand since the checklist was built,
                // and drop exactly those items the user unchecked that are still present.
                Set<RemovableItem> unchecked = tableModel.getUncheckedItems();
                RequestMutator.Prepared prepared = RequestMutator.prepare(base, MinimizationTarget.ALL, config);
                Set<RemovableItem> kept = new LinkedHashSet<>(prepared.candidates());
                kept.removeAll(unchecked);
                keptCount = prepared.effective(kept).size();
                totalCount = prepared.candidates().size();
                mutated = prepared.build(kept);
            } catch (RuntimeException e) {
                statusLabel.setText("Could not apply selection: " + e);
                return;
            }
            rememberBackup(base);
            showProducedRequest(mutated);
            statusLabel.setText("Applied manual item selection (" + keptCount + " / " + totalCount + " items kept).");
        }

        private void runDiscovery(MinimizationTarget target) {
            HttpRequest base = getLatestRequestFromEditor();
            if (base == null) {
                return;
            }
            final int generationAtStart = requestGeneration;
            final byte[] contentsAtStart = editable ? editorBytes() : null;
            statusLabel.setText("Queued discovery for " + target.itemNoun() + "...");
            jobManager.startJob(base, null, target, result -> {
                if (generationAtStart != requestGeneration) {
                    return; // this tab is showing a different request now
                }
                if (result.profile() != null) {
                    statusLabel.setText("Saved profile '" + result.profile().getName() + "' — kept "
                            + result.requiredItems().size() + "/" + result.allCandidates().size()
                            + " items in " + result.requestsSent() + " requests (" + result.rounds() + " rounds).");
                    if (editable && autoApplyCheckBox.isSelected() && result.minimizedRequest() != null) {
                        if (contentsAtStart == null || !Arrays.equals(contentsAtStart, editorBytes())) {
                            statusLabel.setText("Edits kept. Profile saved without applying it.");
                            return;
                        }
                        rememberBackup(base);
                        showProducedRequest(result.minimizedRequest());
                    }
                } else if (result.errorMessage() != null) {
                    statusLabel.setText("Failed: " + result.errorMessage());
                } else if (result.cancelled()) {
                    statusLabel.setText("Cancelled after " + result.requestsSent() + " requests.");
                }
            });
        }

        /** Keeps the first pre-minimization request so "Restore" can bring it back. */
        private void rememberBackup(HttpRequest beforeChange) {
            if (backupOriginalRequest == null) {
                backupOriginalRequest = beforeChange;
            }
        }

        private void showProducedRequest(HttpRequest produced) {
            produce(produced);
            restoreButton.setEnabled(editable && backupOriginalRequest != null);
        }

        /** Shows a request this tab generated and marks the editor as modified so Burp picks it up. */
        private void produce(HttpRequest produced) {
            requestGeneration++;
            this.modified = true;
            this.lastProducedBytes = bytesOf(produced);
            showRequest(produced);
        }

        private HttpRequest getLatestRequestFromEditor() {
            try {
                if (currentEditorRequest != null && rawPreviewEditor.isModified()) {
                    ByteArray contents = rawPreviewEditor.getContents();
                    if (contents != null) {
                        return currentEditorRequest.httpService() != null
                                ? HttpRequest.httpRequest(currentEditorRequest.httpService(), contents)
                                : HttpRequest.httpRequest(contents);
                    }
                } else {
                    return currentEditorRequest;
                }
            } catch (RuntimeException ignored) {
                // Never run a command against the previous request when edited bytes cannot be read.
            }
            statusLabel.setText("Could not read the edited request. Check the raw request and try again.");
            return null;
        }

        private byte[] editorBytes() {
            try {
                return rawPreviewEditor.getContents().getBytes();
            } catch (RuntimeException e) {
                return null;
            }
        }

        private void showRequest(HttpRequest req) {
            this.currentEditorRequest = req;
            if (req != null) {
                this.rawPreviewEditor.setContents(req.toByteArray());
                List<RemovableItem> candidates;
                try {
                    candidates = RequestMutator.extractCandidates(req, MinimizationTarget.ALL, config);
                } catch (RuntimeException e) {
                    candidates = List.of();
                }
                this.tableModel.setItems(candidates);
            } else {
                this.rawPreviewEditor.setContents(ByteArray.byteArray(new byte[0]));
                this.tableModel.setItems(List.of());
            }
            updateProfileControls();
        }

        private byte[] bytesOf(HttpRequest request) {
            try {
                return request == null ? null : request.toByteArray().getBytes();
            } catch (RuntimeException e) {
                return null;
            }
        }

        @Override
        public HttpRequest getRequest() {
            HttpRequest latest = getLatestRequestFromEditor();
            return latest != null ? latest : currentEditorRequest;
        }

        @Override
        public void setRequestResponse(HttpRequestResponse requestResponse) {
            HttpRequest incoming = requestResponse != null ? requestResponse.request() : null;

            // After we minimize, Burp takes our request and later hands the very same bytes back.
            // That is still "our" request, so the undo state must survive it.
            byte[] incomingBytes = bytesOf(incoming);
            boolean isOurOwnOutput = incomingBytes != null && Arrays.equals(incomingBytes, lastProducedBytes)
                    && sameService(incoming, currentEditorRequest);
            if (!isOurOwnOutput) {
                backupOriginalRequest = null;
                lastProducedBytes = null;
                requestGeneration++;
            }

            this.modified = false;
            showRequest(incoming);
            this.restoreButton.setEnabled(editable && backupOriginalRequest != null);
        }

        private boolean sameService(HttpRequest a, HttpRequest b) {
            try {
                HttpService first = a.httpService();
                HttpService second = b.httpService();
                return first == second || (first != null && second != null
                        && first.port() == second.port() && first.secure() == second.secure()
                        && first.host().equalsIgnoreCase(second.host()));
            } catch (RuntimeException e) {
                return false;
            }
        }

        @Override
        public boolean isEnabledFor(HttpRequestResponse requestResponse) {
            return requestResponse != null && requestResponse.request() != null;
        }

        @Override
        public String caption() {
            return "BareMinimum";
        }

        @Override
        public Component uiComponent() {
            return mainPanel;
        }

        @Override
        public Selection selectedData() {
            return rawPreviewEditor.selection().orElse(null);
        }

        @Override
        public boolean isModified() {
            return modified || rawPreviewEditor.isModified();
        }
    }

    private static final class CandidateTableModel extends AbstractTableModel {
        private static final String[] COLUMNS = {"Keep", "Category", "Name", "Value"};
        private final boolean editable;
        private final List<RemovableItem> items = new ArrayList<>();
        private final List<Boolean> keptFlags = new ArrayList<>();

        CandidateTableModel(boolean editable) {
            this.editable = editable;
        }

        void setItems(List<RemovableItem> newItems) {
            items.clear();
            keptFlags.clear();
            for (RemovableItem item : newItems) {
                items.add(item);
                keptFlags.add(Boolean.TRUE);
            }
            fireTableDataChanged();
        }

        Set<RemovableItem> getUncheckedItems() {
            Set<RemovableItem> set = new LinkedHashSet<>();
            for (int i = 0; i < items.size(); i++) {
                if (!Boolean.TRUE.equals(keptFlags.get(i))) {
                    set.add(items.get(i));
                }
            }
            return set;
        }

        @Override
        public int getRowCount() {
            return items.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex == 0 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int rowIndex, int columnIndex) {
            return editable && columnIndex == 0;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            RemovableItem item = items.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> keptFlags.get(rowIndex);
                case 1 -> item.category().displayName();
                case 2 -> item.name();
                case 3 -> item.value();
                default -> "";
            };
        }

        @Override
        public void setValueAt(Object aValue, int rowIndex, int columnIndex) {
            if (columnIndex == 0 && aValue instanceof Boolean b && rowIndex < keptFlags.size()) {
                keptFlags.set(rowIndex, b);
                fireTableCellUpdated(rowIndex, columnIndex);
            }
        }
    }
}
