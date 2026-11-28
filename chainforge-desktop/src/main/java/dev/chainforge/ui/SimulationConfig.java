package dev.chainforge.ui;

import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

record SimulationConfig(long minDelayMillis, long maxDelayMillis, boolean pilot, boolean bitcoinBatch) {
    static final int DEFAULT_MIN_DELAY_SECONDS = 5;
    static final int DEFAULT_MAX_DELAY_SECONDS = 20;
    private static final String OPTION_SEPARATOR = ";";
    private static final String RANGE_SEPARATOR = "..";
    private static final String DELAY = "delayMs=";
    private static final String PILOT = "pilot=";
    private static final String BITCOIN_BATCH = "bitcoinBatch=";

    String encode() {
        return DELAY + minDelayMillis + RANGE_SEPARATOR + maxDelayMillis + OPTION_SEPARATOR
                + PILOT + pilot + OPTION_SEPARATOR + BITCOIN_BATCH + bitcoinBatch;
    }

    static boolean isBitcoinBatch(String config) {
        for (String option : options(config))
            if (option.equals(BITCOIN_BATCH + true)) return true;
        return false;
    }

    static SimulationConfig decode(String config) {
        long low = TimeUnit.SECONDS.toMillis(DEFAULT_MIN_DELAY_SECONDS);
        long high = TimeUnit.SECONDS.toMillis(DEFAULT_MAX_DELAY_SECONDS);
        boolean pilot = false, bitcoinBatch = false;
        for (String option : options(config)) {
            if (option.startsWith(DELAY)) {
                String[] range = option.substring(DELAY.length()).split(Pattern.quote(RANGE_SEPARATOR));
                if (range.length == 2) {
                    low = Long.parseLong(range[0]);
                    high = Long.parseLong(range[1]);
                }
            } else if (option.equals(PILOT + true)) pilot = true;
            else if (option.equals(BITCOIN_BATCH + true)) bitcoinBatch = true;
        }
        return new SimulationConfig(low, high, pilot, bitcoinBatch);
    }

    private static String[] options(String config) {
        return config == null ? new String[0] : config.split(OPTION_SEPARATOR);
    }
}
