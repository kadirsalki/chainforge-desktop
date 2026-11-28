package dev.chainforge.ui;

import dev.chainforge.core.AdapterFactory;
import dev.chainforge.core.ChainAdapter;
import dev.chainforge.core.ChainFamily;
import dev.chainforge.core.TransactionDirection;
import dev.chainforge.core.TransactionStatus;
import dev.chainforge.data.Repository;
import dev.chainforge.evm.EvmAdapter;

import java.util.*;
import java.util.function.Function;

import static dev.chainforge.ui.NetworkSupport.nativeAssetFor;
import static dev.chainforge.ui.NetworkSupport.walletMatchesNetwork;
import static dev.chainforge.ui.ViewSupport.*;

final class TransactionHistory {
    private static final long INCOMING_REQUEST_GAP_MILLIS = 400;
    private final Function<Repository.Network, ChainAdapter> adapterFor;

    TransactionHistory(Function<Repository.Network, ChainAdapter> adapterFor) {
        this.adapterFor = adapterFor;
    }

    record SyncResult(Set<IncomingKey> incoming, int checked, List<String> problems) {
        int updated() {
            return incoming.size();
        }
    }

    record IncomingKey(String network, String hash, String recipient, String asset) {
        IncomingKey {
            if (EvmAdapter.isToken(asset)) asset = asset.toLowerCase(Locale.ROOT);
        }

        static IncomingKey from(Repository.Tx tx) {
            return new IncomingKey(tx.network(), tx.hash(), tx.to(), tx.asset());
        }
    }

    private record TransactionKey(String network, String hash) {
    }

    boolean pollPending() {
        boolean changed = false;
        try {
            Map<String, ChainAdapter> byKey = new HashMap<>();
            for (var net : Repository.networks()) {
                try {
                    if (AdapterFactory.isSupported(net)) byKey.put(net.key(), adapterFor.apply(net));
                } catch (Exception ignored) {
                }
            }
            Map<TransactionKey, ChainAdapter.StatusResult> results = new HashMap<>();
            for (var tx : Repository.transactions()) {
                TransactionStatus current = tx.statusType();
                if (tx.hash() == null || tx.hash().isBlank()) continue;
                boolean bitcoinOutput = ChainFamily.BITCOIN.nativeSymbol().equalsIgnoreCase(tx.asset()) && tx.directionType() == TransactionDirection.OUT;
                boolean unknown = current == TransactionStatus.UNKNOWN;
                if (!current.isPending() && !unknown) continue;
                ChainAdapter adapter = byKey.get(tx.network());
                if (adapter == null) continue;
                try {
                    var key = new TransactionKey(tx.network(), tx.hash());
                    ChainAdapter.StatusResult result = results.computeIfAbsent(key, ignored -> adapter.checkTransactionStatus(tx.hash()).join());
                    String next = safe(result.status()).toUpperCase(Locale.ROOT);
                    if (unknown && !TransactionStatus.fromCode(next).isTerminal())
                        continue;
                    String fee = result.fee() != null ? result.fee() : tx.fee();
                    if (!next.equals(current.name()) || !Objects.equals(fee, tx.fee()) || !Objects.equals(result.error(), tx.error())) {
                        changed |= bitcoinOutput ? Repository.updatePolledBitcoinOutputs(tx, next, fee, result.error())
                                : Repository.updatePolledTransaction(tx, next, fee, result.error());
                    }
                } catch (Exception ignored) {/* transient RPC failure: keep the last known status */}
            }
        } catch (Exception ignored) {
        }
        return changed;
    }

    SyncResult syncIncoming() {
        Set<IncomingKey> changed = new HashSet<>();
        int checked = 0;
        boolean scanComplete = false;
        List<String> problems = new ArrayList<>();
        Set<String> successfulNetworks = new HashSet<>(), failedNetworks = new HashSet<>();
        try {
            var networks = Repository.networks();
            for (var w : Repository.wallets()) {
                for (var net : incomingHistoryNetworks(w, networks)) {
                    if (!AdapterFactory.isSupported(net)) continue;
                    checked++;
                    int previousErrors = problems.size();
                    try {
                        var known = Repository.knownIncomingHashes(net.key(), w.address());
                        ChainAdapter adapter = adapterFor.apply(net);
                        var incoming = adapter instanceof EvmAdapter evm
                                ? evm.fetchIncoming(w.address(), Repository.tokens(net.key()).stream()
                                .map(t -> new EvmAdapter.TokenInfo(t.contract(), t.symbol(), t.decimals(), t.name()))
                                .toList(), ex -> problems.add(w.name() + " · " + net.name() + ": " + ex.getMessage()))
                                : adapter.fetchIncoming(w.address(), known);
                        for (var t : incoming.join()) {
                            if (t.from() != null && t.from().equalsIgnoreCase(w.address()))
                                continue; // sent to itself
                            String asset = ChainAdapter.NATIVE.equals(t.asset()) ? nativeAssetFor(net) : t.asset();
                            if (Repository.addIncomingTx(net.key(), t.hash(), t.from(), t.to(), t.amount(), asset, t.fee(), t.status(), t.timestamp(), t.tokenSymbol()))
                                changed.add(new IncomingKey(net.key(), t.hash(), t.to(), asset));
                        }
                    } catch (Exception ex) {
                        problems.add(w.name() + " · " + net.name() + ": " + rootMessage(ex));
                    }
                    if (problems.size() == previousErrors) successfulNetworks.add(net.key());
                    else failedNetworks.add(net.key());
                    Thread.sleep(INCOMING_REQUEST_GAP_MILLIS);
                }
            }
            scanComplete = true;
        } catch (Exception ex) {
            problems.add(rootMessage(ex));
        }
        if (scanComplete) {
            successfulNetworks.removeAll(failedNetworks);
            try {
                Repository.recordIncomingSync(successfulNetworks);
            } catch (Exception ex) {
                problems.add("Could not save sync history: " + rootMessage(ex));
            }
        }
        return new SyncResult(Set.copyOf(changed), checked, List.copyOf(problems));
    }

    List<String> syncDetails() throws Exception {
        var wallets = Repository.wallets();
        var history = Repository.incomingSyncHistory();
        Set<String> eligible = new HashSet<>();
        var networks = Repository.networks();
        for (var wallet : wallets)
            for (var network : incomingHistoryNetworks(wallet, networks)) eligible.add(network.key());
        return networks.stream().filter(n -> eligible.contains(n.key()))
                .map(n -> {
                    var when = history.get(n.key());
                    return n.name() + "  ·  " + (when == null ? "No successful sync yet" : localTime(when));
                }).toList();
    }

    int lookupIncoming(Repository.Network selected, String value) throws Exception {
        var wallets = Repository.wallets().stream().filter(w -> walletMatchesNetwork(w, selected))
                .map(Repository.Wallet::address).toList();
        var tokens = Repository.tokens(selected.key()).stream()
                .map(t -> new EvmAdapter.TokenInfo(t.contract(), t.symbol(), t.decimals(), t.name())).toList();
        var evm = (EvmAdapter) adapterFor.apply(selected);
        var found = evm.lookupIncoming(value, wallets, tokens);
        if (found.isEmpty()) throw new IllegalStateException(
                "No incoming native transfer or tracked token transfer matched a saved wallet on this network.");
        int changed = 0;
        for (var row : found) {
            String asset = ChainAdapter.NATIVE.equals(row.asset()) ? nativeAssetFor(selected) : row.asset();
            if (Repository.addIncomingTx(selected.key(), row.hash(), row.from(), row.to(), row.amount(),
                    asset, row.fee(), row.status(), row.timestamp(), row.tokenSymbol())) changed++;
        }
        return changed;
    }

    private List<Repository.Network> incomingHistoryNetworks(Repository.Wallet wallet, List<Repository.Network> networks) {
        return networks.stream()
                .filter(network -> network.enabled() || NetworkSupport.ETHEREUM_MAINNET_KEY.equals(network.key()))
                .filter(network -> walletMatchesNetwork(wallet, network))
                .toList();
    }
}
