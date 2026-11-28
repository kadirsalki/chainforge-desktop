package dev.chainforge.core;

import java.util.Locale;

public enum ChainFamily {
    EVM("ETH", 18),
    SOLANA("SOL", 9),
    BITCOIN("BTC", 8),
    XRP("XRP", 6),
    UNRECOGNIZED("ETH", 8);

    private final String nativeSymbol;
    private final int nativeDecimals;

    ChainFamily(String nativeSymbol, int nativeDecimals) {
        this.nativeSymbol = nativeSymbol;
        this.nativeDecimals = nativeDecimals;
    }

    public String nativeSymbol() {
        return nativeSymbol;
    }

    public int nativeDecimals() {
        return nativeDecimals;
    }

    public static ChainFamily fromCode(String code) {
        if (code != null) {
            try {
                return valueOf(code.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return UNRECOGNIZED;
            }
        }
        return UNRECOGNIZED;
    }
}
