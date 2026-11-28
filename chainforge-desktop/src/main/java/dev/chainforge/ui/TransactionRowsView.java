package dev.chainforge.ui;

import dev.chainforge.core.TransactionDirection;
import dev.chainforge.data.Repository;
import dev.chainforge.evm.EvmAdapter;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Consumer;

import static dev.chainforge.ui.NetworkSupport.*;
import static dev.chainforge.ui.ViewSupport.*;

final class TransactionRowsView {
    private final MainView app;

    TransactionRowsView(MainView app) {
        this.app = app;
    }

    record Sort(String column, TableColumn.SortType direction) {
    }

    GridPane cards(List<Repository.Tx> rows, Map<String, String> tokenSymbols, Map<String, String> networks,
                   Long selected, Consumer<Repository.Tx> select) {
        List<Region> cards = new ArrayList<>();
        var selectedCard = new javafx.beans.property.SimpleObjectProperty<Region>();
        for (var tx : rows) {
            boolean incoming = tx.directionType() == TransactionDirection.IN;
            VBox card = new VBox(10);
            card.getStyleClass().add("transaction-card");
            if (selected != null && selected == tx.id()) {
                selectedCard.set(card);
                card.getStyleClass().add("transaction-card-selected");
            }
            card.setPrefWidth(315);
            HBox badges = new HBox(6, badge(incoming ? "↓ IN" : "↑ OUT", incoming ? "tx-dir-in" : "tx-dir-out"),
                    badge(safe(tx.status()), statusStyle(tx.status())));
            Label amount = new Label((incoming ? "+" : "") + safe(tx.amount()) + " " + txAssetLabel(tx, tokenSymbols));
            amount.getStyleClass().add("transaction-card-amount");
            amount.setWrapText(true);
            VBox.setVgrow(amount, Priority.ALWAYS);
            Label metadata = muted(networks.get(tx.network()) + " · " + safe(tx.created()) + " UTC");
            metadata.setWrapText(true);
            Button details = new Button("View details");
            details.getStyleClass().add("secondary");
            details.setOnAction(e -> {
                var previous = selectedCard.get();
                if (previous != null) previous.getStyleClass().remove("transaction-card-selected");
                card.getStyleClass().add("transaction-card-selected");
                selectedCard.set(card);
                select.accept(tx);
            });
            card.getChildren().addAll(badges, amount, metadata, details);
            cards.add(card);
        }
        return alignedCardRows(cards, 315, 14);
    }

    VBox details(Repository.Tx tx, Map<String, String> symbols, Runnable close) {
        VBox detail = ViewSupport.panel();
        detail.getStyleClass().add("transaction-inspector");
        detail.setMinWidth(280);
        detail.setPrefWidth(315);
        detail.setMaxWidth(315);
        Button dismiss = new Button("×");
        dismiss.setAccessibleText("Close transaction details");
        dismiss.setTooltip(new Tooltip("Close transaction details"));
        dismiss.getStyleClass().addAll("secondary", "inspector-dismiss");
        dismiss.setOnAction(e -> close.run());
        Region gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        HBox header = new HBox(8, section("TRANSACTION DETAILS"), gap, dismiss);
        header.setAlignment(Pos.CENTER_LEFT);

        boolean incoming = tx.directionType() == TransactionDirection.IN;
        Label amount = new Label((incoming ? "+" : "") + safe(tx.amount()) + " " + txAssetLabel(tx, symbols));
        amount.getStyleClass().add("transaction-card-amount");
        amount.setWrapText(true);
        detail.getChildren().addAll(header, amount,
                new HBox(6, badge(incoming ? "↓ IN" : "↑ OUT", incoming ? "tx-dir-in" : "tx-dir-out"),
                        badge(safe(tx.status()), statusStyle(tx.status()))),
                transactionField("Network", networkNameOrKey(tx.network()), false),
                transactionField("From", safe(tx.from()), true),
                transactionField("To", recipientDisplay(safe(tx.to())), true));
        String asset = safe(tx.asset());
        if (EvmAdapter.isToken(asset))
            detail.getChildren().add(transactionField("Token contract", EvmAdapter.tokenContract(asset), true));
        if (tx.hash() != null && !tx.hash().isBlank()) {
            detail.getChildren().add(transactionField("Transaction hash", tx.hash(), false));
            Button copy = new Button("Copy hash");
            copy.getStyleClass().add("secondary");
            copy.setOnAction(e -> app.copyToClipboard(tx.hash(), "Transaction hash copied."));
            Button explorer = new Button("Open in explorer");
            explorer.getStyleClass().add("secondary");
            explorer.setOnAction(e -> app.openExplorer(explorerTxUrl(tx.network(), tx.hash())));
            detail.getChildren().add(new FlowPane(6, 6, copy, explorer));
        }
        detail.getChildren().add(transactionField("Created (UTC)", safe(tx.created()), false));
        if (tx.fee() != null && !tx.fee().isBlank()) detail.getChildren().add(transactionField("Fee", tx.fee(), false));
        if (tx.error() != null && !tx.error().isBlank())
            detail.getChildren().add(transactionField("Error details", tx.error(), false));
        return detail;
    }

    private static Label badge(String value, String style) {
        Label label = new Label(value);
        label.getStyleClass().add(style);
        label.setMinWidth(Region.USE_PREF_SIZE);
        return label;
    }

    /**
     * Asset as the user knows it: ETH / AVAX / BTC..., a tracked token's symbol, or "ERC20 · 0x12…ab" for unknown tokens.
     */
    static String txAssetLabel(Repository.Tx t, Map<String, String> tokenSymbols) {
        String asset = safe(t.asset());
        if (!EvmAdapter.isToken(asset)) return asset;
        String contract = EvmAdapter.tokenContract(asset);
        String sym = tokenSymbols.getOrDefault(t.network() + "|" + contract.toLowerCase(Locale.ROOT), t.tokenSymbol());
        return sym != null ? sym : "ERC20 · " + shortHash(contract);
    }

    static String networkNameOrKey(String key) {
        try {
            return networkByKey(key).name();
        } catch (Exception e) {
            return key;
        }
    }

    TableView<Repository.Tx> table(List<Repository.Tx> rows, Map<String, String> tokenSymbols,
                                   Map<String, String> networkNames, Long selected, Sort previousSort,
                                   Consumer<Repository.Tx> select, Consumer<Sort> saveSort) {
        TableView<Repository.Tx> table = new TableView<>();
        table.getStyleClass().add("transaction-table");
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setFixedCellSize(42);
        table.setMinWidth(0);
        table.setPrefHeight(34 + 42 * Math.min(rows.size(), 12));

        var network = transactionColumn("Network", 115, t -> networkNames.get(t.network()));
        network.visibleProperty().bind(table.widthProperty().greaterThanOrEqualTo(560));
        var timestamp = transactionColumn("Created (UTC)", 133, t -> safe(t.created()));
        timestamp.setId("date");
        timestamp.setSortable(true);
        var amount = new TableColumn<Repository.Tx, Repository.Tx>("Amount");
        amount.setId("amount");
        amount.setPrefWidth(115);
        amount.setCellValueFactory(cell -> new javafx.beans.property.ReadOnlyObjectWrapper<>(cell.getValue()));
        amount.setComparator(Comparator.comparing(tx -> numericAmount(tx.amount()), Comparator.nullsLast(BigDecimal::compareTo)));
        amount.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(Repository.Tx tx, boolean empty) {
                super.updateItem(tx, empty);
                setText(empty || tx == null ? null : safe(tx.amount()) + " " + txAssetLabel(tx, tokenSymbols));
            }
        });
        table.getColumns().addAll(List.of(
                transactionBadgeColumn("Direction", 72, Repository.Tx::direction,
                        value -> TransactionDirection.fromCode(value) == TransactionDirection.IN ? "↓ IN" : "↑ OUT",
                        value -> TransactionDirection.fromCode(value) == TransactionDirection.IN ? "tx-dir-in" : "tx-dir-out"),
                network, amount,
                transactionBadgeColumn("Status", 89, t -> safe(t.status()),
                        value -> value.toUpperCase(Locale.ROOT), ViewSupport::statusStyle),
                timestamp,
                hashColumn()
        ));
        table.getItems().setAll(rows);
        if (previousSort != null) {
            var column = "amount".equals(previousSort.column()) ? amount : timestamp;
            column.setSortType(previousSort.direction());
            table.getSortOrder().add(column);
        }
        if (selected != null)
            rows.stream().filter(tx -> tx.id() == selected).findFirst().ifPresent(table.getSelectionModel()::select);
        table.getSelectionModel().selectedItemProperty().addListener((observable, previous, tx) -> {
            if (tx != null) select.accept(tx);
        });
        table.setSortPolicy(source -> {
            var order = source.getSortOrder();
            if (order.isEmpty()) {
                Repository.Tx selection = source.getSelectionModel().getSelectedItem();
                source.getItems().setAll(rows);
                if (selection != null) source.getSelectionModel().select(selection);
                saveSort.accept(null);
                return true;
            }
            saveSort.accept(new Sort(order.getFirst().getId(), order.getFirst().getSortType()));
            return TableView.DEFAULT_SORT_POLICY.call(source);
        });
        return table;
    }

    private TableColumn<Repository.Tx, Repository.Tx> hashColumn() {
        var column = new TableColumn<Repository.Tx, Repository.Tx>("Hash");
        column.setPrefWidth(90);
        column.setSortable(false);
        column.setCellValueFactory(cell -> new javafx.beans.property.ReadOnlyObjectWrapper<>(cell.getValue()));
        column.setCellFactory(c -> new TableCell<>() {
            private final Hyperlink link = new Hyperlink();
            private final Tooltip tooltip = new Tooltip();

            @Override
            protected void updateItem(Repository.Tx tx, boolean empty) {
                super.updateItem(tx, empty);
                setGraphic(null);
                setText(null);
                link.setOnAction(null);
                if (empty || tx == null) return;
                if (tx.hash() == null || tx.hash().isBlank()) {
                    setText("—");
                    return;
                }
                link.setText(shortHash(tx.hash()));
                tooltip.setText(tx.hash());
                link.setTooltip(tooltip);
                link.setOnAction(e -> app.openExplorer(explorerTxUrl(tx.network(), tx.hash())));
                setGraphic(link);
            }
        });
        return column;
    }

    static BigDecimal numericAmount(String value) {
        if (value == null) return null;
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static List<Repository.Tx> sortedForExport(List<Repository.Tx> rows, Sort sort) {
        if (sort == null) return rows;
        Comparator<Repository.Tx> comparator = "amount".equals(sort.column())
                ? Comparator.comparing(tx -> numericAmount(tx.amount()), Comparator.nullsLast(BigDecimal::compareTo))
                : Comparator.comparing(tx -> safe(tx.created()));
        if (sort.direction() == TableColumn.SortType.DESCENDING) comparator = comparator.reversed();
        return rows.stream().sorted(comparator).toList();
    }

    private static TableColumn<Repository.Tx, String> transactionBadgeColumn(
            String title, int width, java.util.function.Function<Repository.Tx, String> value,
            java.util.function.Function<String, String> text, java.util.function.Function<String, String> style) {
        TableColumn<Repository.Tx, String> column = transactionColumn(title, width, value);
        column.setCellFactory(c -> new TableCell<>() {
            private final Label badge = new Label();

            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                badge.setText(text.apply(item));
                badge.getStyleClass().setAll("label", style.apply(item));
                setGraphic(badge);
            }
        });
        return column;
    }

    private static TableColumn<Repository.Tx, String> transactionColumn(String title, int width,
                                                                        java.util.function.Function<Repository.Tx, String> value) {
        TableColumn<Repository.Tx, String> column = new TableColumn<>(title);
        column.setPrefWidth(width);
        column.setSortable(false);
        column.setCellValueFactory(cell -> new javafx.beans.property.ReadOnlyStringWrapper(value.apply(cell.getValue())));
        column.setCellFactory(c -> new TableCell<>() {
            private final Tooltip tooltip = new Tooltip();

            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty ? null : item);
                tooltip.setText(item);
                setTooltip(empty || item == null || item.isBlank() ? null : tooltip);
            }
        });
        return column;
    }

    private VBox transactionField(String title, String value, boolean copyable) {
        VBox field = new VBox(5);
        field.setMaxWidth(Double.MAX_VALUE);

        Label caption = new Label(title);
        caption.getStyleClass().add("network-detail-label");

        HBox valueRow = new HBox(8);
        valueRow.setAlignment(Pos.TOP_LEFT);
        Label content = new Label(value);
        content.getStyleClass().add("transaction-detail-value");
        content.setWrapText(true);
        content.setMaxWidth(Double.MAX_VALUE);
        content.setMinWidth(0);
        content.setTooltip(new Tooltip(value));
        HBox.setHgrow(content, Priority.ALWAYS);
        valueRow.getChildren().add(content);

        if (copyable && value != null && !value.isBlank() && !"—".equals(value)) {
            Button copy = new Button("Copy");
            copy.getStyleClass().add("secondary");
            copy.setMinWidth(Region.USE_PREF_SIZE);
            copy.setOnAction(e -> app.copyToClipboard(value, title + " copied."));
            valueRow.getChildren().add(copy);
        }

        field.getChildren().addAll(caption, valueRow);
        return field;
    }
}
