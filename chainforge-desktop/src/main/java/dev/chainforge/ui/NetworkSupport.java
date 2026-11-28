package dev.chainforge.ui;

import dev.chainforge.bitcoin.BitcoinKeys;
import dev.chainforge.core.ChainFamily;
import dev.chainforge.data.Repository;
import dev.chainforge.evm.EvmAdapter;
import dev.chainforge.solana.SolanaKeys;
import dev.chainforge.xrp.XrpKeys;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.chainforge.ui.ViewSupport.shortHash;

final class NetworkSupport {
    static final String ETHEREUM_MAINNET_KEY = "ethereum-mainnet";
    private static final String ETHEREUM_SEPOLIA_KEY = "ethereum-sepolia";
    private static final Map<String, String> BUILT_IN_EXPLORERS = Map.of(
            "bitcoin-testnet", "https://mempool.space/testnet/tx/%s",
            "bitcoin-mainnet", "https://mempool.space/tx/%s",
            "solana-devnet", "https://explorer.solana.com/tx/%s?cluster=devnet",
            "solana-mainnet", "https://explorer.solana.com/tx/%s",
            ETHEREUM_MAINNET_KEY, "https://etherscan.io/tx/%s",
            "xrp-testnet", "https://testnet.xrpl.org/transactions/%s",
            "xrp-mainnet", "https://livenet.xrpl.org/transactions/%s",
            ETHEREUM_SEPOLIA_KEY, "https://sepolia.etherscan.io/tx/%s");

    private NetworkSupport() {
    }

    static Repository.Network networkByKey(String key) throws Exception {
        for (var n : Repository.networks()) if (n.key().equals(key)) return n;
        throw new IllegalArgumentException("Unknown network: " + key);
    }

    /**
     * Enabled networks this wallet can operate on (Bitcoin wallets only match their own network by address prefix).
     */
    static List<Repository.Network> walletNetworks(Repository.Wallet w) {
        try {
            return Repository.networks().stream().filter(x -> x.enabled() && walletMatchesNetwork(w, x)).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    static boolean walletMatchesNetwork(Repository.Wallet w, Repository.Network n) {
        if (!w.family().equalsIgnoreCase(n.family())) return false;
        if (n.familyType() == ChainFamily.BITCOIN)
            return (BitcoinKeys.networkOfAddress(w.address()) == org.bitcoinj.base.BitcoinNetwork.MAINNET) == !n.testnet();
        return true;
    }

    static Optional<Repository.Token> findToken(String contract) {
        try {
            for (var n : Repository.networks())
                for (var t : Repository.tokens(n.key()))
                    if (t.contract().equalsIgnoreCase(contract)) return Optional.of(t);
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    static String explorerTxUrl(String networkKey, String hash) {
        String explorer = BUILT_IN_EXPLORERS.get(networkKey);
        if (explorer != null) return explorer.formatted(hash);
        try {
            String base = networkByKey(networkKey).explorer();
            if (base != null && !base.isBlank()) return base.trim().replaceAll("/+$", "") + "/tx/" + hash;
        } catch (Exception ignored) {
        }
        return BUILT_IN_EXPLORERS.get(ETHEREUM_SEPOLIA_KEY).formatted(hash);
    }

    /**
     * Ticker of a network's native coin (AVAX on Avalanche, ETH on Ethereum/Sepolia, ...).
     */
    static String nativeAssetFor(Repository.Network n) {
        return n.nativeSymbol() == null || n.nativeSymbol().isBlank() ? n.familyType().nativeSymbol() : n.nativeSymbol();
    }

    static void validateAddressForNetwork(Repository.Network n, String a) {
        if (n == null) throw new IllegalArgumentException("Select a network.");
        switch (n.familyType()) {
            case EVM -> validateEvmAddress(a);
            case SOLANA -> SolanaKeys.validateAddress(a);
            case BITCOIN -> BitcoinKeys.validateAddress(a, BitcoinKeys.network(n.testnet()));
            case XRP -> XrpKeys.normalizeForNetwork(a, n.testnet());
            default -> throw new IllegalArgumentException("This network family is not enabled yet.");
        }
    }

    /**
     * Validates a recipient for a network and returns the value to store. On XRP networks an optional destination tag
     * is folded into an X-address (the standard single-string "address + tag" encoding); other networks reject a tag.
     */
    static String storedRecipient(Repository.Network n, String address, String tag) {
        if (n == null) throw new IllegalArgumentException("Select a network.");
        String a = address == null ? "" : address.trim();
        boolean hasTag = tag != null && !tag.isBlank();
        if (n.familyType() == ChainFamily.XRP) {
            if (hasTag) {
                if (XrpKeys.isXAddress(a))
                    throw new IllegalArgumentException("This X-address already contains a destination tag; leave the tag field empty.");
                return XrpKeys.encode(a, XrpKeys.parseTag(tag), n.testnet());
            }
            return XrpKeys.normalizeForNetwork(a, n.testnet());
        }
        if (hasTag) throw new IllegalArgumentException("Destination tags are only used on XRP Ledger networks.");
        validateAddressForNetwork(n, a);
        return a;
    }

    /**
     * Readable recipient text: XRP X-addresses are shown as "rXXXX · tag N", everything else unchanged.
     */
    static String recipientDisplay(String address) {
        return XrpKeys.isXAddress(address) ? XrpKeys.display(address) : address;
    }

    static String shortRecipient(String address) {
        if (!XrpKeys.isXAddress(address)) return shortHash(address);
        try {
            var d = XrpKeys.parseDestination(address);
            return shortHash(d.classic()) + (d.tag() == null ? "" : " #" + d.tag());
        } catch (RuntimeException e) {
            return shortHash(address);
        }
    }

    static void validateEvmAddress(String a) {
        if (EvmAdapter.isInvalidAddress(a))
            throw new IllegalArgumentException("Invalid EVM address. Expected 0x followed by 40 hexadecimal characters.");
    }

    static String assetLabel(String asset) {
        if (!EvmAdapter.isToken(asset)) return asset;
        String contract = EvmAdapter.tokenContract(asset);
        try {
            return findToken(contract).map(t -> t.symbol() + " · " + t.name()).orElse("ERC-20 · " + shortHash(contract));
        } catch (Exception e) {
            return "ERC-20 · " + shortHash(contract);
        }
    }
}
