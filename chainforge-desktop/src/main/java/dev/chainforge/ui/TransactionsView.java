package dev.chainforge.ui;

import dev.chainforge.core.ChainFamily;
import dev.chainforge.core.TransactionDirection;
import dev.chainforge.core.TransactionStatus;
import dev.chainforge.data.Repository;
import javafx.animation.KeyFrame;
import javafx.animation.PauseTransition;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;
import javafx.util.Duration;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.chainforge.ui.NetworkSupport.networkByKey;
import static dev.chainforge.ui.NetworkSupport.recipientDisplay;
import static dev.chainforge.ui.TransactionRowsView.networkNameOrKey;
import static dev.chainforge.ui.TransactionRowsView.txAssetLabel;
import static dev.chainforge.ui.ViewSupport.*;

final class TransactionsView {
    private final MainView app;
    private final TransactionHistory history;
    private final TransactionRowsView rowsView;

    TransactionsView(MainView app) {
        this.app = app;
        this.history = new TransactionHistory(app::adapterFor);
        this.rowsView = new TransactionRowsView(app);
    }

    private Timeline transactionPolling;
    private PauseTransition searchDebounce;
    private final AtomicBoolean txPollInFlight = new AtomicBoolean(false);
    private VBox transactionList;
    private VBox transactionDetails;
    private TableView<Repository.Tx> transactionTable;
    private Long selectedTransactionId;
    private TransactionRowsView.Sort tableSort;
    private boolean filtersExpanded;
    private Set<TransactionHistory.IncomingKey> lastIncoming = Set.of();
    private Runnable resetFilters;
    private HistoryView historyView = HistoryView.CARDS;
    private DirectionFilter directionFilter = DirectionFilter.ALL;
    // Transactions page search / filters (kept while you move between pages). null = no restriction.
    private String txSearch = "";
    private String txNetworkFilter, txAssetFilter;
    private StatusFilter txStatusFilter = StatusFilter.ANY;
    private java.time.LocalDate txFrom, txTo;
    private java.util.function.BiConsumer<List<Repository.Tx>, Map<String, String>> refreshFilterOptions;
    private static final int TX_RENDER_LIMIT = 200;
    private static final int STATUS_POLL_SECONDS = 15;
    private static final int INCOMING_SYNC_SECONDS = 90;
    private static final Duration SEARCH_DEBOUNCE = Duration.millis(250);
    private static final FilterOption ALL_NETWORKS = new FilterOption(null, "All networks");
    private static final FilterOption ALL_ASSETS = new FilterOption(null, "All assets");
    private final AtomicBoolean incomingSyncInFlight = new AtomicBoolean(false);
    private Timeline incomingSyncTimer;
    private Label incomingSyncLabel;

    private enum HistoryView {
        CARDS("Cards"), TABLE("Table");

        final String label;

        HistoryView(String label) {
            this.label = label;
        }
    }

    private enum DirectionFilter {
        ALL("All", null), INCOMING("↓ Incoming", TransactionDirection.IN),
        OUTGOING("↑ Outgoing", TransactionDirection.OUT);

        final String label;
        final TransactionDirection direction;

        DirectionFilter(String label, TransactionDirection direction) {
            this.label = label;
            this.direction = direction;
        }

        boolean matches(Repository.Tx tx) {
            return this == ALL || direction == tx.directionType();
        }
    }

    private enum StatusFilter {
        ANY("Any status"), CONFIRMED("Confirmed"), PENDING("Pending"), FAILED("Failed"), NEEDS_REVIEW("Needs review");

        final String label;

        StatusFilter(String label) {
            this.label = label;
        }

        boolean matches(TransactionStatus status) {
            return switch (this) {
                case ANY -> true;
                case CONFIRMED -> status.isConfirmed();
                case PENDING -> status.isPending();
                case FAILED -> status == TransactionStatus.FAILED;
                case NEEDS_REVIEW -> status.needsReview();
            };
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private record FilterOption(String code, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    VBox build() {
        VBox v = pageShell("Transactions", "Browse received and sent transfers across your wallets.");
        ToggleGroup filterGroup = new ToggleGroup();
        HBox filters = new HBox(4);
        filters.getStyleClass().add("tx-direction-switch");
        for (DirectionFilter filter : DirectionFilter.values()) {
            ToggleButton b = new ToggleButton(filter.label);
            b.setUserData(filter);
            b.setToggleGroup(filterGroup);
            b.getStyleClass().add("filter-toggle");
            b.setSelected(filter == directionFilter);
            b.setOnAction(e -> {
                if (!b.isSelected()) b.setSelected(true); // one filter is always active
                directionFilter = filter;
                renderTransactionList(transactionList);
            });
            filters.getChildren().add(b);
        }
        Button refresh = new Button("Refresh statuses");
        refresh.getStyleClass().add("secondary");
        refresh.setOnAction(e -> {
            renderTransactionList(transactionList);
            pollPendingTransactions();
        });
        ToggleGroup viewGroup = new ToggleGroup();
        HBox viewSwitch = new HBox(4);
        viewSwitch.getStyleClass().add("tx-direction-switch");
        for (HistoryView view : HistoryView.values()) {
            ToggleButton button = new ToggleButton(view.label);
            button.setToggleGroup(viewGroup);
            button.getStyleClass().add("filter-toggle");
            button.setSelected(historyView == view);
            button.setOnAction(e -> {
                if (!button.isSelected()) button.setSelected(true);
                if (historyView == view) return;
                historyView = view;
                renderTransactionList(transactionList);
            });
            viewSwitch.getChildren().add(button);
        }
        Button lookup = new Button("Find by hash");
        lookup.getStyleClass().add("secondary");
        lookup.setOnAction(e -> lookupIncomingTransaction());
        FlowPane toolbar = new FlowPane(8, 8, primary("Sync incoming", () -> syncIncoming(true)), lookup, refresh, exportButton());
        toolbar.setAlignment(Pos.CENTER_RIGHT);
        Label pollingLabel = muted("● Auto-check active · every " + STATUS_POLL_SECONDS + " seconds");
        pollingLabel.getStyleClass().add("polling-indicator");
        incomingSyncLabel = muted("Incoming: not synced yet");
        Hyperlink details = new Hyperlink("Sync details");
        details.setOnAction(e -> showIncomingSyncDetails());
        FlowPane statusLabels = new FlowPane(14, 6, pollingLabel, incomingSyncLabel, details);
        statusLabels.setAlignment(Pos.CENTER_LEFT);
        VBox filterPanel = transactionFilterBar(filters);
        Region historySpacer = new Region();
        HBox.setHgrow(historySpacer, Priority.ALWAYS);
        HBox historyHeader = new HBox(12, section("TRANSACTION HISTORY"), historySpacer, viewSwitch);
        historyHeader.setAlignment(Pos.CENTER_LEFT);
        VBox historyPanel = panel();
        transactionList = new VBox(12);
        transactionList.setMinWidth(0);
        HBox.setHgrow(transactionList, Priority.ALWAYS);
        transactionDetails = new VBox();
        transactionDetails.setMaxWidth(315);
        transactionDetails.setVisible(false);
        transactionDetails.setManaged(false);
        HBox historyBody = new HBox(14, transactionList, transactionDetails);
        historyBody.setAlignment(Pos.TOP_LEFT);
        historyPanel.getChildren().addAll(historyHeader, historyBody);
        renderTransactionList(transactionList);
        v.getChildren().addAll(toolbar, statusLabels, filterPanel, historyPanel);
        if (transactionPolling != null) transactionPolling.stop();
        transactionPolling = new Timeline(new KeyFrame(Duration.seconds(STATUS_POLL_SECONDS), e -> pollPendingTransactions()));
        transactionPolling.setCycleCount(Timeline.INDEFINITE);
        transactionPolling.play();
        pollPendingTransactions();
        // Received transfers cannot be pushed to us: read them from the chain / indexer now and then every 90 s.
        if (incomingSyncTimer != null) incomingSyncTimer.stop();
        incomingSyncTimer = new Timeline(new KeyFrame(Duration.seconds(INCOMING_SYNC_SECONDS), e -> syncIncoming(false)));
        incomingSyncTimer.setCycleCount(Timeline.INDEFINITE);
        incomingSyncTimer.play();
        syncIncoming(false);
        return v;
    }

    private Map<String, String> tokenSymbolsFor(List<Repository.Tx> txs) {
        Map<String, String> symbols = new HashMap<>();
        for (String nk : txs.stream().map(Repository.Tx::network).distinct().toList()) {
            try {
                for (var tk : Repository.tokens(nk))
                    symbols.put(nk + "|" + tk.contract().toLowerCase(Locale.ROOT), tk.symbol());
            } catch (Exception ignored) {
            }
        }
        return symbols;
    }

    /**
     * Asset as the user knows it: ETH / AVAX / BTC..., a tracked token's symbol, or "ERC20 · 0x12…ab" for unknown tokens.
     */
    private static java.time.LocalDate txLocalDate(String created) {
        try {
            return java.time.LocalDateTime.parse(created.trim().replace(' ', 'T')).atOffset(java.time.ZoneOffset.UTC)
                    .atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDate();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean matchesTxFilters(Repository.Tx t, Map<String, String> tokenSymbols) {
        if (txNetworkFilter != null && !txNetworkFilter.equals(t.network())) return false;
        String asset = txAssetLabel(t, tokenSymbols);
        if (txAssetFilter != null && !txAssetFilter.equals(asset)) return false;
        if (!txStatusFilter.matches(t.statusType())) return false;
        if (txFrom != null || txTo != null) {
            java.time.LocalDate d = txLocalDate(t.created());
            if (d == null || (txFrom != null && d.isBefore(txFrom)) || (txTo != null && d.isAfter(txTo))) return false;
        }
        if (!txSearch.isBlank()) {
            String hay = String.join("\n", safe(t.hash()), safe(t.from()), safe(t.to()), recipientDisplay(safe(t.to())), safe(t.amount()), asset, safe(t.asset()),
                    networkNameOrKey(t.network()), safe(t.error())).toLowerCase(Locale.ROOT);
            for (String word : txSearch.toLowerCase(Locale.ROOT).trim().split("\\s+"))
                if (!hay.contains(word)) return false; // every word must match somewhere
        }
        return true;
    }

    /**
     * Search box + network / asset / status / date-range filters for the Transactions page.
     */
    private VBox transactionFilterBar(HBox directions) {
        TextField search = new TextField(txSearch);
        search.setPromptText("Search hash, address, amount, asset, error…");
        search.setPrefWidth(290);
        if (searchDebounce != null) searchDebounce.stop();
        PauseTransition debounce = new PauseTransition(SEARCH_DEBOUNCE);
        searchDebounce = debounce;
        debounce.setOnFinished(e -> renderTransactionList(transactionList));
        search.textProperty().addListener((o, a, b) -> {
            txSearch = b == null ? "" : b;
            debounce.playFromStart(); // wait for a pause in typing before re-rendering
        });

        ComboBox<FilterOption> network = new ComboBox<>();
        ComboBox<FilterOption> asset = new ComboBox<>();
        ComboBox<StatusFilter> status = new ComboBox<>();
        for (ComboBox<?> combo : List.of(network, asset, status)) combo.setPrefWidth(155);
        status.getItems().setAll(StatusFilter.values());
        status.setValue(txStatusFilter);

        boolean[] updating = {false};
        refreshFilterOptions = (all, symbols) -> {
            updating[0] = true;
            try {
                List<FilterOption> nets = new ArrayList<>(List.of(ALL_NETWORKS));
                all.stream().map(Repository.Tx::network).distinct()
                        .map(key -> new FilterOption(key, networkNameOrKey(key)))
                        .sorted(Comparator.comparing(FilterOption::label)).forEach(nets::add);
                List<FilterOption> assets = new ArrayList<>(List.of(ALL_ASSETS));
                all.stream().map(t -> txAssetLabel(t, symbols)).distinct().sorted()
                        .map(label -> new FilterOption(label, label)).forEach(assets::add);
                var selectedNetwork = txNetworkFilter == null ? ALL_NETWORKS
                        : new FilterOption(txNetworkFilter, networkNameOrKey(txNetworkFilter));
                var selectedAsset = txAssetFilter == null ? ALL_ASSETS : new FilterOption(txAssetFilter, txAssetFilter);
                if (!nets.contains(selectedNetwork)) nets.add(selectedNetwork);
                if (!assets.contains(selectedAsset)) assets.add(selectedAsset);
                network.getItems().setAll(nets);
                asset.getItems().setAll(assets);
                network.setValue(selectedNetwork);
                asset.setValue(selectedAsset);
            } finally {
                updating[0] = false;
            }
        };
        DatePicker from = new DatePicker(txFrom), to = new DatePicker(txTo);
        from.setPromptText("From date");
        to.setPromptText("To date");
        from.setPrefWidth(150);
        to.setPrefWidth(150);

        FlowPane chips = new FlowPane(6, 6);
        chips.setAlignment(Pos.CENTER_LEFT);
        Button clear = new Button("Reset filters");
        clear.getStyleClass().add("secondary");
        Button toggle = new Button("Filters");
        toggle.getStyleClass().add("secondary");
        FlowPane fields = new FlowPane(10, 8,
                fieldCard("Network", network), fieldCard("Asset", asset), fieldCard("Status", status),
                fieldCard("From date", from), fieldCard("To date", to));
        fields.setVisible(filtersExpanded);
        fields.setManaged(filtersExpanded);
        toggle.setOnAction(e -> {
            filtersExpanded = !filtersExpanded;
            fields.setVisible(filtersExpanded);
            fields.setManaged(filtersExpanded);
        });

        Runnable updateChips = () -> {
            chips.getChildren().clear();
            if (txNetworkFilter != null)
                chips.getChildren().add(filterChip(networkNameOrKey(txNetworkFilter), () -> network.setValue(ALL_NETWORKS)));
            if (txAssetFilter != null) chips.getChildren().add(filterChip(txAssetFilter, () -> asset.setValue(ALL_ASSETS)));
            if (txStatusFilter != StatusFilter.ANY)
                chips.getChildren().add(filterChip(txStatusFilter.label, () -> status.setValue(StatusFilter.ANY)));
            if (txFrom != null) chips.getChildren().add(filterChip("From " + txFrom, () -> from.setValue(null)));
            if (txTo != null) chips.getChildren().add(filterChip("To " + txTo, () -> to.setValue(null)));
            int count = chips.getChildren().size();
            toggle.setText(count == 0 ? "Filters" : "Filters (" + count + ")");
            chips.setVisible(count > 0);
            chips.setManaged(count > 0);
            clear.setDisable(!hasTransactionFilters() && directionFilter == DirectionFilter.ALL);
        };
        Runnable update = () -> {
            if (updating[0]) return;
            txNetworkFilter = network.getValue() == null ? null : network.getValue().code();
            txAssetFilter = asset.getValue() == null ? null : asset.getValue().code();
            txStatusFilter = status.getValue() == null ? StatusFilter.ANY : status.getValue();
            txFrom = from.getValue();
            txTo = to.getValue();
            updateChips.run();
            renderTransactionList(transactionList);
        };
        for (ComboBox<?> combo : List.of(network, asset, status))
            combo.valueProperty().addListener((observable, previous, value) -> update.run());
        from.valueProperty().addListener((observable, previous, value) -> update.run());
        to.valueProperty().addListener((observable, previous, value) -> update.run());
        search.textProperty().addListener((observable, previous, value) -> updateChips.run());
        for (var node : directions.getChildren())
            if (node instanceof ToggleButton button) button.addEventHandler(javafx.event.ActionEvent.ACTION,
                    event -> javafx.application.Platform.runLater(updateChips));

        resetFilters = () -> {
            updating[0] = true;
            directionFilter = DirectionFilter.ALL;
            for (var node : directions.getChildren())
                if (node instanceof ToggleButton button) button.setSelected(button.getUserData() == DirectionFilter.ALL);
            txSearch = "";
            txNetworkFilter = txAssetFilter = null;
            txStatusFilter = StatusFilter.ANY;
            txFrom = txTo = null;
            search.clear();
            debounce.stop();
            network.setValue(ALL_NETWORKS);
            asset.setValue(ALL_ASSETS);
            status.setValue(StatusFilter.ANY);
            from.setValue(null);
            to.setValue(null);
            updating[0] = false;
            updateChips.run();
            renderTransactionList(transactionList);
        };
        clear.setOnAction(e -> resetFilters.run());
        updateChips.run();

        FlowPane searchRow = new FlowPane(10, 8, directions, search, toggle, clear);
        searchRow.setAlignment(Pos.CENTER_LEFT);
        VBox panel = panel();
        panel.getStyleClass().add("tx-filter-panel");
        panel.getChildren().addAll(searchRow, chips, fields);
        return panel;
    }

    private static Button filterChip(String text, Runnable remove) {
        Button chip = new Button(text + "  ×");
        chip.getStyleClass().add("filter-chip");
        chip.setAccessibleText("Remove filter " + text);
        chip.setOnAction(event -> remove.run());
        return chip;
    }

    private boolean hasTransactionFilters() {
        return !txSearch.isBlank() || txNetworkFilter != null || txAssetFilter != null ||
                txStatusFilter != StatusFilter.ANY || txFrom != null || txTo != null;
    }

    private static ListCell<String> filterCell(java.util.function.Function<String, String> text) {
        return new ListCell<>() {
            protected void updateItem(String v, boolean empty) {
                super.updateItem(v, empty);
                setText(empty || v == null ? null : text.apply(v));
            }
        };
    }

    private Button exportButton() {
        Button b = new Button("Export CSV");
        b.getStyleClass().add("secondary");
        b.setOnAction(e -> exportTransactions());
        b.setTooltip(new Tooltip("Exports the transactions currently shown (All / Incoming / Outgoing, search and filters applied)."));
        return b;
    }

    private void renderTransactionList(VBox list) {
        if (list == null) return;
        list.getChildren().clear();
        transactionTable = null;
        try {
            var all = Repository.transactions();
            // symbol lookup for ERC-20 contracts the user tracks (so cards show USDT instead of just "ERC20")
            Map<String, String> tokenSymbols = tokenSymbolsFor(all);
            if (refreshFilterOptions != null) refreshFilterOptions.accept(all, tokenSymbols);
            var rows = all.stream().filter(directionFilter::matches).filter(t -> matchesTxFilters(t, tokenSymbols)).toList();
            boolean filtered = hasTransactionFilters();
            long pendingCount = rows.stream()
                    .filter(t -> t.statusType().isPending())
                    .count();
            Label results = muted(rows.size() + (filtered || directionFilter != DirectionFilter.ALL ? " of " + all.size() + " match" : " shown")
                    + "  ·  " + pendingCount + " awaiting confirmation");
            results.setWrapText(true);
            list.getChildren().add(results);

            Set<TransactionHistory.IncomingKey> shown = rows.stream().filter(tx -> tx.directionType() == TransactionDirection.IN)
                    .map(TransactionHistory.IncomingKey::from).collect(java.util.stream.Collectors.toSet());
            long hidden = lastIncoming.stream().filter(key -> !shown.contains(key)).count();
            if (hidden > 0) {
                Label message = muted(hidden + " recently synced transfer(s) hidden by the current filters.");
                message.setWrapText(true);
                Button reveal = new Button("Show all transfers");
                reveal.getStyleClass().add("secondary");
                reveal.setOnAction(e -> resetFilters.run());
                FlowPane notice = new FlowPane(8, 6, message, reveal);
                notice.getStyleClass().add("transaction-filter-notice");
                notice.setAlignment(Pos.CENTER_LEFT);
                list.getChildren().add(notice);
            }

            var selected = selectedTransactionId == null ? null : rows.stream()
                    .filter(tx -> tx.id() == selectedTransactionId).findFirst().orElse(null);
            showTransactionDetails(selected, tokenSymbols);
            if (rows.isEmpty()) {
                list.getChildren().add(muted(filtered ? "No transactions match the current search and filters."
                        : directionFilter == DirectionFilter.INCOMING ? "No incoming transfers yet. Use Sync incoming to check the network."
                        : directionFilter == DirectionFilter.OUTGOING ? "No outgoing transactions yet." : "No transactions yet."));
                return;
            }

            Map<String, String> networks = new HashMap<>();
            for (var row : rows) networks.computeIfAbsent(row.network(), TransactionRowsView::networkNameOrKey);
            if (historyView == HistoryView.TABLE) {
                transactionTable = rowsView.table(rows, tokenSymbols, networks, selectedTransactionId, tableSort,
                        tx -> showTransactionDetails(tx, tokenSymbols), sort -> tableSort = sort);
                list.getChildren().add(transactionTable);
                return;
            }
            if (rows.size() > TX_RENDER_LIMIT)
                list.getChildren().add(muted("Showing the newest " + TX_RENDER_LIMIT + " matches. Switch to Table for all results."));
            var visibleRows = rows.subList(0, Math.min(rows.size(), TX_RENDER_LIMIT));
            list.getChildren().add(rowsView.cards(visibleRows, tokenSymbols, networks, selectedTransactionId,
                    tx -> showTransactionDetails(tx, tokenSymbols)));
        } catch (Exception e) {
            list.getChildren().add(muted("Could not load transactions: " + rootMessage(e)));
        }
    }

    private void showTransactionDetails(Repository.Tx tx, Map<String, String> symbols) {
        selectedTransactionId = tx == null ? null : tx.id();
        transactionDetails.getChildren().clear();
        transactionDetails.setVisible(tx != null);
        transactionDetails.setManaged(tx != null);
        if (tx != null) transactionDetails.getChildren().add(rowsView.details(tx, symbols, () -> {
            showTransactionDetails(null, symbols);
            if (transactionTable != null) transactionTable.getSelectionModel().clearSelection();
            else renderTransactionList(transactionList);
        }));
    }

    private void pollPendingTransactions() {
        pollPendingTransactions(false);
    }

    /**
     * @param anyPage also run while another page (the Simulations summary) needs fresh statuses
     */
    void pollPendingTransactions(boolean anyPage) {
        if ((!anyPage && !app.isCurrentPage(Page.TRANSACTIONS)) || !txPollInFlight.compareAndSet(false, true)) return;
        CompletableFuture.runAsync(() -> {
            boolean refresh = history.pollPending();
            Platform.runLater(() -> {
                txPollInFlight.set(false);
                if (refresh && app.isCurrentPage(Page.TRANSACTIONS)) renderTransactionList(transactionList);
                if (refresh && app.isCurrentPage(Page.SIMULATIONS)) app.refreshSimulationSummary();
            });
        });
    }

    /**
     * Reads the transfers each wallet RECEIVED from the chain (Esplora / rippled / Solana RPC / EVM history API)
     * and stores them as direction IN. Sequential with small gaps so public APIs are not hammered.
     */
    private void syncIncoming(boolean manual) {
        if (!incomingSyncInFlight.compareAndSet(false, true)) {
            if (manual) app.notifyStatus("Incoming sync is already running…");
            return;
        }
        if (manual) app.notifyStatus("Syncing incoming transfers…");
        if (incomingSyncLabel != null) incomingSyncLabel.setText("Incoming: syncing…");
        CompletableFuture.runAsync(() -> {
            var result = history.syncIncoming();
            int changedCount = result.updated(), nets = result.checked();
            List<String> errs = result.problems();
            Platform.runLater(() -> {
                incomingSyncInFlight.set(false);
                String time = java.time.LocalTime.now().withNano(0).toString();
                if (incomingSyncLabel != null && app.isCurrentPage(Page.TRANSACTIONS))
                    incomingSyncLabel.setText("Incoming: checked " + time + " · " + nets + " wallet/network pairs · "
                            + changedCount + " updated" + (errs.isEmpty() ? "" : " · " + errs.size() + " source(s) failed"));
                if (changedCount > 0) {
                    lastIncoming = result.incoming();
                    if (app.isCurrentPage(Page.TRANSACTIONS)) renderTransactionList(transactionList);
                }
                if (!errs.isEmpty() && manual)
                    app.error("Some incoming sources could not be read:\n" + String.join("\n", errs));
                else if (manual)
                    app.notifyStatus("Incoming sync done: " + changedCount + " updated from " + nets + " wallet/network pair(s).");
            });
        });
    }

    /**
     * The transactions the page currently shows: All/Incoming/Outgoing switch plus search and filters.
     */
    private List<Repository.Tx> visibleTransactions() throws Exception {
        var all = Repository.transactions();
        var symbols = tokenSymbolsFor(all);
        var rows = all.stream().filter(directionFilter::matches)
                .filter(t -> matchesTxFilters(t, symbols)).toList();
        return historyView == HistoryView.TABLE ? TransactionRowsView.sortedForExport(rows, tableSort) : rows;
    }

    /**
     * Exports the filtered result in the current view order.
     */
    private void exportTransactions() {
        List<Repository.Tx> rows;
        int total;
        try {
            rows = visibleTransactions();
            total = Repository.transactions().size();
        } catch (Exception e) {
            app.error(rootMessage(e));
            return;
        }
        if (rows.isEmpty()) {
            app.error("Nothing to export: no transactions match the current search and filters.");
            return;
        }
        FileChooser fc = new FileChooser();
        fc.setTitle("Export " + rows.size() + " of " + total + " transactions");
        fc.setInitialFileName("chainforge-transactions" + (rows.size() < total ? "-filtered" : "") + ".csv");
        File f = fc.showSaveDialog(app.window());
        if (f == null) return;
        try {
            StringBuilder b = new StringBuilder("id,direction,network,hash,from,to,amount,asset,fee,status,error,created\n");
            for (var t : rows)
                b.append(csv(t.id() + "")).append(',').append(csv(t.direction())).append(',').append(csv(t.network())).append(',').append(csv(t.hash())).append(',').append(csv(t.from())).append(',').append(csv(t.to())).append(',').append(csv(t.amount())).append(',').append(csv(t.asset())).append(',').append(csv(t.fee())).append(',').append(csv(t.status())).append(',').append(csv(t.error())).append(',').append(csv(t.created())).append('\n');
            Files.writeString(f.toPath(), b.toString());
            app.alert("Export complete", rows.size() + " of " + total + " transactions exported" + (rows.size() < total ? " (current search and filters applied)" : "") + ".\n\n" + f.getAbsolutePath());
        } catch (Exception e) {
            app.error(e.getMessage());
        }
    }

    private void showIncomingSyncDetails() {
        try {
            var lines = history.syncDetails();
            app.alert("Incoming sync details", lines.isEmpty() ? "No wallet and network pairs available." : String.join("\n", lines));
        } catch (Exception ex) {
            app.error(rootMessage(ex));
        }
    }

    private void lookupIncomingTransaction() {
        try {
            var networks = Repository.networks().stream().filter(n -> n.familyType() == ChainFamily.EVM).toList();
            if (networks.isEmpty()) throw new IllegalStateException("Configure an EVM network first.");
            ComboBox<String> network = new ComboBox<>();
            network.getItems().setAll(networks.stream().map(Repository.Network::key).toList());
            network.setCellFactory(list -> filterCell(TransactionRowsView::networkNameOrKey));
            network.setButtonCell(filterCell(TransactionRowsView::networkNameOrKey));
            network.setValue(network.getItems().contains(txNetworkFilter) ? txNetworkFilter : network.getItems().getFirst());
            TextField hash = new TextField();
            hash.setPromptText("0x…");
            Dialog<ButtonType> dialog = new Dialog<>();
            app.styleDialog(dialog);
            dialog.setTitle("Find incoming EVM transaction");
            dialog.setHeaderText("Search by transaction hash");
            dialog.getDialogPane().setContent(new VBox(10, fieldCard("Network", network), fieldCard("Transaction hash", hash)));
            dialog.getDialogPane().setPrefWidth(560);
            ButtonType find = new ButtonType("Find transaction", ButtonBar.ButtonData.OK_DONE);
            dialog.getDialogPane().getButtonTypes().addAll(find, ButtonType.CANCEL);
            if (dialog.showAndWait().orElse(ButtonType.CANCEL) != find) return;
            var selected = networkByKey(network.getValue());
            String value = hash.getText().trim();
            app.notifyStatus("Looking up incoming transaction…");
            CompletableFuture.supplyAsync(() -> {
                try {
                    return history.lookupIncoming(selected, value);
                } catch (Exception ex) {
                    throw new java.util.concurrent.CompletionException(ex);
                }
            }).whenComplete((count, failure) -> Platform.runLater(() -> {
                if (failure != null) {
                    app.notifyStatus("Transaction lookup failed.");
                    app.error(rootMessage(failure));
                } else {
                    if (app.isCurrentPage(Page.TRANSACTIONS)) renderTransactionList(transactionList);
                    String message = count == 0 ? "Matching transfers are already in history." : count + " incoming transfer(s) imported.";
                    app.notifyStatus(message);
                    if (app.isCurrentPage(Page.TRANSACTIONS) && app.confirm("Incoming transfer found", message + "\nShow this hash in Transactions?")) {
                        directionFilter = DirectionFilter.INCOMING;
                        txSearch = value;
                        txNetworkFilter = selected.key();
                        txAssetFilter = null;
                        txStatusFilter = StatusFilter.ANY;
                        txFrom = txTo = null;
                        app.showPage(Page.TRANSACTIONS);
                    }
                }
            }));
        } catch (Exception ex) {
            app.error(rootMessage(ex));
        }
    }

    void onExit() {
        if (searchDebounce != null) {
            searchDebounce.stop();
            searchDebounce = null;
        }
        if (transactionPolling != null) {
            transactionPolling.stop();
            transactionPolling = null;
        }
        if (incomingSyncTimer != null) {
            incomingSyncTimer.stop();
            incomingSyncTimer = null;
        }
    }
}
