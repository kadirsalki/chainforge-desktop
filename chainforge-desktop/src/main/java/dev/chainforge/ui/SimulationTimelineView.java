package dev.chainforge.ui;

import dev.chainforge.data.Repository;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Line;
import javafx.scene.shape.Polyline;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static dev.chainforge.ui.NetworkSupport.explorerTxUrl;
import static dev.chainforge.ui.NetworkSupport.recipientDisplay;
import static dev.chainforge.ui.ViewSupport.muted;
import static dev.chainforge.ui.ViewSupport.section;

final class SimulationTimelineView {
    private static final double LABEL_WIDTH = 138;
    private static final double PLOT_PADDING = 12;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS z")
            .withZone(ZoneId.systemDefault());

    enum Stage {
        STARTED("Submitting", "started", 10), BROADCAST("Broadcast accepted", "broadcast", 24),
        CONFIRMED("Confirmation observed", "confirmed", 38), FAILED("Failure observed", "failed", 38);

        final String label;
        final String style;
        final double y;

        Stage(String label, String style, double y) {
            this.label = label;
            this.style = style;
            this.y = y;
        }
    }

    record Event(Stage stage, Instant time) {
    }

    record Lane(List<Repository.TimedTransfer> outputs, List<Event> events) {
        Repository.Tx transaction() {
            return outputs.getFirst().transaction();
        }

        boolean waiting() {
            return switch (transaction().status().toUpperCase(Locale.ROOT)) {
                case "SUBMITTING", "PENDING", "SUBMITTED", "UNKNOWN" -> true;
                default -> false;
            };
        }
    }

    private final MainView app;
    private final VBox view = new VBox(8);
    private final VBox chart = new VBox();
    private final ScrollPane scroll = new ScrollPane(chart);
    private final Label empty = muted("");
    private final List<Plot> plots = new ArrayList<>();
    private final Timeline clock = new Timeline(new KeyFrame(javafx.util.Duration.seconds(1), event -> tick()));
    private Axis axis;
    private List<Repository.TimedTransfer> previous = List.of();
    private boolean previousBatch;
    private Instant start;
    private long spanMillis = 1000;

    SimulationTimelineView(MainView app) {
        this.app = app;
        clock.setCycleCount(Timeline.INDEFINITE);
        view.sceneProperty().addListener((observable, previousScene, scene) -> updateClock());
        view.getStyleClass().add("simulation-timeline");
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("timeline-scroll");
        FlowPane legend = new FlowPane(12, 6);
        for (Stage stage : Stage.values()) {
            Region dot = new Region();
            dot.getStyleClass().addAll("timeline-dot", "timeline-" + stage.style);
            HBox entry = new HBox(5, dot, muted(stage.label));
            entry.setAlignment(Pos.CENTER_LEFT);
            legend.getChildren().add(entry);
        }
        legend.getChildren().add(muted("– – Waiting / unresolved"));
        view.getChildren().addAll(section("TRANSACTION TIMELINE"), legend, empty, scroll);
        empty.setWrapText(true);
        showEmpty("Start or select a simulation to see transaction timing.");
    }

    VBox node() {
        return view;
    }

    void update(Repository.SimJob job, List<Repository.TimedTransfer> transfers) {
        if (job == null) {
            previous = List.of();
            showEmpty("Start or select a simulation to see transaction timing.");
            return;
        }
        boolean bitcoinBatch = job.config() != null && List.of(job.config().split(";")).contains("bitcoinBatch=true");
        if (previousBatch == bitcoinBatch && previous.equals(transfers) && scroll.isVisible()) {
            tick();
            return;
        }
        previous = List.copyOf(transfers);
        previousBatch = bitcoinBatch;
        List<Lane> lanes = lanes(transfers, bitcoinBatch);
        if (lanes.isEmpty()) {
            boolean legacy = transfers.stream().anyMatch(t -> !"PLANNED".equals(t.transaction().status()));
            showEmpty(legacy ? "Timing was not recorded for these transactions."
                    : "Timing appears when submission starts.");
            return;
        }

        start = lanes.stream().flatMap(l -> l.events().stream()).map(Event::time).min(Instant::compareTo).orElseThrow();
        double position = scroll.getVvalue();
        chart.getChildren().clear();
        plots.clear();
        axis = new Axis();
        Label elapsed = muted("Elapsed time");
        elapsed.setMinWidth(LABEL_WIDTH);
        HBox.setHgrow(axis, Priority.ALWAYS);
        HBox header = new HBox(8, elapsed, axis);
        header.setAlignment(Pos.CENTER_LEFT);
        chart.getChildren().add(header);
        int index = 0;
        for (Lane lane : lanes) {
            Plot plot = new Plot(lane);
            plots.add(plot);
            var tx = lane.transaction();
            String name = bitcoinBatch ? "BTC Batch · " + lane.outputs().size() + " outputs"
                    : "#" + (++index) + " · " + tx.asset();
            Button open = new Button(name + "\n" + statusLabel(tx, lane));
            open.getStyleClass().add("timeline-lane");
            open.setPrefWidth(LABEL_WIDTH);
            open.setMinWidth(LABEL_WIDTH);
            open.setOnAction(e -> showDetails(lane));
            HBox row = new HBox(8, open, plot);
            row.getStyleClass().add("timeline-row");
            row.setAlignment(Pos.CENTER_LEFT);
            HBox.setHgrow(plot, Priority.ALWAYS);
            chart.getChildren().add(row);
        }
        scroll.setPrefViewportHeight(28 + 48 * Math.min(5, lanes.size()));
        scroll.setVvalue(position);
        empty.setVisible(false);
        empty.setManaged(false);
        scroll.setVisible(true);
        scroll.setManaged(true);
        updateClock();
        tick();
    }

    private void showEmpty(String message) {
        chart.getChildren().clear();
        plots.clear();
        start = null;
        empty.setText(message);
        empty.setVisible(true);
        empty.setManaged(true);
        scroll.setVisible(false);
        scroll.setManaged(false);
        clock.stop();
    }

    private void updateClock() {
        if (view.getScene() != null && plots.stream().anyMatch(plot -> plot.lane.waiting())) clock.play();
        else clock.stop();
    }

    private void tick() {
        if (start == null || plots.isEmpty()) return;
        Instant now = Instant.now();
        Instant end = start;
        for (Plot plot : plots) {
            for (Event event : plot.lane.events()) if (event.time().isAfter(end)) end = event.time();
            if (plot.lane.waiting() && now.isAfter(end)) end = now;
        }
        spanMillis = Math.max(1000, Duration.between(start, end).toMillis());
        axis.requestLayout();
        for (Plot plot : plots) plot.requestLayout();
    }

    static List<Lane> lanes(List<Repository.TimedTransfer> transfers, boolean bitcoinBatch) {
        if (transfers.isEmpty()) return List.of();
        List<List<Repository.TimedTransfer>> groups = bitcoinBatch ? List.of(transfers)
                : transfers.stream().map(List::of).toList();
        var lanes = new ArrayList<Lane>();
        for (var group : groups) {
            var first = group.getFirst();
            var events = new ArrayList<Event>(3);
            addEvent(events, Stage.STARTED, first.submissionStartedAt());
            addEvent(events, Stage.BROADCAST, first.broadcastAt());
            String status = first.transaction().status();
            if ("FAILED".equalsIgnoreCase(status)) addEvent(events, Stage.FAILED, first.resolvedAt());
            else if ("CONFIRMED".equalsIgnoreCase(status) || "SUCCESS".equalsIgnoreCase(status))
                addEvent(events, Stage.CONFIRMED, first.resolvedAt());
            if (!events.isEmpty()) lanes.add(new Lane(List.copyOf(group), List.copyOf(events)));
        }
        return lanes;
    }

    private static void addEvent(List<Event> events, Stage stage, String timestamp) {
        if (timestamp != null) events.add(new Event(stage, Instant.parse(timestamp)));
    }

    private double x(double width, long elapsedMillis) {
        double plotWidth = Math.max(0, width - PLOT_PADDING * 2);
        return PLOT_PADDING + plotWidth * Math.max(0, Math.min(1.0, (double) elapsedMillis / spanMillis));
    }

    private double x(double width, Instant time) {
        return x(width, Duration.between(start, time).toMillis());
    }

    private static String statusLabel(Repository.Tx tx, Lane lane) {
        return switch (tx.status().toUpperCase(Locale.ROOT)) {
            case "SUBMITTING" -> lane.events().stream().anyMatch(e -> e.stage() == Stage.BROADCAST)
                    ? "Awaiting confirmation" : "Submitting";
            case "PENDING", "SUBMITTED" -> "Awaiting confirmation";
            case "CONFIRMED", "SUCCESS" -> "Confirmed";
            case "UNKNOWN" -> "Needs review";
            case "FAILED" -> "Failed";
            default -> tx.status();
        };
    }

    private void showDetails(Lane lane) {
        var tx = lane.transaction();
        Dialog<ButtonType> dialog = new Dialog<>();
        app.styleDialog(dialog);
        dialog.setTitle("Transaction details");
        dialog.setHeaderText(tx.network() + " · " + statusLabel(tx, lane));
        VBox details = new VBox(8);
        String hash = tx.hash();
        if (hash != null && !hash.isBlank()) {
            Label hashLabel = muted(hash);
            hashLabel.setWrapText(true);
            Button copy = new Button("Copy hash");
            copy.getStyleClass().add("secondary");
            copy.setOnAction(e -> app.copyToClipboard(hash, "Transaction hash copied."));
            Hyperlink explorer = new Hyperlink("Open in explorer");
            explorer.setOnAction(e -> app.openExplorer(explorerTxUrl(tx.network(), hash)));
            details.getChildren().addAll(hashLabel, new HBox(8, copy, explorer));
        }
        for (Event event : lane.events()) details.getChildren().add(muted(event.stage().label + " · " + TIME.format(event.time())));
        if (tx.fee() != null) details.getChildren().add(muted("Network fee · " + tx.fee()));
        if (tx.error() != null && !tx.error().isBlank()) {
            Label reason = muted(tx.error());
            reason.setWrapText(true);
            details.getChildren().add(reason);
        }
        ListView<String> outputs = new ListView<>();
        for (var output : lane.outputs()) {
            var row = output.transaction();
            outputs.getItems().add(row.amount() + " " + row.asset() + "   ·   " + recipientDisplay(row.to()));
        }
        outputs.setPrefHeight(Math.min(180, 32 + 26 * lane.outputs().size()));
        details.getChildren().addAll(section(lane.outputs().size() == 1 ? "RECIPIENT" : "RECIPIENT OUTPUTS"), outputs);
        dialog.getDialogPane().setContent(details);
        dialog.getDialogPane().setPrefWidth(635);
        dialog.getDialogPane().getButtonTypes().add(new ButtonType("Close", javafx.scene.control.ButtonBar.ButtonData.CANCEL_CLOSE));
        dialog.showAndWait();
    }

    private final class Axis extends Pane {
        private final List<Label> ticks = new ArrayList<>();

        Axis() {
            setPrefHeight(28);
            setMinWidth(0);
            for (int index = 0; index < 5; index++) ticks.add(muted(""));
            getChildren().addAll(ticks);
        }

        @Override
        protected void layoutChildren() {
            for (int index = 0; index < ticks.size(); index++) {
                Label label = ticks.get(index);
                long millis = spanMillis * index / (ticks.size() - 1);
                label.setText(elapsedLabel(millis, spanMillis));
                label.autosize();
                label.relocate(Math.max(0, Math.min(getWidth() - label.getWidth(), x(getWidth(), millis) - label.getWidth() / 2)), 5);
            }
        }
    }

    private static String elapsedLabel(long millis, long span) {
        if (span < 10_000) return String.format(Locale.ROOT, "%.1fs", millis / 1000.0);
        long seconds = millis / 1000;
        if (span < 60_000) return seconds + "s";
        long minutes = seconds / 60;
        if (span < 3_600_000) return minutes + "m " + seconds % 60 + "s";
        if (span < 86_400_000) return minutes / 60 + "h " + minutes % 60 + "m";
        return minutes / 1440 + "d " + minutes % 1440 / 60 + "h";
    }

    private final class Plot extends Pane {
        private final Lane lane;
        private final Polyline path = new Polyline();
        private final Line waiting = new Line();
        private final List<Button> markers = new ArrayList<>();

        Plot(Lane lane) {
            this.lane = lane;
            setMinWidth(0);
            setMinHeight(48);
            setPrefHeight(48);
            setMaxHeight(48);
            path.getStyleClass().add("timeline-path");
            waiting.getStyleClass().add("timeline-waiting");
            waiting.setVisible(lane.waiting());
            getChildren().addAll(path, waiting);
            for (Event event : lane.events()) {
                Button marker = new Button();
                marker.getStyleClass().addAll("timeline-point", "timeline-" + event.stage().style);
                String description = event.stage().label + " · " + TIME.format(event.time());
                marker.setAccessibleText(description);
                marker.setTooltip(new Tooltip(description));
                marker.setOnAction(e -> showDetails(lane));
                markers.add(marker);
            }
            getChildren().addAll(markers);
        }

        @Override
        protected void layoutChildren() {
            var points = new ArrayList<Double>();
            for (int index = 0; index < lane.events().size(); index++) {
                Event event = lane.events().get(index);
                double px = x(getWidth(), event.time()), py = event.stage().y;
                points.add(px);
                points.add(py);
                markers.get(index).resizeRelocate(px - 7, py - 7, 14, 14);
            }
            path.getPoints().setAll(points);
            if (lane.waiting()) {
                Event last = lane.events().getLast();
                waiting.setStartX(x(getWidth(), last.time()));
                waiting.setEndX(Math.max(waiting.getStartX(), x(getWidth(), Instant.now())));
                waiting.setStartY(last.stage().y);
                waiting.setEndY(last.stage().y);
            }
        }
    }
}
