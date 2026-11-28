package dev.chainforge.ui;

enum Page {
    OVERVIEW("Overview", "◫"),
    WALLETS("Wallets", "▣"),
    NETWORKS("Networks", "◎"),
    RECIPIENTS("Recipients", "⇢"),
    TRANSACTIONS("Transactions", "≋"),
    SIMULATIONS("Simulations", "◷"),
    SETTINGS("Settings", "⚙");

    private final String label;
    private final String icon;

    Page(String label, String icon) {
        this.label = label;
        this.icon = icon;
    }

    String menuText() {
        return icon + "   " + label;
    }
}
