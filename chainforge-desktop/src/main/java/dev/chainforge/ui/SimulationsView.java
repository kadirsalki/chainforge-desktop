package dev.chainforge.ui;

import dev.chainforge.bitcoin.BitcoinAdapter;
import dev.chainforge.core.ChainAdapter;
import dev.chainforge.core.ChainFamily;
import dev.chainforge.core.SimulationJobStatus;
import dev.chainforge.core.SimulationLock;
import dev.chainforge.core.TransactionStatus;
import dev.chainforge.data.Repository;
import dev.chainforge.evm.EvmAdapter;
import dev.chainforge.security.WalletVault;
import dev.chainforge.ui.SimulationPreflight.SimulationPlan;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.util.Duration;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static dev.chainforge.ui.NetworkSupport.*;
import static dev.chainforge.ui.SimulationPreflight.simulationDestination;
import static dev.chainforge.ui.ViewSupport.*;

final class SimulationsView {
    private static final int STATUS_POLL_SECONDS = 20;
    private static final int STOP_CHECK_MILLIS = 250;
    private static final int PILOT_POLL_MILLIS = 4_000;
    private static final int PILOT_MAX_CHECKS = 30;
    private static final int BITCOIN_PILOT_MAX_CHECKS = 450;
    private final MainView app;
    private final SimulationPreflight preflight;

    SimulationsView(MainView app) {
        this.app = app;
        this.summary = new SimulationSummaryView(app, () -> sim.jobId, this::reviewRetries);
        this.preflight = new SimulationPreflight(app::adapterFor);
    }

    private volatile boolean stopRequested = false;

    /**
     * Live state of the current / last simulation. It outlives the Simulations page: the page is rebuilt every
     * time it is opened, so the worker updates this state and the widgets of whichever page instance is on screen.
     */
    private static final class SimState {
        int total, done, confirmed, pending, failed;
        boolean running;
        String progress = "Ready — no simulation running";
        long jobId = -1; // simulation_jobs id of the current / last batch
        boolean finishedUnseen; // a batch finished while the user was on another page
        final java.util.ArrayList<String> lines = new java.util.ArrayList<>(); // newest first

        void reset(int total) {
            this.total = total;
            done = confirmed = pending = failed = 0;
            lines.clear();
        }

        void addLine(String line) {
            lines.addFirst(line);
            if (lines.size() > 500) lines.removeLast();
        }
    }

    private final SimState sim = new SimState();
    private Label simProgress, simSent, simOk, simPend, simBad;
    private ProgressBar simBar;
    private VBox simActivity;
    private Button simStart, simStop;
    private VBox actionBar;
    private VBox runActionInfo;
    private Label prepareActionInfo;
    private final SimulationSummaryView summary;
    private VBox simSideBox;
    private Label simSideTitle, simSideDetail;
    private ProgressBar simSideBar;
    private Timeline simStatusTimer;

    private final SimulationLock simulationLock = new SimulationLock();

    private enum BitcoinTransferType {
        SINGLE("Single"), BATCH("Batch");

        private final String label;

        BitcoinTransferType(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private enum DelayUnit {
        MILLISECONDS("Milliseconds (ms)", 1),
        SECONDS("Seconds (s)", 1000);

        private final String label;
        private final int milliseconds;

        DelayUnit(String label, int milliseconds) {
            this.label = label;
            this.milliseconds = milliseconds;
        }

        long parseMillis(String value) {
            try {
                return Math.multiplyExact(Long.parseLong(value.trim()), milliseconds);
            } catch (NumberFormatException | ArithmeticException e) {
                throw new IllegalArgumentException("Enter a whole number within range for each delay.");
            }
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /**
     * Sidebar badge: visible while a simulation runs (and after it finished until the Simulations page is opened).
     */
    private void updateSimSidebar() {
        if (simSideBox == null) return;
        boolean show = sim.running || sim.finishedUnseen;
        simSideBox.setVisible(show);
        simSideBox.setManaged(show);
        if (!show) return;
        int pct = sim.total == 0 ? 0 : (int) Math.round(100.0 * sim.done / sim.total);
        String failed = sim.failed > 0 ? " · " + sim.failed + " failed" : "";
        if (sim.running) {
            simSideTitle.setText("●  SIMULATION RUNNING");
            simSideTitle.getStyleClass().setAll("label", "sim-side-title", "text-success");
            simSideDetail.setText(sim.done + " / " + sim.total + " sent · " + pct + "%" + failed);
            simSideBar.setProgress(sim.total == 0 ? ProgressBar.INDETERMINATE_PROGRESS : (double) sim.done / sim.total);
        } else {
            simSideTitle.setText(sim.failed > 0 ? "!  SIMULATION FINISHED" : "✓  SIMULATION FINISHED");
            simSideTitle.getStyleClass().setAll("label", "sim-side-title", sim.failed > 0 ? "text-warning" : "text-success");
            simSideDetail.setText(sim.done + " / " + sim.total + " sent" + failed);
            simSideBar.setProgress(1);
        }
    }

    /**
     * Pushes {@link #sim} into the widgets currently shown (no-op until the Simulations page has been built). Call on the FX thread.
     */
    private void applySimState() {
        updateSimSidebar();
        if (simProgress == null) return;
        simSent.setText(sim.done + " / " + sim.total);
        simOk.setText(String.valueOf(sim.confirmed));
        simPend.setText(String.valueOf(sim.pending));
        simBad.setText(String.valueOf(sim.failed));
        simBar.setProgress(sim.total == 0 ? 0 : (double) sim.done / sim.total);
        simProgress.setText(sim.progress);
        simActivity.getChildren().clear();
        if (sim.lines.isEmpty()) simActivity.getChildren().add(muted("Every transfer result will be listed here."));
        else for (String l : sim.lines) simActivity.getChildren().add(muted(l));
        simStart.setDisable(sim.running || simulationLock.isRunning());
        simStart.setVisible(!sim.running);
        simStart.setManaged(!sim.running);
        simStop.setVisible(sim.running);
        simStop.setManaged(sim.running);
        simStop.setDisable(stopRequested);
        runActionInfo.setVisible(sim.running);
        runActionInfo.setManaged(sim.running);
        prepareActionInfo.setVisible(!sim.running);
        prepareActionInfo.setManaged(!sim.running);
        summary.refresh();
    }

    VBox build() {
        VBox v = pageShell("Simulations", "Prepare a batch, review amounts and network fees, then run it.");
        ComboBox<Repository.Network> network = new ComboBox<>();
        try {
            network.getItems().addAll(Repository.networks().stream().filter(Repository.Network::enabled).toList());
        } catch (Exception ignored) {
        }
        network.setCellFactory(lv -> new ListCell<>() {
            protected void updateItem(Repository.Network n, boolean empty) {
                super.updateItem(n, empty);
                setText(empty || n == null ? null : n.name());
            }
        });
        network.setButtonCell(new ListCell<>() {
            protected void updateItem(Repository.Network n, boolean empty) {
                super.updateItem(n, empty);
                setText(empty || n == null ? "Select network" : n.name());
            }
        });
        if (!network.getItems().isEmpty()) network.setValue(network.getItems().getFirst());
        ComboBox<Repository.Wallet> wallet = new ComboBox<>();
        wallet.setMaxWidth(Double.MAX_VALUE);
        wallet.setCellFactory(lv -> new ListCell<>() {
            protected void updateItem(Repository.Wallet w, boolean empty) {
                super.updateItem(w, empty);
                setText(empty || w == null ? null : w.name() + " · " + shortHash(w.address()));
            }
        });
        wallet.setButtonCell(new ListCell<>() {
            protected void updateItem(Repository.Wallet w, boolean empty) {
                super.updateItem(w, empty);
                setText(empty || w == null ? "Select sender wallet" : w.name() + " · " + shortHash(w.address()));
            }
        });
        ComboBox<Repository.RecipientGroup> group = new ComboBox<>();
        group.setMaxWidth(Double.MAX_VALUE);
        ListView<Repository.Recipient> recips = new ListView<>();
        recips.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        recips.setCellFactory(lv -> new ListCell<>() {
            protected void updateItem(Repository.Recipient r, boolean empty) {
                super.updateItem(r, empty);
                setText(empty || r == null ? null : safe(r.label()) + " · " + recipientDisplay(r.address()));
            }
        });
        TextField min = new TextField("0.001"), max = new TextField("0.003");
        TextField minDelay = new TextField(Integer.toString(SimulationConfig.DEFAULT_MIN_DELAY_SECONDS)),
                maxDelay = new TextField(Integer.toString(SimulationConfig.DEFAULT_MAX_DELAY_SECONDS));
        ComboBox<DelayUnit> minDelayUnit = delayUnitSelector();
        ComboBox<DelayUnit> maxDelayUnit = delayUnitSelector();
        ComboBox<String> asset = new ComboBox<>();
        asset.setMaxWidth(Double.MAX_VALUE);
        ComboBox<BitcoinTransferType> bitcoinType = new ComboBox<>();
        bitcoinType.getItems().setAll(BitcoinTransferType.values());
        bitcoinType.setValue(BitcoinTransferType.SINGLE);
        var isBitcoin = javafx.beans.binding.Bindings.createBooleanBinding(
                () -> network.getValue() != null && network.getValue().familyType() == ChainFamily.BITCOIN
                        && ChainFamily.BITCOIN.nativeSymbol().equals(asset.getValue()),
                network.valueProperty(), asset.valueProperty());
        var isBatch = isBitcoin.and(bitcoinType.valueProperty().isEqualTo(BitcoinTransferType.BATCH));
        asset.setCellFactory(lv -> new ListCell<>() {
            protected void updateItem(String a, boolean empty) {
                super.updateItem(a, empty);
                setText(empty || a == null ? null : assetLabel(a));
            }
        });
        asset.setButtonCell(new ListCell<>() {
            protected void updateItem(String a, boolean empty) {
                super.updateItem(a, empty);
                setText(empty || a == null ? "Select asset" : assetLabel(a));
            }
        });
        Label tokenMeta = muted("Choose a tracked token to view its verified contract details.");
        tokenMeta.setVisible(false);
        tokenMeta.setManaged(false);
        asset.setOnAction(e -> {
            String selected = asset.getValue();
            boolean token = EvmAdapter.isToken(selected);
            tokenMeta.setVisible(token);
            tokenMeta.setManaged(token);
            if (token) {
                try {
                    String contract = EvmAdapter.tokenContract(selected);
                    var meta = Repository.tokens(network.getValue().key()).stream().filter(t -> t.contract().equalsIgnoreCase(contract)).findFirst().orElseThrow();
                    tokenMeta.setText(meta.name() + " · " + meta.symbol() + " · " + meta.decimals() + " decimals\n" + meta.contract());
                } catch (Exception ex) {
                    tokenMeta.setText("Saved token metadata unavailable: " + rootMessage(ex));
                }
            }
        });
        Runnable refreshNetwork = () -> {
            try {
                Repository.Network n = network.getValue();
                if (n == null) return;
                ChainFamily family = n.familyType();
                wallet.getItems().setAll(Repository.wallets().stream().filter(w -> walletMatchesNetwork(w, n)).toList());
                if (!wallet.getItems().isEmpty()) wallet.setValue(wallet.getItems().getFirst());
                group.getItems().setAll(Repository.recipientGroups(n.key()));
                if (!group.getItems().isEmpty()) group.setValue(group.getItems().getFirst());
                asset.getItems().clear();
                switch (family) {
                    case SOLANA, BITCOIN, XRP -> asset.getItems().add(family.nativeSymbol());
                    case EVM -> {
                        asset.getItems().add(nativeAssetFor(n));
                        for (var t : Repository.tokens(n.key())) asset.getItems().add(EvmAdapter.TOKEN_ASSET_PREFIX + t.contract());
                    }
                }
                if (!asset.getItems().isEmpty()) asset.setValue(asset.getItems().getFirst());
                tokenMeta.setVisible(false);
                tokenMeta.setManaged(false);
                refreshRecipients(group, recips);
            } catch (Exception ex) {
                app.error(rootMessage(ex));
            }
        };
        network.setOnAction(e -> refreshNetwork.run());
        group.setOnAction(e -> refreshRecipients(group, recips));
        refreshNetwork.run();
        MenuItem saveTemplate = new MenuItem("Save current settings…");
        saveTemplate.getStyleClass().add("action-menu-item");
        Menu loadMenu = new Menu("Load template"), deleteMenu = new Menu("Delete template");
        loadMenu.getStyleClass().add("action-menu-item");
        deleteMenu.getStyleClass().add("action-menu-item");
        MenuButton templates = new MenuButton("Templates", null, saveTemplate, loadMenu, deleteMenu);
        templates.getStyleClass().addAll("action-menu", "secondary");
        Consumer<Repository.SimulationTemplate> loadTemplate = template -> {
            try {
                var savedNetwork = network.getItems().stream().filter(n -> n.key().equals(template.network())).findFirst()
                        .orElseThrow(() -> new IllegalStateException("Enable the template's network first."));
                var savedGroup = Repository.recipientGroups(savedNetwork.key()).stream()
                        .filter(g -> g.id() == template.groupId()).findFirst()
                        .orElseThrow(() -> new IllegalStateException("The template's recipient group no longer exists."));
                if (!nativeAssetFor(savedNetwork).equalsIgnoreCase(template.asset())
                        && Repository.tokens(savedNetwork.key()).stream().noneMatch(t -> (EvmAdapter.TOKEN_ASSET_PREFIX + t.contract()).equalsIgnoreCase(template.asset())))
                    throw new IllegalStateException("Add the template's tracked token first.");
                if (!savedNetwork.equals(network.getValue())) network.setValue(savedNetwork);
                group.setValue(savedGroup);
                asset.setValue(asset.getItems().stream().filter(a -> a.equalsIgnoreCase(template.asset())).findFirst().orElseThrow());
                min.setText(template.minAmount());
                max.setText(template.maxAmount());
                minDelay.setText(template.minDelay());
                maxDelay.setText(template.maxDelay());
                minDelayUnit.setValue(DelayUnit.valueOf(template.minUnit()));
                maxDelayUnit.setValue(DelayUnit.valueOf(template.maxUnit()));
                bitcoinType.setValue(template.bitcoinBatch() ? BitcoinTransferType.BATCH : BitcoinTransferType.SINGLE);
                recips.getSelectionModel().clearSelection();
                app.notifyStatus("Template loaded. Select recipients before review.");
            } catch (Exception ex) {
                app.error(rootMessage(ex));
            }
        };
        Consumer<Repository.SimulationTemplate> deleteTemplate = template -> {
            try {
                if (!app.confirm("Delete template?", "Remove the saved template “" + template.name() + "”?")) return;
                Repository.deleteSimulationTemplate(template.name());
                app.notifyStatus("Template deleted.");
            } catch (Exception ex) {
                app.error(rootMessage(ex));
            }
        };
        Runnable refreshTemplates = () -> refreshTemplateMenu(loadMenu, deleteMenu, loadTemplate, deleteTemplate);
        templates.setOnShowing(e -> refreshTemplates.run());
        saveTemplate.setOnAction(e -> {
            try {
                if (network.getValue() == null || group.getValue() == null || asset.getValue() == null)
                    throw new IllegalArgumentException("Choose a network, asset and recipient group first.");
                String name = app.ask("Save template", "Template name:", false).orElse("").trim();
                if (name.isEmpty()) return;
                var low = new BigDecimal(min.getText().trim());
                var high = new BigDecimal(max.getText().trim());
                boolean bitcoinBatch = isBatch.get();
                long delayLow = bitcoinBatch ? 0 : minDelayUnit.getValue().parseMillis(minDelay.getText());
                long delayHigh = bitcoinBatch ? 0 : maxDelayUnit.getValue().parseMillis(maxDelay.getText());
                if (low.signum() <= 0 || high.compareTo(low) < 0 || delayLow < 0 || delayHigh < delayLow)
                    throw new IllegalArgumentException("Check the amount and delay ranges before saving.");
                var template = new Repository.SimulationTemplate(name, network.getValue().key(), asset.getValue(),
                        group.getValue().id(), min.getText(), max.getText(), minDelay.getText(), minDelayUnit.getValue().name(),
                        maxDelay.getText(), maxDelayUnit.getValue().name(), bitcoinBatch);
                Repository.saveSimulationTemplate(template);
                refreshTemplates.run();
                app.notifyStatus("Template saved.");
            } catch (Exception ex) {
                app.error(rootMessage(ex));
            }
        });
        VBox config = panel();
        Region templateSpacer = new Region();
        HBox.setHgrow(templateSpacer, Priority.ALWAYS);
        HBox configHeader = new HBox(10, section("1 · PREPARE SIMULATION"), templateSpacer, templates);
        configHeader.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        config.getChildren().add(configHeader);
        GridPane configGrid = new GridPane();
        configGrid.setHgap(12);
        configGrid.setVgap(10);
        ColumnConstraints cfgCol1 = new ColumnConstraints();
        cfgCol1.setPercentWidth(50);
        ColumnConstraints cfgCol2 = new ColumnConstraints();
        cfgCol2.setPercentWidth(50);
        configGrid.getColumnConstraints().addAll(cfgCol1, cfgCol2);
        configGrid.add(fieldCard("Network", network), 0, 0);
        configGrid.add(fieldCard("Sender wallet", wallet), 1, 0);
        configGrid.add(fieldCard("Recipient group", group), 0, 1);
        configGrid.add(fieldCard("Asset", asset), 1, 1);
        configGrid.add(fieldCard("Minimum amount", min), 0, 2);
        configGrid.add(fieldCard("Maximum amount", max), 1, 2);
        VBox minDelayField = fieldCard("Minimum delay", minDelayUnit, minDelay);
        VBox maxDelayField = fieldCard("Maximum delay", maxDelayUnit, maxDelay);
        VBox bitcoinTypeField = fieldCard("Bitcoin transfer type", bitcoinType);
        Label bitcoinTypeHint = muted("");
        bitcoinTypeHint.setWrapText(true);
        bitcoinTypeField.visibleProperty().bind(isBitcoin);
        bitcoinTypeField.managedProperty().bind(isBitcoin);
        bitcoinTypeHint.visibleProperty().bind(isBitcoin);
        bitcoinTypeHint.managedProperty().bind(isBitcoin);
        bitcoinTypeHint.textProperty().bind(javafx.beans.binding.Bindings.when(isBatch)
                .then("One transaction with one output per recipient. Delay and pilot options do not apply.")
                .otherwise("One transaction per recipient."));
        for (VBox field : List.of(minDelayField, maxDelayField)) {
            field.visibleProperty().bind(isBatch.not());
            field.managedProperty().bind(isBatch.not());
        }
        configGrid.add(minDelayField, 0, 3);
        configGrid.add(maxDelayField, 1, 3);
        configGrid.add(bitcoinTypeField, 0, 4, 2, 1);
        configGrid.add(bitcoinTypeHint, 0, 5, 2, 1);
        configGrid.add(tokenMeta, 0, 6, 2, 1);
        config.getChildren().add(configGrid);
        VBox targets = panel();
        targets.getChildren().addAll(section("RECIPIENT BATCH"), muted("Select recipients from the chosen network and group."), recips);
        recips.setPrefHeight(265);
        recips.setMinHeight(220);
        recips.setMaxHeight(Double.MAX_VALUE);
        VBox.setVgrow(recips, Priority.ALWAYS);
        HBox setupCards = new HBox(14, config, targets);
        HBox.setHgrow(config, Priority.ALWAYS);
        HBox.setHgrow(targets, Priority.ALWAYS);
        config.setMaxWidth(Double.MAX_VALUE);
        targets.setMaxWidth(Double.MAX_VALUE);
        VBox monitor = panel();
        HBox cards = new HBox(12);
        Label sent = metricValue("0 / 0"), ok = metricValue("0"), pend = metricValue("0"), bad = metricValue("0");
        cards.getChildren().addAll(metricCard("SENT", sent), metricCard("CONFIRMED", ok), metricCard("PENDING", pend), metricCard("FAILED", bad));
        Label progress = muted("");
        ProgressBar bar = new ProgressBar(0);
        bar.setMaxWidth(Double.MAX_VALUE);
        bar.getStyleClass().add("monitor-progress");
        VBox activity = new VBox(7);
        monitor.getChildren().addAll(section("3 · EXECUTION"), cards, activity);
        Button start = primary("Review simulation", () -> reviewSimulation(
                wallet.getValue(), network.getValue(), group.getValue(), min.getText(), max.getText(),
                minDelay.getText(), minDelayUnit.getValue(), maxDelay.getText(), maxDelayUnit.getValue(),
                asset.getValue(), isBatch.get(), new ArrayList<>(recips.getSelectionModel().getSelectedItems())));
        Button stop = new Button("■ Stop after current transfer");
        stop.getStyleClass().addAll("secondary", "stop-simulation");
        stop.setOnAction(e -> {
            stopRequested = true;
            sim.progress = "Stop requested — current transfer will finish.";
            applySimState();
        });
        // Bind this page instance to the running (or finished) simulation so progress survives page switches.
        summary.onExit();
        if (simStatusTimer != null) simStatusTimer.stop();
        simProgress = progress;
        simSent = sent;
        simOk = ok;
        simPend = pend;
        simBad = bad;
        simBar = bar;
        simActivity = activity;
        simStart = start;
        simStop = stop;
        prepareActionInfo = muted("");
        prepareActionInfo.setWrapText(true);
        prepareActionInfo.textProperty().bind(javafx.beans.binding.Bindings.createStringBinding(() -> {
            int selected = recips.getSelectionModel().getSelectedItems().size();
            String networkName = network.getValue() == null ? "Select a network" : network.getValue().name();
            return selected + " selected · " + networkName + " · " + safe(asset.getValue() == null ? null : assetLabel(asset.getValue()));
        }, recips.getSelectionModel().getSelectedItems(), network.valueProperty(), asset.valueProperty()));
        progress.setWrapText(true);
        runActionInfo = new VBox(5, progress, bar);
        VBox info = new VBox(prepareActionInfo, runActionInfo);
        HBox.setHgrow(info, Priority.ALWAYS);
        HBox actions = new HBox(12, info, start, stop);
        actions.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        actionBar = new VBox(actions);
        actionBar.getStyleClass().add("simulation-actionbar");
        applySimState();
        VBox summaryPanel = summary.build();
        // Statuses (e.g. Bitcoin PENDING -> CONFIRMED) only change on-chain; re-check them while this page is open.
        simStatusTimer = new Timeline(new KeyFrame(Duration.seconds(STATUS_POLL_SECONDS), e -> app.pollPendingTransactions()));
        simStatusTimer.setCycleCount(Timeline.INDEFINITE);
        simStatusTimer.play();
        v.getChildren().addAll(setupCards, monitor, summaryPanel, muted("EVM: native ETH + tracked ERC-20 tokens. Solana: native SOL. XRP: native XRP (a new recipient account needs at least the 1 XRP base reserve, otherwise the payment fails and the fee is still charged). Bitcoin: native BTC (back-to-back transfers chain unconfirmed change; keep batches small). Only contracts verified and saved in Wallets appear in this asset selector. Mainnet networks spend real funds and are disabled until you enable them in Networks."));
        return v;
    }

    VBox actionBar() {
        return actionBar;
    }

    private void refreshTemplateMenu(Menu load, Menu delete, Consumer<Repository.SimulationTemplate> onLoad,
                                     Consumer<Repository.SimulationTemplate> onDelete) {
        try {
            load.getItems().clear();
            delete.getItems().clear();
            for (var template : Repository.simulationTemplates()) {
                MenuItem loadItem = new MenuItem(template.name());
                loadItem.getStyleClass().add("action-menu-item");
                loadItem.setOnAction(e -> onLoad.accept(template));
                MenuItem deleteItem = new MenuItem(template.name());
                deleteItem.getStyleClass().add("action-menu-item");
                deleteItem.setOnAction(e -> onDelete.accept(template));
                load.getItems().add(loadItem);
                delete.getItems().add(deleteItem);
            }
            load.setDisable(load.getItems().isEmpty());
            delete.setDisable(delete.getItems().isEmpty());
        } catch (Exception e) {
            app.error(rootMessage(e));
        }
    }

    private void reviewRetries(Repository.SimJob job, Set<Long> ids) {
        try {
            if (job == null || ids.isEmpty()) return;
            var eligible = Repository.retryableTransfers(job.id()).stream().filter(t -> ids.contains(t.id())).toList();
            if (eligible.size() != ids.size())
                throw new IllegalArgumentException("Choose only unsent planned rows or failed rows with an on-chain hash that have not already been retried.");
            var first = eligible.getFirst();
            if (eligible.stream().anyMatch(t -> !Objects.equals(t.asset(), first.asset()) || !Objects.equals(t.from(), first.from())))
                throw new IllegalArgumentException("Retry rows must share an asset and sender.");
            var network = networkByKey(job.network());
            var wallet = Repository.wallets().stream().filter(w -> walletMatchesNetwork(w, network))
                    .filter(w -> ChainFamily.fromCode(w.family()) == ChainFamily.EVM ? w.address().equalsIgnoreCase(first.from()) : w.address().equals(first.from()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("The original sender wallet is unavailable."));
            var config = SimulationConfig.decode(job.config());
            boolean bitcoinBatch = ChainFamily.BITCOIN.nativeSymbol().equalsIgnoreCase(first.asset()) && config.bitcoinBatch();
            prepareSimulation(wallet, network, first.asset(), config.minDelayMillis(), config.maxDelayMillis(),
                    List.of(), null, null, eligible, bitcoinBatch);
        } catch (Exception e) {
            app.error(rootMessage(e));
        }
    }

    private void refreshRecipients(ComboBox<Repository.RecipientGroup> group, ListView<Repository.Recipient> recips) {
        try {
            var g = group.getValue();
            recips.getItems().setAll(g == null ? List.of() : Repository.recipients(g.network(), g.id()));
        } catch (Exception ex) {
            app.error(rootMessage(ex));
        }
    }

    private ComboBox<DelayUnit> delayUnitSelector() {
        ComboBox<DelayUnit> selector = new ComboBox<>();
        selector.getItems().setAll(DelayUnit.values());
        selector.setValue(DelayUnit.SECONDS);
        return selector;
    }

    private void reviewSimulation(Repository.Wallet wallet, Repository.Network network, Repository.RecipientGroup group,
                                  String min, String max, String minDelay, DelayUnit minUnit,
                                  String maxDelay, DelayUnit maxUnit, String asset, boolean bitcoinBatch, List<Repository.Recipient> recipients) {
        try {
            if (wallet == null || network == null || group == null || asset == null)
                throw new IllegalArgumentException("Select a network, sender wallet, recipient group and asset.");
            if (!network.key().equals(group.network()) || recipients.isEmpty())
                throw new IllegalArgumentException("Select one or more recipients from this network and group.");
            for (var recipient : recipients)
                if (!network.key().equals(recipient.network()) || group.id() != recipient.groupId())
                    throw new IllegalArgumentException("One or more recipients belong to a different network or group.");
            BigDecimal low = new BigDecimal(min.trim()), high = new BigDecimal(max.trim());
            long delayLow = bitcoinBatch ? 0 : minUnit.parseMillis(minDelay);
            long delayHigh = bitcoinBatch ? 0 : maxUnit.parseMillis(maxDelay);
            if (low.signum() <= 0 || high.compareTo(low) < 0 || delayLow < 0 || delayHigh < delayLow)
                throw new IllegalArgumentException("Check the amount and delay ranges.");
            prepareSimulation(wallet, network, asset, delayLow, delayHigh, recipients, low, high, List.of(), bitcoinBatch);
        } catch (Exception e) {
            app.error(rootMessage(e));
        }
    }

    private void prepareSimulation(Repository.Wallet wallet, Repository.Network network, String asset,
                                   long minDelay, long maxDelay, List<Repository.Recipient> recipients,
                                   BigDecimal low, BigDecimal high, List<Repository.Tx> retryRows, boolean bitcoinBatch) {
        if (!simulationLock.tryAcquire()) {
            app.error("A simulation is already being reviewed or executed.");
            return;
        }
        if (simStart != null) simStart.setDisable(true);
        var pageAtRequest = app.contentView();
        app.notifyStatus("Checking balances, recipients and fees…");
        CompletableFuture.supplyAsync(() -> {
            try {
                return preflight.prepare(wallet, network, asset, minDelay, maxDelay, recipients, low, high, retryRows, bitcoinBatch);
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        }).whenComplete((plan, failure) -> Platform.runLater(() -> {
            boolean started = false;
            try {
                if (failure != null) throw new IllegalStateException(rootMessage(failure));
                if (app.contentView() != pageAtRequest) {
                    app.notifyStatus("Simulation review canceled.");
                    return;
                }
                started = approveSimulation(plan);
                if (!started) app.notifyStatus("Simulation review canceled.");
            } catch (Exception e) {
                app.notifyStatus("Simulation review stopped.");
                app.error(rootMessage(e));
            } finally {
                if (!started) {
                    simulationLock.release();
                    if (simStart != null) simStart.setDisable(false);
                }
            }
        }));
    }

    private boolean approveSimulation(SimulationPlan plan) throws Exception {
        var network = plan.network();
        var wallet = plan.wallet();
        String nativeAsset = nativeAssetFor(network);
        Dialog<Boolean> review = new Dialog<>();
        app.styleDialog(review);
        review.setTitle("2 · Review simulation");
        review.setHeaderText(network.name() + (network.testnet() ? " · Testnet" : " · Mainnet / real funds"));
        CheckBox pilot = new CheckBox("Send to the first recipient and wait for confirmation before continuing");
        pilot.setDisable(plan.transfers().size() < 2);
        pilot.setVisible(!plan.bitcoinBatch());
        pilot.setManaged(!plan.bitcoinBatch());
        var rows = new ListView<String>();
        for (var transfer : plan.transfers())
            rows.getItems().add(recipientDisplay(transfer.address()) + "   ·   " + formatAmount(transfer.amount()));
        rows.setPrefHeight(220);
        String fee = plan.fee() == null ? "Fee estimate unavailable. Leave a balance for network fees."
                : "Estimated network fees: " + formatAmount(plan.fee()) + " " + nativeAsset;
        Label details = muted(wallet.name() + " · " + wallet.address() + "\nAsset: " + assetLabel(plan.asset())
                + (EvmAdapter.isToken(plan.asset()) ? "\nContract: " + EvmAdapter.tokenContract(plan.asset()) : "")
                + "\n" + plan.transfers().size() + " recipients · Total " + formatAmount(plan.total())
                + "\nAsset balance: " + formatAmount(plan.assetBalance())
                + " · Fee balance: " + formatAmount(plan.nativeBalance()) + " " + nativeAsset
                + "\n" + fee + (plan.bitcoinBatch()
                ? "\nBitcoin Batch: one transaction with " + plan.transfers().size() + " recipient output(s)"
                : (plan.adapter() instanceof BitcoinAdapter ? "\nBitcoin Single: one transaction per recipient" : "")
                + "\nDelay: " + plan.minDelay() + "–" + plan.maxDelay() + " ms"));
        details.setWrapText(true);
        String warning = "Network fees can change before submission.";
        if (plan.adapter() instanceof BitcoinAdapter && !plan.bitcoinBatch() && plan.transfers().size() > 25)
            warning += " Unconfirmed change may limit how many Bitcoin transfers can be sent before a block confirms.";
        Label warningLabel = new Label(warning);
        warningLabel.getStyleClass().add("text-warning");
        warningLabel.setWrapText(true);
        review.getDialogPane().setContent(new VBox(12, details, warningLabel, rows, pilot));
        review.getDialogPane().setPrefWidth(650);
        ButtonType start = new ButtonType("Start simulation", ButtonBar.ButtonData.OK_DONE);
        review.getDialogPane().getButtonTypes().setAll(start, ButtonType.CANCEL);
        review.setResultConverter(selected -> selected == start ? pilot.isSelected() : null);
        Optional<Boolean> approved = review.showAndWait();
        if (approved.isEmpty()) return false;
        if (!network.testnet() && !"MAINNET".equals(app.ask("Mainnet · real funds",
                "Type MAINNET to authorize these transfers of real funds:", false).orElse("").trim())) return false;
        if (!networkByKey(network.key()).equals(network)
                || Repository.wallets().stream().noneMatch(candidate -> candidate.id() == wallet.id()))
            throw new IllegalStateException("The sender or network changed. Review again.");

        String key = app.unlockedKey(wallet.id());
        if (key == null) {
            String pass = app.ask("Unlock sender wallet", "Enter vault password for " + wallet.name() + ":", true).orElse("");
            if (pass.isEmpty()) return false;
            byte[] raw = WalletVault.open(pass.toCharArray(), wallet.encrypted(), wallet.salt());
            try {
                key = new String(raw, StandardCharsets.UTF_8);
                app.rememberKey(wallet.id(), key);
            } finally {
                Arrays.fill(raw, (byte) 0);
            }
        }
        stopRequested = false;
        sim.finishedUnseen = false;
        sim.reset(plan.transfers().size());
        sim.running = true;
        sim.progress = "Starting on " + network.name();
        applySimState();
        startSimulationWorker(plan, key, approved.get());
        return true;
    }

    private static String formatAmount(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    private void startSimulationWorker(SimulationPlan plan, String key, boolean pilot) {
        Thread worker = new Thread(() -> {
            int confirmed = 0, failed = 0, pending = 0, processed = 0;
            long jobId = -1;
            String stopped = null;
            try {
                jobId = Repository.createSimulationJob(plan.network().key(), plan.wallet().address(), plan.asset(),
                        plan.transfers(), new SimulationConfig(plan.minDelay(), plan.maxDelay(), pilot, plan.bitcoinBatch()).encode());
                var rows = Repository.txsForJob(jobId);
                if (rows.size() != plan.transfers().size())
                    throw new IllegalStateException("Saved plan is incomplete.");
                long job = jobId;
                Platform.runLater(() -> {
                    sim.jobId = job;
                    applySimState();
                });
                Random random = new SecureRandom();
                List<List<Repository.Tx>> submissions = plan.bitcoinBatch() ? List.of(rows) : rows.stream().map(List::of).toList();
                for (var submission : submissions) {
                    if (stopRequested) break;
                    if (!networkByKey(plan.network().key()).equals(plan.network()))
                        throw new IllegalStateException("The network changed. Review the remaining transfers before sending.");
                    var row = submission.getFirst();
                    int count = submission.size();
                    if (plan.bitcoinBatch()) Repository.claimBitcoinBatch(job, count);
                    else if (!Repository.claimPlannedTransfer(row.id()))
                        throw new IllegalStateException("A planned transfer has already been claimed or retried.");
                    int waiting = pending + count;
                    Platform.runLater(() -> {
                        sim.pending = waiting;
                        sim.progress = plan.bitcoinBatch() ? "Submitting one Bitcoin transaction to " + count + " recipient(s)"
                                : "Submitting " + row.amount() + " to " + shortRecipient(row.to());
                        applySimState();
                    });
                    java.util.function.Consumer<String> onBroadcast = hash -> {
                        try {
                            Repository.markSimulationBroadcast(row.id(), plan.bitcoinBatch() ? job : null, hash);
                            Platform.runLater(() -> {
                                sim.progress = "Broadcast accepted · awaiting confirmation · " + shortHash(hash);
                                applySimState();
                            });
                        } catch (Exception e) {
                            Platform.runLater(() -> app.notifyStatus("Could not save transaction timing."));
                        }
                    };
                    ChainAdapter.TransferResult result;
                    try {
                        if (plan.bitcoinBatch()) {
                            result = ((BitcoinAdapter) plan.adapter()).transferBatch(key, submission.stream()
                                    .map(output -> new BitcoinAdapter.Payment(output.to(), new BigDecimal(output.amount())))
                                    .toList(), onBroadcast).join();
                        } else {
                            result = plan.adapter().transfer(key, simulationDestination(plan.network(), row.to()),
                                    new BigDecimal(row.amount()), plan.asset(), onBroadcast).join();
                        }
                    } catch (Exception e) {
                        result = new ChainAdapter.TransferResult(null, TransactionStatus.UNKNOWN.name(), null, rootMessage(e));
                    }
                    if (plan.bitcoinBatch())
                        Repository.recordBitcoinBatch(job, count, result.hash(), result.fee(), result.status(), result.error());
                    else Repository.updateTx(row.id(), result.hash(), result.fee(), result.status(), result.error());
                    processed += count;
                    TransactionStatus status = TransactionStatus.fromCode(result.status());
                    if (pilot && processed == 1) status = awaitPilotConfirmation(plan.adapter(), row.id(), result);
                    switch (status) {
                        case CONFIRMED, SUCCESS -> confirmed += count;
                        case FAILED -> failed += count;
                        default -> pending += count;
                    }
                    int c = confirmed, f = failed, p = pending, done = processed;
                    String finalStatus = status == TransactionStatus.UNRECOGNIZED ? safe(result.status()) : status.name();
                    String activity = plan.bitcoinBatch() ? count + " Bitcoin output(s) · " + safe(result.hash())
                            : shortRecipient(row.to()) + " · " + row.amount() + " " + plan.asset();
                    Platform.runLater(() -> {
                        sim.done = done;
                        sim.confirmed = c;
                        sim.pending = p;
                        sim.failed = f;
                        sim.progress = "Processed " + done + " / " + rows.size();
                        sim.addLine(finalStatus + " · " + activity);
                        applySimState();
                    });
                    if (status == TransactionStatus.UNKNOWN) {
                        stopped = "Submission outcome unknown. Check the wallet history before retrying.";
                        break;
                    }
                    if (pilot && processed == 1 && !stopRequested) {
                        if (!status.isConfirmed()) {
                            stopped = "Pilot did not confirm. Remaining transfers are saved as planned.";
                            break;
                        }
                        if (!approveRemaining(result.hash(), rows.size() - 1)) {
                            stopped = "Pilot confirmed. Remaining transfers are saved as planned.";
                            break;
                        }
                    }
                    if (!stopRequested && processed < rows.size()) {
                        long delay = plan.minDelay() == plan.maxDelay() ? plan.minDelay()
                                : random.nextLong(plan.minDelay(), plan.maxDelay());
                        while (!stopRequested && delay > 0) {
                            long step = Math.min(delay, STOP_CHECK_MILLIS);
                            Thread.sleep(step);
                            delay -= step;
                        }
                    }
                }
            } catch (Exception e) {
                stopped = rootMessage(e);
            } finally {
                boolean incomplete = stopRequested || stopped != null;
                String message = stopped != null ? stopped : stopRequested ? "Stopped. Unsent transfers are saved as planned." : "Simulation finished.";
                try {
                    if (jobId > 0) {
                        SimulationJobStatus outcome = incomplete ? SimulationJobStatus.STOPPED
                                : failed > 0 ? SimulationJobStatus.COMPLETED_WITH_ERRORS : SimulationJobStatus.COMPLETED;
                        Repository.updateSimulationJob(jobId, outcome.name(), confirmed, failed);
                    }
                } catch (Exception ignored) {
                }
                int c = confirmed, f = failed, p = pending, done = processed;
                Platform.runLater(() -> {
                    simulationLock.release();
                    sim.running = false;
                    sim.finishedUnseen = !app.isCurrentPage(Page.SIMULATIONS);
                    sim.done = done;
                    sim.confirmed = c;
                    sim.pending = p;
                    sim.failed = f;
                    sim.progress = message;
                    applySimState();
                    app.notifyStatus(message);
                    app.alert(incomplete ? "Simulation stopped" : "Simulation finished", message + "\n\nProcessed: " + done
                            + " / " + plan.transfers().size() + "\nConfirmed: " + c + "\nPending or unknown: " + p + "\nFailed: " + f);
                });
            }
        }, "chainforge-simulation");
        worker.setDaemon(true);
        worker.start();
    }

    private TransactionStatus awaitPilotConfirmation(ChainAdapter adapter, long id, ChainAdapter.TransferResult result) throws Exception {
        TransactionStatus status = TransactionStatus.fromCode(result.status());
        if (result.hash() == null || result.hash().isBlank() || !status.isPending())
            return status;
        Platform.runLater(() -> {
            sim.progress = "Waiting for pilot confirmation · " + result.hash();
            applySimState();
        });
        int maxChecks = adapter instanceof BitcoinAdapter ? BITCOIN_PILOT_MAX_CHECKS : PILOT_MAX_CHECKS;
        for (int check = 0; !stopRequested && check < maxChecks && status.isPending(); check++) {
            Thread.sleep(PILOT_POLL_MILLIS);
            if (stopRequested) break;
            ChainAdapter.StatusResult current;
            try {
                current = adapter.checkTransactionStatus(result.hash()).join();
            } catch (Exception e) {
                continue;
            }
            status = TransactionStatus.fromCode(current.status());
            if (!status.isPending())
                Repository.updateTx(id, result.hash(), current.fee() == null ? result.fee() : current.fee(), current.status(), current.error());
        }
        return status;
    }

    private boolean approveRemaining(String hash, int count) {
        var answer = new CompletableFuture<Boolean>();
        Platform.runLater(() -> {
            try {
                answer.complete(!stopRequested && app.confirm("Pilot confirmed", "Transaction: " + hash
                        + "\n\nSend the remaining " + count + " planned transfers?"));
            } catch (Exception e) {
                answer.completeExceptionally(e);
            }
        });
        return answer.join();
    }

    VBox sidebarMonitor() {
        simSideBox = new VBox(6);
        simSideBox.getStyleClass().add("sim-side");
        simSideTitle = new Label();
        simSideDetail = new Label();
        simSideDetail.getStyleClass().add("muted");
        simSideBar = new ProgressBar(0);
        simSideBar.setMaxWidth(Double.MAX_VALUE);
        simSideBar.getStyleClass().add("monitor-progress");
        simSideBox.getChildren().addAll(simSideTitle, simSideDetail, simSideBar);
        simSideBox.setCursor(javafx.scene.Cursor.HAND);
        simSideBox.setFocusTraversable(true);
        simSideBox.setAccessibleRole(javafx.scene.AccessibleRole.BUTTON);
        simSideBox.setAccessibleText("Open simulation monitor");
        simSideBox.setOnMouseClicked(e -> app.showPage(Page.SIMULATIONS));
        simSideBox.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER || e.getCode() == javafx.scene.input.KeyCode.SPACE) {
                app.showPage(Page.SIMULATIONS);
                e.consume();
            }
        });
        updateSimSidebar();
        return simSideBox;
    }

    void onEnter() {
        sim.finishedUnseen = false;
        updateSimSidebar();
    }

    void onExit() {
        if (simStatusTimer != null) simStatusTimer.stop();
        simStatusTimer = null;
        summary.onExit();
    }

    void refreshSummary() {
        summary.refresh();
    }
}
