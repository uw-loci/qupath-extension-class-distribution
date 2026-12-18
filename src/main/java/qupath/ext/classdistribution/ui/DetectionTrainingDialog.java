package qupath.ext.classdistribution.ui;

import javafx.animation.PauseTransition;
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
import javafx.util.Duration;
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
import qupath.ext.classdistribution.core.DetectionLabelCalculator;
import qupath.ext.classdistribution.core.DetectionTrainingCache;
import qupath.ext.classdistribution.core.DetectionTrainingCache.FilterSummary;
import qupath.ext.classdistribution.core.HighlightEvaluator;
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
 * Sister of {@link ClassDistributionDialog}, but the chart is driven by
 * how many DETECTIONS each class would label given the current set of
 * training annotations (area annotations enclosing detections, or
 * point annotations dropped on individual detections). Mirrors the
 * exact labeling logic in QuPath's Object Classifier command -- see
 * {@link DetectionLabelCalculator}.
 *
 * <p>Layout mirrors {@link ClassDistributionDialog}: Project + Current
 * Image either as tabs or side-by-side, shared Advanced section, shared
 * project status bar. The polyline-width control is hidden in this
 * dialog's Advanced section because polylines are not a labeling
 * mechanism for detections.
 *
 * @author Mike Nelson
 */
public final class DetectionTrainingDialog {

    private static final Logger logger = LoggerFactory.getLogger(DetectionTrainingDialog.class);

    private static final ResourceBundle resources =
            ResourceBundle.getBundle("qupath.ext.classdistribution.strings");

    private static final ClassDistributionDialog.ImageTypeFilter ALL_TYPES_FILTER =
            new ClassDistributionDialog.ImageTypeFilter(null,
                    resources.getString("imagetype.allTypes"));

    private static final ClassDistributionDialog.ImageTypeFilter UNSET_FILTER =
            new ClassDistributionDialog.ImageTypeFilter(ImageData.ImageType.UNSET,
                    resources.getString("imagetype.unset"));

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static DetectionTrainingDialog INSTANCE;

    private final QuPathGUI qupath;
    private final Stage stage;
    private final DetectionTrainingCache cache = new DetectionTrainingCache();

    private final ComboBox<ClassDistributionDialog.ImageTypeFilter> typeCombo = new ComboBox<>();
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

    private PathObjectHierarchy boundHierarchy;
    private PathObjectHierarchyListener hierarchyListener;

    // Live open-image updates. DetectionLabelCalculator.aggregate walks every
    // training annotation against every detection inside it, so on a hierarchy
    // with hundreds of thousands of detections it is far too slow to run inline
    // on the FX thread - and the hierarchy listener that triggers it fires
    // repeatedly during cell detection and classifier runs, which is exactly
    // when the hierarchy is largest. Requests are coalesced by a debounce, the
    // aggregate runs on a background thread, and a generation counter drops a
    // superseded result instead of letting it overwrite a newer one.
    private static final long LIVE_UPDATE_DEBOUNCE_MS = 250;
    private final PauseTransition liveUpdateDebounce =
            new PauseTransition(Duration.millis(LIVE_UPDATE_DEBOUNCE_MS));
    private final java.util.concurrent.atomic.AtomicLong liveUpdateGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private java.util.concurrent.ExecutorService liveUpdateExecutor;
    /**
     * Last aggregate computed for the open image. Held so the cache row and the
     * current-image chart share one pass instead of each running their own.
     */
    private DetectionLabelCalculator.Result openImageResult;
    private ChangeListener<ImageData<BufferedImage>> imageDataListener;
    private ChangeListener<Project<BufferedImage>> projectListener;

    private final BooleanProperty pollInProgress = new SimpleBooleanProperty(false);
    private Task<Void> currentTask;
    private final PollGate pollGate = new PollGate();

    private DetectionTrainingDialog(QuPathGUI qupath) {
        this.qupath = qupath;
        this.stage = new Stage();
        this.dirtyBanner = new DirtyBanner(qupath, resources);
        this.chartPane = new ChartPane(resources);
        this.currentImageChartPane = new ChartPane(resources);
        this.gridPane = new ProjectGridPane(qupath, resources);
        // Hide polyline-width control (not a labeling mechanism for
        // detections), show split-multi-part checkbox (relevant to
        // detection labeling, matching QuPath's Distance-to-annotations 2D).
        this.advanced = new AdvancedSection(resources, false, true);
        configureStage();
    }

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
            INSTANCE = new DetectionTrainingDialog(qupath);
            INSTANCE.stage.show();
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
        stage.setTitle(resources.getString("dialog.titleDetections"));
        stage.initOwner(qupath.getStage());
        stage.initModality(Modality.NONE);

        BorderPane root = new BorderPane();
        root.setStyle("-fx-background-color: -fx-base;");

        VBox header = new VBox(8);
        header.setPadding(new Insets(10, 12, 0, 12));
        header.getChildren().add(dirtyBanner);
        root.setTop(header);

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
        scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                stage.hide();
                e.consume();
            }
        });
        stage.setScene(scene);
        stage.setMinWidth(420);
        stage.setMinHeight(480);

        double width = clampDimension(ClassDistributionPreferences.getDialogWidth(), 420.0, 2400.0, 520.0);
        double height = clampDimension(ClassDistributionPreferences.getDialogHeight(), 480.0, 1800.0, 620.0);
        stage.setWidth(width);
        stage.setHeight(height);
        applyPersistedPosition();

        liveUpdateDebounce.setOnFinished(e -> runLiveUpdate());
        liveUpdateExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "class-distribution-live-update");
            t.setDaemon(true);
            return t;
        });
        stage.setOnHidden(e -> handleHidden());
    }

    private VBox buildProjectTabContent() {
        Label sectionHeader = new Label(resources.getString("label.projectHeader"));
        sectionHeader.setStyle("-fx-font-weight: bold;");

        Label typeLabel = new Label(resources.getString("label.imageType"));
        typeLabel.setTooltip(new Tooltip(resources.getString("tooltip.imageType")));
        typeCombo.setMaxWidth(Double.MAX_VALUE);
        typeCombo.setTooltip(new Tooltip(resources.getString("tooltip.imageType")));
        typeCombo.setConverter(new StringConverter<>() {
            @Override public String toString(ClassDistributionDialog.ImageTypeFilter f) {
                return f == null ? "" : f.label();
            }
            @Override public ClassDistributionDialog.ImageTypeFilter fromString(String s) {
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

        VBox headerBox = new VBox(4, sectionHeader, topRow);
        headerBox.setPadding(new Insets(8, 0, 0, 0));

        StackPane chartHolder = new StackPane();
        chartPane.setMaxWidth(Double.MAX_VALUE);
        VBox.setVgrow(chartPane, Priority.ALWAYS);
        pollProgress.setMaxSize(64, 64);
        pollProgress.setVisible(false);
        pollProgress.setManaged(false);
        pollProgress.setAccessibleText(resources.getString("label.repollProject"));
        chartHolder.getChildren().addAll(chartPane, pollProgress);
        StackPane.setAlignment(pollProgress, Pos.CENTER);

        VBox content = new VBox(4, headerBox, chartHolder);
        VBox.setVgrow(chartHolder, Priority.ALWAYS);
        return content;
    }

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
        imageDataListener = (obs, oldData, newData) -> Platform.runLater(() -> {
            if (!stage.isShowing()) {
                return;
            }
            rebindHierarchy(newData);
            renderChart();
        });
        qupath.imageDataProperty().addListener(imageDataListener);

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

        rebindHierarchy(qupath.getImageData());

        // Polyline width is not exposed in this dialog, but the listener is
        // still wired (no-op for detection labels).
        advanced.onPolylineWidthChanged(v -> {
            scheduleLiveUpdate();
            renderChart();
        });
        advanced.onRatioChanged(r -> renderChart());
        advanced.onColorsChanged(colors -> renderChart());
        advanced.onShowLabelsChanged(v -> renderChart());
        advanced.onSideBySideChanged(this::applyDisplayMode);
        // Split toggle is a pure post-aggregation re-key -- no re-poll needed.
        advanced.onSplitMultiPartChanged(v -> renderChart());
    }

    private void applyDisplayMode(boolean sideBySide) {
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
            scheduleLiveUpdate();
            return;
        }
        PathObjectHierarchy hierarchy = imageData.getHierarchy();
        if (hierarchy == null) {
            dirtyBanner.refresh(imageData);
            scheduleLiveUpdate();
            return;
        }
        hierarchyListener = event -> {
            if (event != null && event.isChanging()) {
                return;
            }
            // Hierarchy events arrive on the CALLING thread, which during a
            // classifier or detection run is a background thread - so hop to FX
            // before touching the debounce, then straight back off it.
            Platform.runLater(() -> {
                if (!stage.isShowing()) {
                    return;
                }
                scheduleLiveUpdate();
            });
        };
        hierarchy.addListener(hierarchyListener);
        boundHierarchy = hierarchy;
        dirtyBanner.refresh(imageData);
        scheduleLiveUpdate();
    }

    private void handleHidden() {
        // Stop a running poll; nothing is restarted for a closed window.
        pollGate.reset();
        if (currentTask != null) {
            currentTask.cancel();
        }
        liveUpdateDebounce.stop();
        // Bump the generation so an in-flight aggregate discards its result
        // instead of touching controls on a closed dialog.
        liveUpdateGeneration.incrementAndGet();
        if (liveUpdateExecutor != null) {
            liveUpdateExecutor.shutdownNow();
            liveUpdateExecutor = null;
        }
        openImageResult = null;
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
        ClassDistributionPreferences.setDialogX(stage.getX());
        ClassDistributionPreferences.setDialogY(stage.getY());
        ClassDistributionPreferences.setDialogWidth(stage.getWidth());
        ClassDistributionPreferences.setDialogHeight(stage.getHeight());
        if (INSTANCE == this) {
            INSTANCE = null;
        }
        dirtyBanner.clear();
    }

    // ------------------------------------------------------------------
    // Polling
    // ------------------------------------------------------------------

    private void startInitialPoll() {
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

        int total = project.getImageList().size();
        repollButton.setText(String.format(resources.getString("label.repollProgress"), 0, total));

        final Task<Void> task = new Task<>() {
            @Override
            protected Void call() {
                cache.repollAll(project, progress -> {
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
            scheduleLiveUpdate();
            statusLastPolled.setText(String.format(
                    resources.getString("status.lastPolledFormat"),
                    LocalDateTime.now().format(TIME_FORMAT)));
            initialiseFilter();
            renderChart();
        });
        task.setOnCancelled(e -> {
            if (finishPoll(false)) {
                return;
            }
            repollButton.setText(resources.getString("label.repollCancelled"));
            scheduleLiveUpdate();
            renderChart();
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

        Thread t = new Thread(task, "DetectionTraining-Refresh");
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

    /**
     * Ask for the open image's aggregate to be recomputed. Safe to call from any
     * listener: requests inside the debounce window collapse into one background
     * pass, so a burst of hierarchy events costs one aggregate, not one each.
     */
    private void scheduleLiveUpdate() {
        // Invalidate here as well as at submit time, so a result already in
        // flight cannot land after a newer request has been made.
        liveUpdateGeneration.incrementAndGet();
        liveUpdateDebounce.playFromStart();
    }

    private void runLiveUpdate() {
        ImageData<BufferedImage> data = qupath.getImageData();
        PathObjectHierarchy hierarchy = data == null ? null : data.getHierarchy();
        if (hierarchy == null) {
            openImageResult = null;
            renderChart();
            return;
        }
        Project<BufferedImage> project = qupath.getProject();
        final ProjectImageEntry<BufferedImage> entry =
                project == null ? null : project.getEntry(data);
        final ImageData.ImageType imageType = data.getImageType();
        final long generation = liveUpdateGeneration.incrementAndGet();

        java.util.concurrent.ExecutorService executor = liveUpdateExecutor;
        if (executor == null || executor.isShutdown()) {
            return;
        }
        executor.submit(() -> {
            DetectionLabelCalculator.Result result;
            try {
                result = DetectionLabelCalculator.aggregate(hierarchy);
            } catch (Exception e) {
                logger.warn("Live update failed: {}", e.toString());
                result = null;
            }
            final DetectionLabelCalculator.Result finalResult = result;
            Platform.runLater(() -> {
                if (generation != liveUpdateGeneration.get() || !stage.isShowing()) {
                    return;
                }
                openImageResult = finalResult;
                if (finalResult == null) {
                    chartPane.showPlaceholder(resources.getString("empty.liveUpdateFailed"));
                    return;
                }
                cache.updateOpen(entry, imageType, finalResult);
                renderChart();
                dirtyBanner.refresh(qupath.getImageData());
            });
        });
    }

    private void renderChart() {
        renderProjectChart();
        renderCurrentImageChart();
        renderGrid();
    }

    private void renderGrid() {
        Project<BufferedImage> project = qupath.getProject();
        var cacheRows = cache.entriesInProjectOrder(project);
        boolean split = advanced.isSplitMultiPart();
        java.util.List<ProjectGridPane.RowEntry> rows = new java.util.ArrayList<>();
        for (var e : cacheRows) {
            rows.add(ProjectGridPane.rowFor(e.getKey(), e.getValue().contributions()));
        }
        ImageData<BufferedImage> data = qupath.getImageData();
        ProjectImageEntry<BufferedImage> currentlyOpen =
                (project == null || data == null) ? null : project.getEntry(data);
        gridPane.refresh(rows, currentlyOpen,
                m -> DetectionLabelCalculator.applySplit(m, split));
    }

    private void renderProjectChart() {
        if (qupath.getProject() == null && qupath.getImageData() == null) {
            chartPane.showPlaceholder(resources.getString("empty.noProject"));
            statusSummary.setText("");
            return;
        }
        ClassDistributionDialog.ImageTypeFilter filter = typeCombo.getValue();
        if (filter == null) {
            filter = ALL_TYPES_FILTER;
        }

        FilterSummary summary = cache.summarize(filter.imageType());
        if (summary.imageCount() == 0 && filter != ALL_TYPES_FILTER) {
            chartPane.showPlaceholder(MessageFormat.format(
                    resources.getString("empty.noMatchingImages"), filter.label()));
            statusSummary.setText(String.format(
                    resources.getString("status.detectionsSummaryFormat"), 0, 0, 0));
            return;
        }
        var projectContribs = DetectionLabelCalculator.applySplit(
                summary.contributions(), advanced.isSplitMultiPart());
        if (projectContribs.isEmpty() || sumContribution(projectContribs) <= 0.0) {
            chartPane.showPlaceholder(resources.getString("empty.noDetectionLabels"));
            statusSummary.setText(String.format(
                    resources.getString("status.detectionsSummaryFormat"),
                    summary.distinctLabeledDetections(),
                    summary.trainingAnnotationCount(),
                    summary.imageCount()));
            return;
        }
        var evaluation = HighlightEvaluator.evaluate(projectContribs,
                advanced.getHighlightRatio());
        chartPane.refresh(projectContribs, evaluation,
                advanced.isShowSliceLabels(),
                advanced.getOverColorHex(),
                advanced.getUnderColorHex());
        statusSummary.setText(String.format(
                resources.getString("status.detectionsSummaryFormat"),
                summary.distinctLabeledDetections(),
                summary.trainingAnnotationCount(),
                summary.imageCount()));
    }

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
            currentImageChartPane.showPlaceholder(resources.getString("empty.noDetectionLabelsCurrent"));
            return;
        }
        // Reuse the aggregate computed by runLiveUpdate() rather than running a
        // second full pass here - this method is also reached from the ratio,
        // colour and label listeners, each of which would otherwise re-walk the
        // whole hierarchy on the FX thread for a display-only change.
        DetectionLabelCalculator.Result result = openImageResult;
        if (result == null) {
            currentImageStatus.setText("");
            currentImageChartPane.showPlaceholder(resources.getString("empty.noDetectionLabelsCurrent"));
            return;
        }
        currentImageStatus.setText(String.format(
                resources.getString("status.currentImageDetectionsFormat"),
                result.distinctLabeledDetections(),
                result.trainingAnnotationCount()));

        boolean split = advanced.isSplitMultiPart();
        var contribs = new java.util.LinkedHashMap<>(
                DetectionLabelCalculator.applySplit(result.perClass(), split));
        if (contribs.isEmpty() || sumContribution(contribs) <= 0.0) {
            currentImageChartPane.showPlaceholder(resources.getString("empty.noDetectionLabelsCurrent"));
            return;
        }

        // Inject MISSING placeholders for project classes the open image has
        // no labeled detections of. The project class set must also reflect
        // the split toggle so e.g. "CD4: CD8" expands to CD4 + CD8 when
        // split is on, matching what the project chart shows.
        var projectSummary = cache.summarize(null);
        var projectKeys = DetectionLabelCalculator.applySplit(
                projectSummary.contributions(), split).keySet();
        for (var projKey : projectKeys) {
            if (!contribs.containsKey(projKey)) {
                contribs.put(projKey,
                        new ContributionCalculator.ClassSummary(0.0, 0));
            }
        }

        var evaluation = HighlightEvaluator.evaluate(contribs, advanced.getHighlightRatio());
        currentImageChartPane.refresh(contribs, evaluation,
                advanced.isShowSliceLabels(),
                advanced.getOverColorHex(),
                advanced.getUnderColorHex());
    }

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
        ClassDistributionDialog.ImageTypeFilter previous = typeCombo.getValue();
        List<ClassDistributionDialog.ImageTypeFilter> items = new ArrayList<>();
        items.add(ALL_TYPES_FILTER);
        Map<ImageData.ImageType, Integer> counts = cache.typeCounts();
        for (ImageData.ImageType t : ImageData.ImageType.values()) {
            if (t == ImageData.ImageType.UNSET) {
                continue;
            }
            int n = counts.getOrDefault(t, 0);
            String suffix = n > 0 ? " (" + n + ")" : "";
            items.add(new ClassDistributionDialog.ImageTypeFilter(t,
                    prettyTypeName(t) + suffix));
        }
        items.add(UNSET_FILTER);
        typeCombo.setItems(FXCollections.observableArrayList(items));
        if (previous != null) {
            for (var f : items) {
                if (java.util.Objects.equals(f.persistKey(), previous.persistKey())) {
                    typeCombo.getSelectionModel().select(f);
                    return;
                }
            }
        }
        typeCombo.getSelectionModel().select(ALL_TYPES_FILTER);
    }

    private void initialiseFilter() {
        String persisted = ClassDistributionPreferences.getLastImageTypeFilter();
        ClassDistributionDialog.ImageTypeFilter chosen = null;
        if (persisted != null && !persisted.isEmpty()) {
            for (var f : typeCombo.getItems()) {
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

    private ClassDistributionDialog.ImageTypeFilter findFilterFor(ImageData.ImageType t) {
        for (var f : typeCombo.getItems()) {
            if (f.imageType() == t) {
                return f;
            }
        }
        return null;
    }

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
}
