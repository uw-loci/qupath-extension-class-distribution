package qupath.ext.classdistribution.ui;

import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.value.ChangeListener;
import javafx.collections.FXCollections;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.util.StringConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import qupath.ext.classdistribution.core.ContributionCalculator;
import qupath.ext.classdistribution.core.HighlightEvaluator;
import qupath.ext.classdistribution.core.ProjectAnnotationCache;
import qupath.ext.classdistribution.core.ProjectAnnotationCache.FilterSummary;
import qupath.ext.classdistribution.preferences.ClassDistributionPreferences;
import qupath.fx.dialogs.Dialogs;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.objects.hierarchy.PathObjectHierarchy;
import qupath.lib.objects.hierarchy.events.PathObjectHierarchyListener;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.text.MessageFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;

/**
 * Single non-modal {@link Stage} that hosts the chart, the live listeners,
 * the dirty banner, and the project-poll plumbing.
 *
 * <p>Architecture (Phase 1 design, section 1):
 * <ul>
 *   <li>Owns the {@link ProjectAnnotationCache} (per-image rows) and the
 *       {@link ChartPane} (pure JavaFX).</li>
 *   <li>Listens to the open image's hierarchy and re-renders on
 *       annotation changes. Filters {@code event.isChanging()} per
 *       gated-classifier's pattern
 *       ({@code ClassifySubsetDialog.java}).</li>
 *   <li>Listens to {@code qupath.imageDataProperty()} and {@code
 *       qupath.projectProperty()}; on image switch, rebinds (does not
 *       close, contra gated-classifier).</li>
 *   <li>Single-instance: re-invoking the menu raises the existing window
 *       via {@link Stage#toFront()} rather than spawning a duplicate.</li>
 * </ul>
 *
 * @author Mike Nelson
 */
public final class ClassDistributionDialog {

    private static final Logger logger = LoggerFactory.getLogger(ClassDistributionDialog.class);

    private static final ResourceBundle resources =
            ResourceBundle.getBundle("qupath.ext.classdistribution.strings");

    /** Sentinel filter value meaning "include every cached image". */
    private static final ImageTypeFilter ALL_TYPES_FILTER =
            new ImageTypeFilter(null, resources.getString("imagetype.allTypes"));

    /** Sentinel filter value matching only UNSET / null image types. */
    private static final ImageTypeFilter UNSET_FILTER =
            new ImageTypeFilter(ImageData.ImageType.UNSET, resources.getString("imagetype.unset"));

    // Date + time in the timestamp so a long-running session that crosses
    // midnight (or multiple days) is unambiguous in screenshots and audit
    // notes (Phase 5 PI feedback). ISO-style is locale-neutral and ASCII.
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /**
     * Single-instance singleton. Static reference is cleared in
     * {@link #stage}'s {@code setOnHidden(...)} so a second invocation
     * after close opens a fresh dialog.
     */
    private static ClassDistributionDialog INSTANCE;

    private final QuPathGUI qupath;
    private final Stage stage;
    private final ProjectAnnotationCache cache = new ProjectAnnotationCache();

    private final ComboBox<ImageTypeFilter> typeCombo = new ComboBox<>();
    private final Button repollButton = new Button(resources.getString("label.repollProject"));
    private final Button cancelButton = new Button(resources.getString("label.repollCancel"));
    private final ProgressIndicator pollProgress = new ProgressIndicator();
    private final DirtyBanner dirtyBanner;
    private final ChartPane chartPane;
    private final ChartPane currentImageChartPane;
    private final Label currentImageHeader = new Label("");
    private final Label currentImageStatus = new Label("");
    private final TabPane tabPane = new TabPane();
    private final SplitPane sideBySidePane = new SplitPane();
    private final BorderPane centreWrap = new BorderPane();
    private VBox projectTabContent;
    private VBox currentImageTabContent;
    private final ProjectGridPane gridPane;
    private final AdvancedSection advanced;
    private final Label statusSummary = new Label("");
    private final Label statusLastPolled = new Label(resources.getString("status.lastPolledNever"));

    // Listener references kept so we can detach in setOnHidden.
    private PathObjectHierarchy boundHierarchy;
    private PathObjectHierarchyListener hierarchyListener;
    private ChangeListener<ImageData<BufferedImage>> imageDataListener;
    private ChangeListener<Project<BufferedImage>> projectListener;

    private final BooleanProperty pollInProgress = new SimpleBooleanProperty(false);
    /** The currently-running refresh task (for cancellation). Null when idle. */
    private Task<Void> currentTask;
    private final PollGate pollGate = new PollGate();

    private ClassDistributionDialog(QuPathGUI qupath) {
        this.qupath = qupath;
        this.stage = new Stage();
        this.dirtyBanner = new DirtyBanner(qupath, resources);
        this.chartPane = new ChartPane(resources);
        this.currentImageChartPane = new ChartPane(resources);
        this.gridPane = new ProjectGridPane(qupath, resources);
        this.advanced = new AdvancedSection(resources);
        configureStage();
    }

    /**
     * Opens the dialog, or raises the existing instance if one is already
     * showing. Safe to call from any thread.
     */
    public static void showDialog(QuPathGUI qupath) {
        if (qupath == null) {
            return;
        }
        Runnable run = () -> {
            if (INSTANCE != null && INSTANCE.stage.isShowing()) {
                INSTANCE.stage.toFront();
                INSTANCE.stage.requestFocus();
                return;
            }
            INSTANCE = new ClassDistributionDialog(qupath);
            INSTANCE.stage.show();
            // Wire post-show side effects (listeners, initial poll) once the
            // window is on screen so listener detach in setOnHidden runs
            // even if the user closes immediately.
            INSTANCE.attachListenersAfterShow();
            INSTANCE.startInitialPoll();
        };
        if (Platform.isFxApplicationThread()) {
            run.run();
        } else {
            Platform.runLater(run);
        }
    }

    // ------------------------------------------------------------------
    // Stage configuration
    // ------------------------------------------------------------------

    private void configureStage() {
        stage.setTitle(resources.getString("dialog.title"));
        stage.initOwner(qupath.getStage());
        stage.initModality(Modality.NONE);

        BorderPane root = new BorderPane();
        root.setStyle("-fx-background-color: -fx-base;");

        VBox header = new VBox(8);
        header.setPadding(new Insets(10, 12, 0, 12));
        header.getChildren().add(dirtyBanner);
        root.setTop(header);

        // Centre: tabbed OR side-by-side chart area. Each pane owns its own
        // header controls and chart; the shared Advanced section + status
        // bar live below. The two content VBoxes are reused -- on toggle
        // they are detached from one container and re-attached to the
        // other (a JavaFX node can only have one parent).
        tabPane.setSide(javafx.geometry.Side.TOP);
        tabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        sideBySidePane.setOrientation(javafx.geometry.Orientation.HORIZONTAL);

        projectTabContent = buildProjectTabContent();
        currentImageTabContent = buildCurrentImageTabContent();

        centreWrap.setPadding(new Insets(0, 12, 0, 12));
        applyDisplayMode(ClassDistributionPreferences.isSideBySide());
        root.setCenter(centreWrap);

        VBox bottom = new VBox(8);
        bottom.setPadding(new Insets(0, 12, 12, 12));
        bottom.getChildren().addAll(advanced, buildStatusBar());
        root.setBottom(bottom);

        Scene scene = new Scene(root);
        // Escape closes the dialog (UX checklist: same as Cancel; pattern
        // borrowed from channel-names-viewer ChannelLegendStage line 432-440).
        // Use an event filter so the stage gets the key press before any
        // focused control consumes it.
        scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.hide();
                e.consume();
            }
        });
        stage.setScene(scene);
        stage.setMinWidth(420);
        stage.setMinHeight(480);

        // Restore size + position from preferences.
        double width = clampDimension(ClassDistributionPreferences.getDialogWidth(), 420.0, 2400.0, 520.0);
        double height = clampDimension(ClassDistributionPreferences.getDialogHeight(), 480.0, 1800.0, 620.0);
        stage.setWidth(width);
        stage.setHeight(height);
        applyPersistedPosition();

        // Persist size + position on hide.
        stage.setOnHidden(e -> handleHidden());
    }

    /**
     * Builds the Project tab: image-type combo + refresh/cancel controls
     * stacked above the project chart, with a poll-progress overlay.
     */
    private VBox buildProjectTabContent() {
        Label sectionHeader = new Label(resources.getString("label.projectHeader"));
        sectionHeader.setStyle("-fx-font-weight: bold;");

        Label typeLabel = new Label(resources.getString("label.imageType"));
        typeLabel.setTooltip(new Tooltip(resources.getString("tooltip.imageType")));
        typeCombo.setMaxWidth(Double.MAX_VALUE);
        typeCombo.setTooltip(new Tooltip(resources.getString("tooltip.imageType")));
        typeCombo.setConverter(new StringConverter<ImageTypeFilter>() {
            @Override public String toString(ImageTypeFilter f) {
                return f == null ? "" : f.label();
            }
            @Override public ImageTypeFilter fromString(String s) {
                return null;
            }
        });
        rebuildTypeComboItems();
        typeCombo.valueProperty().addListener((obs, oldV, newV) -> {
            if (newV == null) {
                return;
            }
            ClassDistributionPreferences.setLastImageTypeFilter(newV.persistKey());
            renderProjectChart();
        });

        repollButton.setTooltip(new Tooltip(resources.getString("tooltip.repoll")));
        repollButton.setOnAction(e -> startProjectPoll());
        repollButton.disableProperty().bind(qupath.projectProperty().isNull().or(pollInProgress));

        // Cancel button: visible only while a refresh task is running.
        cancelButton.setTooltip(new Tooltip(resources.getString("tooltip.repollCancel")));
        cancelButton.setOnAction(e -> {
            if (currentTask != null) {
                currentTask.cancel();
            }
        });
        cancelButton.setVisible(false);
        cancelButton.setManaged(false);

        Region spacer = new Region();
        HBox.setHgrow(typeCombo, Priority.ALWAYS);

        HBox topRow = new HBox(8, typeLabel, typeCombo, spacer, repollButton, cancelButton);
        topRow.setAlignment(Pos.CENTER_LEFT);
        topRow.setPadding(new Insets(0, 8, 4, 8));

        VBox header = new VBox(4, sectionHeader, topRow);
        header.setPadding(new Insets(8, 0, 0, 0));

        StackPane chartHolder = new StackPane();
        chartPane.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(chartPane, Priority.ALWAYS);
        pollProgress.setMaxSize(64, 64);
        pollProgress.setVisible(false);
        pollProgress.setManaged(false);
        // Accessibility: ProgressIndicator carries no visible text label;
        // give screen readers something descriptive.
        pollProgress.setAccessibleText(resources.getString("label.repollProject"));
        chartHolder.getChildren().addAll(chartPane, pollProgress);
        StackPane.setAlignment(pollProgress, Pos.CENTER);

        VBox content = new VBox(4, header, chartHolder);
        VBox.setVgrow(chartHolder, Priority.ALWAYS);
        return content;
    }

    /**
     * Builds the Current Image tab: image-name header above a chart that
     * reflects only the open image's annotations. Empty when no image is
     * open.
     */
    private VBox buildCurrentImageTabContent() {
        currentImageHeader.setStyle("-fx-font-weight: bold;");
        currentImageStatus.setStyle("-fx-text-fill: -fx-text-base-color; -fx-opacity: 0.85;");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox topRow = new HBox(8, currentImageHeader, spacer, currentImageStatus);
        topRow.setAlignment(Pos.CENTER_LEFT);
        topRow.setPadding(new Insets(8, 8, 4, 8));

        currentImageChartPane.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(currentImageChartPane, Priority.ALWAYS);

        VBox content = new VBox(4, topRow, currentImageChartPane);
        return content;
    }

    private HBox buildStatusBar() {
        statusSummary.setMaxWidth(Double.MAX_VALUE);
        statusSummary.setTooltip(new Tooltip(resources.getString("tooltip.status.summary")));
        statusLastPolled.setTooltip(new Tooltip(resources.getString("tooltip.status.lastPolled")));
        Region spacer = new Region();
        HBox.setHgrow(statusSummary, Priority.ALWAYS);
        HBox row = new HBox(8, statusSummary, spacer, statusLastPolled);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(2, 4, 2, 4));
        row.setStyle("-fx-text-fill: -fx-text-base-color; -fx-opacity: 0.85;");
        return row;
    }

    private void applyPersistedPosition() {
        double x = ClassDistributionPreferences.getDialogX();
        double y = ClassDistributionPreferences.getDialogY();
        if (Double.isNaN(x) || Double.isNaN(y)) {
            return;
        }
        // Clamp into the union of currently-connected screens so a window
        // saved on a now-disconnected monitor still becomes visible.
        boolean inAnyScreen = false;
        for (var screen : Screen.getScreens()) {
            Rectangle2D b = screen.getVisualBounds();
            if (x >= b.getMinX() - 50 && x <= b.getMaxX() - 50
                    && y >= b.getMinY() - 50 && y <= b.getMaxY() - 50) {
                inAnyScreen = true;
                break;
            }
        }
        if (inAnyScreen) {
            stage.setX(x);
            stage.setY(y);
        }
    }

    private static double clampDimension(double v, double min, double max, double fallback) {
        if (Double.isNaN(v) || v <= 0) {
            return fallback;
        }
        return Math.max(min, Math.min(max, v));
    }

    // ------------------------------------------------------------------
    // Listener lifecycle
    // ------------------------------------------------------------------

    private void attachListenersAfterShow() {
        // Image-data switch: rebind (do NOT close; design directive 2.1.5).
        imageDataListener = (obs, oldData, newData) -> Platform.runLater(() -> {
            if (!stage.isShowing()) {
                return;
            }
            rebindHierarchy(newData);
            renderChart();
        });
        qupath.imageDataProperty().addListener(imageDataListener);

        // Project change: clear cache, rebuild combo, re-poll.
        projectListener = (obs, oldP, newP) -> Platform.runLater(() -> {
            if (!stage.isShowing()) {
                return;
            }
            cache.clear();
            rebuildTypeComboItems();
            renderChart();
            if (newP != null) {
                startProjectPoll();
            }
        });
        qupath.projectProperty().addListener(projectListener);

        // Initial bind to the open image (if any).
        rebindHierarchy(qupath.getImageData());

        // Wire Advanced controls back into the chart.
        advanced.onPolylineWidthChanged(v -> {
            // Polyline width affects every cached row's contributions, so
            // we have to recompute the open image (cheap; uses the live
            // hierarchy) and warn that a re-poll is needed for the rest.
            recomputeOpenImage();
            renderChart();
        });
        advanced.onRatioChanged(r -> renderChart());
        advanced.onColorsChanged(colors -> renderChart());
        advanced.onShowLabelsChanged(v -> renderChart());
        advanced.onSideBySideChanged(this::applyDisplayMode);
    }

    /**
     * Swaps the centre between a {@link TabPane} (tabs) and a {@link SplitPane}
     * (horizontal split). The two content VBoxes are reused; only their
     * parent container changes. Re-renders both panes afterwards so any
     * placeholder text is up to date.
     */
    private void applyDisplayMode(boolean sideBySide) {
        // Detach from whichever container currently holds the content.
        // Clearing the tabs detaches the per-tab content; the SplitPane is
        // cleared in parallel. gridPane has no separate home in side-by-side
        // mode (only accessible in tabbed mode).
        tabPane.getTabs().clear();
        sideBySidePane.getItems().clear();

        if (sideBySide) {
            sideBySidePane.getItems().setAll(projectTabContent, currentImageTabContent);
            sideBySidePane.setDividerPositions(0.5);
            centreWrap.setCenter(sideBySidePane);
        } else {
            Tab projectTab = new Tab(resources.getString("tab.project"), projectTabContent);
            Tab currentImageTab = new Tab(resources.getString("tab.currentImage"), currentImageTabContent);
            Tab allImagesTab = new Tab(resources.getString("tab.allImages"), gridPane);
            projectTab.setClosable(false);
            currentImageTab.setClosable(false);
            allImagesTab.setClosable(false);
            tabPane.getTabs().setAll(projectTab, currentImageTab, allImagesTab);
            centreWrap.setCenter(tabPane);
        }
        renderChart();
    }

    private void rebindHierarchy(ImageData<BufferedImage> imageData) {
        // Detach from the old hierarchy first.
        if (boundHierarchy != null && hierarchyListener != null) {
            try {
                boundHierarchy.removeListener(hierarchyListener);
            } catch (Exception ignored) {
                // best-effort detach
            }
        }
        boundHierarchy = null;

        if (imageData == null) {
            dirtyBanner.refresh(null);
            recomputeOpenImage();
            return;
        }
        PathObjectHierarchy hierarchy = imageData.getHierarchy();
        if (hierarchy == null) {
            dirtyBanner.refresh(imageData);
            recomputeOpenImage();
            return;
        }
        hierarchyListener = event -> {
            if (event != null && event.isChanging()) {
                return;
            }
            Platform.runLater(() -> {
                if (!stage.isShowing()) {
                    return;
                }
                try {
                    recomputeOpenImage();
                    renderChart();
                    dirtyBanner.refresh(qupath.getImageData());
                } catch (Exception e) {
                    logger.warn("Live update failed: {}", e.toString());
                    chartPane.showPlaceholder(resources.getString("empty.liveUpdateFailed"));
                }
            });
        };
        hierarchy.addListener(hierarchyListener);
        boundHierarchy = hierarchy;
        dirtyBanner.refresh(imageData);
        recomputeOpenImage();
    }

    private void handleHidden() {
        // Stop a running poll; nothing is restarted for a closed window.
        pollGate.reset();
        if (currentTask != null) {
            currentTask.cancel();
        }
        // Detach all listeners.
        if (boundHierarchy != null && hierarchyListener != null) {
            try {
                boundHierarchy.removeListener(hierarchyListener);
            } catch (Exception ignored) {
                // best-effort detach
            }
        }
        boundHierarchy = null;
        hierarchyListener = null;
        if (imageDataListener != null) {
            qupath.imageDataProperty().removeListener(imageDataListener);
            imageDataListener = null;
        }
        if (projectListener != null) {
            qupath.projectProperty().removeListener(projectListener);
            projectListener = null;
        }
        // Persist position + size.
        ClassDistributionPreferences.setDialogX(stage.getX());
        ClassDistributionPreferences.setDialogY(stage.getY());
        ClassDistributionPreferences.setDialogWidth(stage.getWidth());
        ClassDistributionPreferences.setDialogHeight(stage.getHeight());
        // Clear singleton so a fresh instance opens next time.
        if (INSTANCE == this) {
            INSTANCE = null;
        }
        dirtyBanner.clear();
    }

    // ------------------------------------------------------------------
    // Polling
    // ------------------------------------------------------------------

    private void startInitialPoll() {
        // Render whatever is currently in the (empty) cache, then kick a poll.
        renderChart();
        if (qupath.getProject() != null) {
            startProjectPoll();
        }
    }

    private void startProjectPoll() {
        if (!pollGate.requestStart()) {
            // A poll of another project is running: stop it; finishPoll starts the new one.
            if (currentTask != null) {
                currentTask.cancel();
            }
            return;
        }
        Project<BufferedImage> project = qupath.getProject();
        if (project == null) {
            pollGate.reset();
            return;
        }
        pollInProgress.set(true);
        cancelButton.setVisible(true);
        cancelButton.setManaged(true);
        pollProgress.setVisible(true);
        pollProgress.setManaged(true);
        pollProgress.setProgress(0);
        chartPane.setBusy(true);

        int polylineWidth = advanced.getPolylineWidthPx();
        int total = project.getImageList().size();
        // NOTE: status / progress strings use printf-style placeholders
        // (%d, %s) and are formatted via String.format. Only
        // empty.noMatchingImages uses MessageFormat ({0}) syntax.
        repollButton.setText(String.format(resources.getString("label.repollProgress"), 0, total));

        final Task<Void> task = new Task<>() {
            @Override
            protected Void call() {
                cache.repollAll(project, polylineWidth, progress -> {
                    int processed = (int) Math.round(progress * total);
                    Platform.runLater(() -> {
                        pollProgress.setProgress(progress);
                        if (!isCancelled()) {
                            repollButton.setText(String.format(
                                    resources.getString("label.repollProgress"),
                                    processed, total));
                        }
                    });
                }, this::isCancelled);
                return null;
            }
        };
        currentTask = task;
        task.setOnSucceeded(e -> {
            finishPoll(true);
            // Recompute the open image's row from its live hierarchy
            // (the cache poll loaded the *saved* version from disk).
            recomputeOpenImage();
            statusLastPolled.setText(String.format(
                    resources.getString("status.lastPolledFormat"),
                    LocalDateTime.now().format(TIME_FORMAT)));
            // First poll: pick the user's persisted filter or compute a default.
            initialiseFilter();
            renderChart();
        });
        task.setOnCancelled(e -> {
            // Show a brief "cancelled" status before returning to idle. The
            // partial cache is left intact so the chart still reflects what
            // was loaded before the user pressed Cancel.
            if (finishPoll(false)) {
                return;
            }
            repollButton.setText(resources.getString("label.repollCancelled"));
            recomputeOpenImage();
            renderChart();
            // Reset the button label after a short delay so the user sees
            // the cancelled state but the dialog returns to idle.
            javafx.animation.PauseTransition pause =
                    new javafx.animation.PauseTransition(javafx.util.Duration.seconds(2));
            pause.setOnFinished(ev -> repollButton.setText(
                    resources.getString("label.repollProject")));
            pause.play();
        });
        task.setOnFailed(e -> {
            finishPoll(false);
            Throwable err = task.getException();
            logger.error("Project refresh failed", err);
            Dialogs.showErrorNotification(
                    resources.getString("notify.repollFailedTitle"),
                    resources.getString("notify.repollFailedBody"));
        });

        Thread t = new Thread(task, "ClassDistribution-Refresh");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Returns the window to idle after a poll, and starts the poll that was asked for while
     * it ran (a project switch).
     *
     * @param ok whether the poll ran to its end
     * @return true when a new poll is about to start
     */
    private boolean finishPoll(boolean ok) {
        boolean restart = pollGate.finished() && stage.isShowing();
        if (restart) {
            Platform.runLater(this::startProjectPoll);
        }
        pollInProgress.set(false);
        currentTask = null;
        repollButton.setText(resources.getString("label.repollProject"));
        cancelButton.setVisible(false);
        cancelButton.setManaged(false);
        pollProgress.setVisible(false);
        pollProgress.setManaged(false);
        chartPane.setBusy(false);
        rebuildTypeComboItems();
        return restart;
    }

    // ------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------

    private void recomputeOpenImage() {
        ImageData<BufferedImage> data = qupath.getImageData();
        if (data == null) {
            return;
        }
        Project<BufferedImage> project = qupath.getProject();
        ProjectImageEntry<BufferedImage> entry = project == null ? null : project.getEntry(data);
        cache.updateOpen(entry, data.getImageType(), data.getHierarchy(),
                advanced.getPolylineWidthPx());
    }

    /**
     * Renders all three tabs. Cheap; renders are O(classes) and
     * O(images) respectively once the cache has been polled.
     */
    private void renderChart() {
        renderProjectChart();
        renderCurrentImageChart();
        renderGrid();
    }

    private void renderGrid() {
        Project<BufferedImage> project = qupath.getProject();
        var cacheRows = cache.entriesInProjectOrder(project);
        java.util.List<ProjectGridPane.RowEntry> rows = new java.util.ArrayList<>();
        for (var e : cacheRows) {
            rows.add(ProjectGridPane.rowFor(e.getKey(), e.getValue().contributions()));
        }
        ImageData<BufferedImage> data = qupath.getImageData();
        ProjectImageEntry<BufferedImage> currentlyOpen =
                (project == null || data == null) ? null : project.getEntry(data);
        // Annotation dialog: no per-row post-processing.
        gridPane.refresh(rows, currentlyOpen, java.util.function.UnaryOperator.identity());
    }

    private void renderProjectChart() {
        if (qupath.getProject() == null && qupath.getImageData() == null) {
            chartPane.showPlaceholder(resources.getString("empty.noProject"));
            statusSummary.setText("");
            return;
        }
        ImageTypeFilter filter = typeCombo.getValue();
        if (filter == null) {
            filter = ALL_TYPES_FILTER;
        }

        FilterSummary summary = cache.summarize(filter.imageType());
        if (summary.imageCount() == 0 && filter != ALL_TYPES_FILTER) {
            // empty.noMatchingImages uses {0} -> MessageFormat.
            chartPane.showPlaceholder(MessageFormat.format(
                    resources.getString("empty.noMatchingImages"), filter.label()));
            statusSummary.setText(String.format(
                    resources.getString("status.summaryFormat"), 0, 0));
            return;
        }
        if (summary.contributions().isEmpty() || sumContribution(summary.contributions()) <= 0.0) {
            chartPane.showPlaceholder(resources.getString("empty.noAnnotations"));
            statusSummary.setText(String.format(
                    resources.getString("status.summaryFormat"),
                    summary.annotationCount(), summary.imageCount()));
            return;
        }
        var evaluation = HighlightEvaluator.evaluate(summary.contributions(),
                advanced.getHighlightRatio());
        chartPane.refresh(summary.contributions(), evaluation,
                advanced.isShowSliceLabels(),
                advanced.getOverColorHex(),
                advanced.getUnderColorHex());
        statusSummary.setText(String.format(
                resources.getString("status.summaryFormat"),
                summary.annotationCount(), summary.imageCount()));
    }

    /**
     * Renders the Current Image tab from the live hierarchy of whatever
     * image is open. Bypasses the project cache so it works whether or
     * not the open image is part of a QuPath project.
     */
    private void renderCurrentImageChart() {
        ImageData<BufferedImage> data = qupath.getImageData();
        if (data == null) {
            currentImageHeader.setText(resources.getString("label.currentImageNoneOpen"));
            currentImageStatus.setText("");
            currentImageChartPane.showPlaceholder(resources.getString("empty.noOpenImage"));
            return;
        }
        PathObjectHierarchy hierarchy = data.getHierarchy();
        String name = imageDisplayName(data);
        currentImageHeader.setText(String.format(
                resources.getString("label.currentImageHeader"), name));

        if (hierarchy == null) {
            currentImageStatus.setText("");
            currentImageChartPane.showPlaceholder(resources.getString("empty.noAnnotationsCurrent"));
            return;
        }
        Map<ContributionCalculator.ClassKey, ContributionCalculator.ClassSummary> contribs =
                ContributionCalculator.aggregate(
                        hierarchy.getAnnotationObjects(),
                        advanced.getPolylineWidthPx());
        int annotationCount = 0;
        for (var s : contribs.values()) {
            annotationCount += s.count();
        }
        currentImageStatus.setText(String.format(
                resources.getString("status.currentImageFormat"), annotationCount));

        if (contribs.isEmpty() || sumContribution(contribs) <= 0.0) {
            currentImageChartPane.showPlaceholder(resources.getString("empty.noAnnotationsCurrent"));
            return;
        }

        // Add a zero-contribution placeholder for every project class the
        // open image has none of. HighlightEvaluator detects the (0, 0)
        // pair and flags them Highlight.MISSING; ChartPane renders them
        // legend-only with the yellow MISSING marker.
        var projectSummary = cache.summarize(null);
        for (var projKey : projectSummary.contributions().keySet()) {
            if (!contribs.containsKey(projKey)) {
                contribs.put(projKey, new ContributionCalculator.ClassSummary(0.0, 0));
            }
        }
        var evaluation = HighlightEvaluator.evaluate(contribs, advanced.getHighlightRatio());
        currentImageChartPane.refresh(contribs, evaluation,
                advanced.isShowSliceLabels(),
                advanced.getOverColorHex(),
                advanced.getUnderColorHex());
    }

    /**
     * Best-effort display name for an open image: project-entry name if
     * present, else the server display name, else "(open image)".
     */
    private String imageDisplayName(ImageData<BufferedImage> data) {
        Project<BufferedImage> project = qupath.getProject();
        ProjectImageEntry<BufferedImage> entry = project == null ? null : project.getEntry(data);
        if (entry != null) {
            String n = entry.getImageName();
            if (n != null && !n.isBlank()) {
                return n;
            }
        }
        try {
            String n = data.getServer().getMetadata().getName();
            if (n != null && !n.isBlank()) {
                return n;
            }
        } catch (Exception ignored) {
            // Fall through.
        }
        return resources.getString("label.currentImageUnnamed");
    }

    private static double sumContribution(
            Map<ContributionCalculator.ClassKey, ContributionCalculator.ClassSummary> map) {
        double t = 0;
        for (var s : map.values()) {
            t += s.total();
        }
        return t;
    }

    // ------------------------------------------------------------------
    // ImageType combo
    // ------------------------------------------------------------------

    private void rebuildTypeComboItems() {
        ImageTypeFilter previous = typeCombo.getValue();
        List<ImageTypeFilter> items = new ArrayList<>();
        items.add(ALL_TYPES_FILTER);
        Map<ImageData.ImageType, Integer> counts = cache.typeCounts();
        // Always offer every QuPath enum value so the user can pre-select
        // a type before the cache has any rows of that type.
        for (ImageData.ImageType t : ImageData.ImageType.values()) {
            if (t == ImageData.ImageType.UNSET) {
                continue;
            }
            int n = counts.getOrDefault(t, 0);
            String suffix = n > 0 ? " (" + n + ")" : "";
            items.add(new ImageTypeFilter(t, prettyTypeName(t) + suffix));
        }
        items.add(UNSET_FILTER);
        typeCombo.setItems(FXCollections.observableArrayList(items));
        // Restore previous selection by persistKey if possible.
        if (previous != null) {
            for (ImageTypeFilter f : items) {
                if (java.util.Objects.equals(f.persistKey(), previous.persistKey())) {
                    typeCombo.getSelectionModel().select(f);
                    return;
                }
            }
        }
        typeCombo.getSelectionModel().select(ALL_TYPES_FILTER);
    }

    /**
     * Picks the dialog's initial filter after the first project poll
     * completes. Order of preference:
     * <ol>
     *   <li>The user's persisted last filter (if it still matches a row).</li>
     *   <li>The currently open image's type (never UNSET as auto-default).</li>
     *   <li>The most common non-UNSET type in the cache.</li>
     *   <li>"All types".</li>
     * </ol>
     */
    private void initialiseFilter() {
        String persisted = ClassDistributionPreferences.getLastImageTypeFilter();
        ImageTypeFilter chosen = null;
        if (persisted != null && !persisted.isEmpty()) {
            for (ImageTypeFilter f : typeCombo.getItems()) {
                if (persisted.equals(f.persistKey())) {
                    chosen = f;
                    break;
                }
            }
        }
        if (chosen == null) {
            ImageData<BufferedImage> data = qupath.getImageData();
            ImageData.ImageType openType = data == null ? null : data.getImageType();
            if (openType != null && openType != ImageData.ImageType.UNSET) {
                chosen = findFilterFor(openType);
            }
        }
        if (chosen == null) {
            ImageData.ImageType common = cache.mostCommonNonUnsetType();
            if (common != null) {
                chosen = findFilterFor(common);
            }
        }
        if (chosen == null) {
            chosen = ALL_TYPES_FILTER;
        }
        typeCombo.getSelectionModel().select(chosen);
    }

    private ImageTypeFilter findFilterFor(ImageData.ImageType t) {
        for (ImageTypeFilter f : typeCombo.getItems()) {
            if (f.imageType() == t) {
                return f;
            }
        }
        return null;
    }

    /**
     * Prettier label for a {@link ImageData.ImageType} enum value
     * (replaces underscores with spaces, title-cases tokens).
     */
    private static String prettyTypeName(ImageData.ImageType t) {
        if (t == null) {
            return "";
        }
        String raw = t.name();
        StringBuilder sb = new StringBuilder(raw.length());
        for (String token : raw.split("_")) {
            if (token.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(token.charAt(0));
            if (token.length() > 1) {
                sb.append(token.substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Filter value type
    // ------------------------------------------------------------------

    /**
     * One entry in the ImageType ComboBox. {@code imageType == null} means
     * "All types"; {@code imageType == UNSET} means the explicit Unset
     * bucket.
     */
    static final class ImageTypeFilter {
        private final ImageData.ImageType imageType;
        private final String label;

        ImageTypeFilter(ImageData.ImageType imageType, String label) {
            this.imageType = imageType;
            this.label = label == null ? "" : label;
        }

        ImageData.ImageType imageType() {
            return imageType;
        }

        String label() {
            return label;
        }

        /**
         * String key that survives across sessions. Empty for "all types"
         * (matches the empty-string default of
         * {@link ClassDistributionPreferences#getLastImageTypeFilter()}).
         */
        String persistKey() {
            return imageType == null ? "" : imageType.name();
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ImageTypeFilter other)) return false;
            return java.util.Objects.equals(imageType, other.imageType);
        }

        @Override
        public int hashCode() {
            return imageType == null ? 0 : imageType.hashCode();
        }

        @Override
        public String toString() {
            return label;
        }
    }
}
