package dev.chainforge.core;

import java.util.Locale;

public enum TransactionStatus {
    PLANNED, SUBMITTING, SUBMITTED, PENDING, CONFIRMED, SUCCESS, FAILED, UNKNOWN, UNRECOGNIZED;

    public boolean isConfirmed() {
        return this == CONFIRMED || this == SUCCESS;
    }

    public boolean isPending() {
        return this == PENDING || this == SUBMITTED;
    }

    public boolean needsReview() {
        return this == UNKNOWN || this == SUBMITTING;
    }

    public boolean isTerminal() {
        return isConfirmed() || this == FAILED;
    }

    public static TransactionStatus fromCode(String code) {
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
