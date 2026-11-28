package dev.chainforge.core;

public enum TransactionDirection {
    IN, OUT, UNRECOGNIZED;

    public static TransactionDirection fromCode(String code) {
        if (IN.name().equals(code)) return IN;
        if (OUT.name().equals(code)) return OUT;
        return UNRECOGNIZED;
    }
}
