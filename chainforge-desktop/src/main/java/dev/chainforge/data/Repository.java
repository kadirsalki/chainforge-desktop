package dev.chainforge.data;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public final class Repository {
    private Repository() {
    }

    public record Wallet(long id, String name, String family, String address, byte[] encrypted, byte[] salt) {
    }

    public record Recipient(long id, String network, String label, String address, long groupId) {
        public String toString() {
            return (label == null || label.isBlank() ? "Recipient" : label) + " · " + address;
        }
    }

    public record RecipientGroup(long id, String network, String name, int count) {
        public String toString() {
            return name + " · " + count + " addresses";
        }
    }

    public record Tx(long id, String network, String hash, String from, String to, String amount, String asset,
                     String fee, String status, String error, String created, String direction, String tokenSymbol) {
    }

    public record Network(long id, String name, String family, String key, String chainId, String rpc, String explorer,
                          boolean testnet, boolean enabled, String nativeSymbol) {
    }

    /**
     * Ticker of the native coin when a network row has none stored (ETH for any EVM chain, SOL, BTC, XRP).
     */
    public static String defaultSymbol(String family) {
        if (family == null) return "ETH";
        return switch (family.toUpperCase()) {
            case "SOLANA" -> "SOL";
            case "BITCOIN" -> "BTC";
            case "XRP" -> "XRP";
            default -> "ETH";
        };
    }

    public record Token(long id, String network, String contract, String symbol, String name, int decimals) {
        public String toString() {
            return symbol + " · " + contract.substring(0, 8) + "…" + contract.substring(contract.length() - 6);
        }
    }

    public static List<Wallet> wallets() throws SQLException {
        var out = new ArrayList<Wallet>();
        try (var c = Database.connect(); var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM wallets ORDER BY id DESC")) {
            while (r.next())
                out.add(new Wallet(r.getLong("id"), r.getString("name"), r.getString("chain_family"), r.getString("address"), r.getBytes("encrypted_private_key"), r.getBytes("salt")));
        }
        return out;
    }

    public static void addWallet(String name, String family, String address, byte[] encrypted, byte[] salt) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT INTO wallets(name,chain_family,address,encrypted_private_key,salt) VALUES(?,?,?,?,?)")) {
            p.setString(1, name);
            p.setString(2, family);
            p.setString(3, address);
            p.setBytes(4, encrypted);
            p.setBytes(5, salt);
            p.executeUpdate();
        }
    }

    public static void deleteWallet(long id) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("DELETE FROM wallets WHERE id=?")) {
            p.setLong(1, id);
            p.executeUpdate();
        }
    }

    public static List<RecipientGroup> recipientGroups(String network) throws SQLException {
        var out = new ArrayList<RecipientGroup>();
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT g.id,g.network_key,g.name,COUNT(r.id) AS n FROM recipient_groups g LEFT JOIN recipients r ON r.group_id=g.id WHERE g.network_key=? GROUP BY g.id ORDER BY g.name")) {
            p.setString(1, network);
            try (var r = p.executeQuery()) {
                while (r.next()) out.add(new RecipientGroup(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4)));
            }
        }
        return out;
    }

    public static long createRecipientGroup(String network, String name) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT INTO recipient_groups(name,network_key) VALUES(?,?)", Statement.RETURN_GENERATED_KEYS)) {
            p.setString(1, name);
            p.setString(2, network);
            p.executeUpdate();
            try (var k = p.getGeneratedKeys()) {
                return k.next() ? k.getLong(1) : -1;
            }
        }
    }

    /**
     * Deletes a recipient group together with all of its recipients (one transaction), so the
     * addresses become free to be imported into another group. Returns the number of removed recipients.
     */
    public static int deleteRecipientGroup(long groupId) throws SQLException {
        try (var c = Database.connect()) {
            c.setAutoCommit(false);
            try {
                int removed;
                try (var p = c.prepareStatement("DELETE FROM recipients WHERE group_id=?")) {
                    p.setLong(1, groupId);
                    removed = p.executeUpdate();
                }
                try (var p = c.prepareStatement("DELETE FROM recipient_groups WHERE id=?")) {
                    p.setLong(1, groupId);
                    p.executeUpdate();
                }
                c.commit();
                return removed;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public static List<Recipient> recipients(String network) throws SQLException {
        return recipients(network, null);
    }

    public static List<Recipient> recipients(String network, Long groupId) throws SQLException {
        var out = new ArrayList<Recipient>();
        String q = "SELECT * FROM recipients WHERE network_key=?" + (groupId == null ? "" : " AND group_id=?") + " ORDER BY id DESC";
        try (var c = Database.connect(); var p = c.prepareStatement(q)) {
            p.setString(1, network);
            if (groupId != null) p.setLong(2, groupId);
            try (var r = p.executeQuery()) {
                while (r.next())
                    out.add(new Recipient(r.getLong("id"), r.getString("network_key"), r.getString("label"), r.getString("address"), r.getLong("group_id")));
            }
        }
        return out;
    }

    public static void addRecipient(String network, String label, String address) throws SQLException {
        long group;
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT id FROM recipient_groups WHERE network_key=? AND name='Default'")) {
            p.setString(1, network);
            try (var r = p.executeQuery()) {
                if (r.next()) group = r.getLong(1);
                else group = createRecipientGroup(network, "Default");
            }
        }
        addRecipient(network, group, label, address);
    }

    public static void addRecipient(String network, long groupId, String label, String address) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT OR IGNORE INTO recipients(network_key,label,address,group_id) VALUES(?,?,?,?)")) {
            p.setString(1, network);
            p.setString(2, label);
            p.setString(3, address);
            p.setLong(4, groupId);
            p.executeUpdate();
        }
    }

    public static void deleteRecipient(long id) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("DELETE FROM recipients WHERE id=?")) {
            p.setLong(1, id);
            p.executeUpdate();
        }
    }

    public static List<Tx> transactions() throws SQLException {
        var out = new ArrayList<Tx>();
        try (var c = Database.connect(); var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM transactions WHERE status <> 'PLANNED' ORDER BY created_at DESC, id DESC")) {
            while (r.next()) out.add(txFrom(r));
        }
        return out;
    }

    public static void recordIncomingSync(java.util.Set<String> networks) throws SQLException {
        if (networks.isEmpty()) return;
        try (var c = Database.connect(); var p = c.prepareStatement("""
                INSERT INTO incoming_sync_history(network_key,succeeded_at) VALUES(?,CURRENT_TIMESTAMP)
                ON CONFLICT(network_key) DO UPDATE SET succeeded_at=excluded.succeeded_at
                """)) {
            for (String network : networks) {
                p.setString(1, network);
                p.addBatch();
            }
            p.executeBatch();
        }
    }

    public static java.util.Map<String, String> incomingSyncHistory() throws SQLException {
        var history = new java.util.HashMap<String, String>();
        try (var c = Database.connect(); var s = c.createStatement();
             var r = s.executeQuery("SELECT network_key,succeeded_at FROM incoming_sync_history")) {
            while (r.next()) history.put(r.getString(1), r.getString(2));
        }
        return history;
    }

    private static Tx txFrom(java.sql.ResultSet r) throws SQLException {
        String dir = r.getString("direction");
        return new Tx(r.getLong("id"), r.getString("network_key"), r.getString("tx_hash"), r.getString("from_address"), r.getString("to_address"), r.getString("amount"), r.getString("asset"), r.getString("fee"), r.getString("status"), r.getString("error"), r.getString("created_at"), dir == null || dir.isBlank() ? "OUT" : dir, r.getString("token_symbol"));
    }

    /**
     * Transfers sent by one simulation batch, in execution order.
     */
    public static List<Tx> txsForJob(long jobId) throws SQLException {
        var out = new ArrayList<Tx>();
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT * FROM transactions WHERE job_id=? ORDER BY id ASC")) {
            p.setLong(1, jobId);
            try (var r = p.executeQuery()) {
                while (r.next()) out.add(txFrom(r));
            }
        }
        return out;
    }

    public record TimedTransfer(Tx transaction, String submissionStartedAt, String broadcastAt, String resolvedAt) {
    }

    public static List<TimedTransfer> timedTransfersForJob(long jobId) throws SQLException {
        var rows = new ArrayList<TimedTransfer>();
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT * FROM transactions WHERE job_id=? ORDER BY id")) {
            p.setLong(1, jobId);
            try (var r = p.executeQuery()) {
                while (r.next()) rows.add(new TimedTransfer(txFrom(r), r.getString("submission_started_at"),
                        r.getString("broadcast_at"), r.getString("resolved_at")));
            }
        }
        return rows;
    }

    public static void markSimulationBroadcast(long transactionId, Long batchJobId, String hash) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                UPDATE transactions SET tx_hash=?1, broadcast_at=COALESCE(broadcast_at,strftime('%Y-%m-%dT%H:%M:%fZ','now'))
                WHERE status='SUBMITTING' AND (id=?2 OR job_id=?3)
                """)) {
            p.setString(1, hash);
            p.setLong(2, transactionId);
            p.setObject(3, batchJobId);
            p.executeUpdate();
        }
    }

    public record SimJob(long id, String network, String status, int recipients, String config, String created) {
    }

    public record SimulationTemplate(String name, String network, String asset, long groupId, String minAmount,
                                     String maxAmount, String minDelay, String minUnit, String maxDelay, String maxUnit,
                                     boolean bitcoinBatch) {
        @Override
        public String toString() {
            return name;
        }
    }

    public static List<SimulationTemplate> simulationTemplates() throws SQLException {
        var templates = new ArrayList<SimulationTemplate>();
        try (var c = Database.connect(); var s = c.createStatement();
             var r = s.executeQuery("SELECT * FROM simulation_templates ORDER BY name")) {
            while (r.next()) templates.add(new SimulationTemplate(r.getString("name"), r.getString("network_key"),
                    r.getString("asset"), r.getLong("group_id"), r.getString("min_amount"), r.getString("max_amount"),
                    r.getString("min_delay"), r.getString("min_unit"), r.getString("max_delay"), r.getString("max_unit"), r.getBoolean("bitcoin_batch")));
        }
        return templates;
    }

    public static void saveSimulationTemplate(SimulationTemplate t) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                INSERT INTO simulation_templates(name,network_key,asset,group_id,min_amount,max_amount,min_delay,min_unit,max_delay,max_unit,bitcoin_batch)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """)) {
            p.setString(1, t.name());
            p.setString(2, t.network());
            p.setString(3, t.asset());
            p.setLong(4, t.groupId());
            p.setString(5, t.minAmount());
            p.setString(6, t.maxAmount());
            p.setString(7, t.minDelay());
            p.setString(8, t.minUnit());
            p.setString(9, t.maxDelay());
            p.setString(10, t.maxUnit());
            p.setBoolean(11, t.bitcoinBatch());
            p.executeUpdate();
        }
    }

    public static void deleteSimulationTemplate(String name) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("DELETE FROM simulation_templates WHERE name=?")) {
            p.setString(1, name);
            p.executeUpdate();
        }
    }

    public static List<SimJob> simulationJobs() throws SQLException {
        var out = new ArrayList<SimJob>();
        try (var c = Database.connect(); var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM simulation_jobs ORDER BY id DESC LIMIT 50")) {
            while (r.next())
                out.add(new SimJob(r.getLong("id"), r.getString("network_key"), r.getString("status"), r.getInt("recipient_count"), r.getString("config_json"), r.getString("created_at")));
        }
        return out;
    }

    public static long addTx(String network, String hash, String from, String to, String amount, String asset, String fee, String status, String error) throws SQLException {
        return addTx(network, hash, from, to, amount, asset, fee, status, error, null);
    }

    public static long addTx(String network, String hash, String from, String to, String amount, String asset, String fee, String status, String error, Long jobId) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT INTO transactions(network_key,tx_hash,from_address,to_address,amount,asset,fee,status,error,job_id) VALUES(?,?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            if (jobId == null || jobId <= 0) p.setNull(10, java.sql.Types.INTEGER);
            else p.setLong(10, jobId);
            p.setString(1, network);
            p.setString(2, hash);
            p.setString(3, from);
            p.setString(4, to);
            p.setString(5, amount);
            p.setString(6, asset);
            p.setString(7, fee);
            p.setString(8, status);
            p.setString(9, error);
            p.executeUpdate();
            try (var k = p.getGeneratedKeys()) {
                return k.next() ? k.getLong(1) : -1;
            }
        }
    }

    /**
     * Hashes already stored as received by this wallet on this network.
     */
    public static java.util.Set<String> knownIncomingHashes(String network, String address) throws SQLException {
        var out = new java.util.HashSet<String>();
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT tx_hash FROM transactions WHERE direction='IN' AND network_key=? AND to_address=?")) {
            p.setString(1, network);
            p.setString(2, address);
            try (var r = p.executeQuery()) {
                while (r.next()) out.add(r.getString(1));
            }
        }
        return out;
    }

    /**
     * Stores a received transfer or fills its missing token symbol. Returns true when a row changes.
     */
    public static boolean addIncomingTx(String network, String hash, String from, String to, String amount, String asset, String fee, String status, String timestamp, String tokenSymbol) throws SQLException {
        String sql = """
                INSERT OR IGNORE INTO transactions(network_key,tx_hash,from_address,to_address,amount,asset,fee,status,direction,created_at,token_symbol)
                SELECT ?1,?2,?3,?4,?5,?6,?7,?8,'IN',COALESCE(?9,CURRENT_TIMESTAMP),?10
                WHERE NOT EXISTS (
                    SELECT 1 FROM transactions
                    WHERE direction='IN' AND network_key=?1 AND tx_hash=?2 AND to_address=?4
                      AND ?6 LIKE 'ERC20:%' AND asset=?6 COLLATE NOCASE
                )
                """;
        try (var c = Database.connect(); var p = c.prepareStatement(sql)) {
            p.setString(1, network);
            p.setString(2, hash);
            p.setString(3, from);
            p.setString(4, to);
            p.setString(5, amount);
            p.setString(6, asset);
            p.setString(7, fee);
            p.setString(8, status);
            p.setString(9, timestamp);
            p.setString(10, tokenSymbol);
            if (p.executeUpdate() > 0) return true;
            if (tokenSymbol != null) {
                try (var update = c.prepareStatement("""
                        UPDATE transactions SET token_symbol=?
                        WHERE direction='IN' AND network_key=? AND tx_hash=? AND to_address=? AND asset=? COLLATE NOCASE
                          AND token_symbol IS NULL
                        """)) {
                    update.setString(1, tokenSymbol);
                    update.setString(2, network);
                    update.setString(3, hash);
                    update.setString(4, to);
                    update.setString(5, asset);
                    return update.executeUpdate() > 0;
                }
            }
            return false;
        }
    }

    public static void updateTx(long id, String hash, String fee, String status, String error) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                UPDATE transactions SET tx_hash=COALESCE(?1,tx_hash),fee=?2,status=?3,error=?4,
                    resolved_at=CASE WHEN job_id IS NOT NULL AND ?3 IN ('CONFIRMED','SUCCESS','FAILED')
                        THEN COALESCE(resolved_at,strftime('%Y-%m-%dT%H:%M:%fZ','now')) ELSE resolved_at END
                WHERE id=?5
                """)) {
            p.setString(1, hash);
            p.setString(2, fee);
            p.setString(3, status);
            p.setString(4, error);
            p.setLong(5, id);
            p.executeUpdate();
        }
    }

    public static void deleteToken(String contractAddress) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("DELETE FROM tokens WHERE contract_address=?")) {
            p.setString(1, contractAddress);
            p.executeUpdate();
        }
    }

    public static List<Token> tokens(String network) throws SQLException {
        deleteToken("");
        var out = new ArrayList<Token>();
        try (var c = Database.connect(); var p = c.prepareStatement("SELECT * FROM tokens WHERE network_key=? ORDER BY symbol")) {
            p.setString(1, network);
            try (var r = p.executeQuery()) {
                while (r.next())
                    out.add(new Token(r.getLong("id"), r.getString("network_key"), r.getString("contract_address"), r.getString("symbol"), r.getString("name"), r.getInt("decimals")));
            }
        }
        System.out.println(out);
        return out;
    }

    public static void saveToken(String network, String contract, String symbol, String name, int decimals) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT INTO tokens(network_key,contract_address,symbol,name,decimals) VALUES(?,?,?,?,?) ON CONFLICT(network_key,contract_address) DO UPDATE SET symbol=excluded.symbol,name=excluded.name,decimals=excluded.decimals")) {
            p.setString(1, network);
            p.setString(2, contract);
            p.setString(3, symbol);
            p.setString(4, name);
            p.setInt(5, decimals);
            p.executeUpdate();
        }
    }

    public static List<Network> networks() throws SQLException {
        var out = new ArrayList<Network>();
        try (var c = Database.connect(); var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM networks ORDER BY id")) {
            while (r.next())
                out.add(new Network(r.getLong("id"), r.getString("name"), r.getString("family"), r.getString("network_key"), r.getString("chain_id"), r.getString("rpc_url"), r.getString("explorer_url"), r.getInt("is_testnet") == 1, r.getInt("enabled") == 1, symbolOrDefault(r.getString("native_symbol"), r.getString("family"))));
        }
        return out;
    }

    private static String symbolOrDefault(String symbol, String family) {
        return symbol == null || symbol.isBlank() ? defaultSymbol(family) : symbol.trim();
    }

    public static void saveNetwork(String name, String family, String key, String chainId, String rpc, String explorer, boolean testnet, String nativeSymbol) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("INSERT INTO networks(name,family,network_key,chain_id,rpc_url,explorer_url,is_testnet,enabled,native_symbol) VALUES(?,?,?,?,?,?,?,1,?) ON CONFLICT(network_key) DO UPDATE SET name=excluded.name,family=excluded.family,chain_id=excluded.chain_id,rpc_url=excluded.rpc_url,explorer_url=excluded.explorer_url,native_symbol=excluded.native_symbol")) {
            p.setString(1, name);
            p.setString(2, family);
            p.setString(3, key);
            p.setString(4, chainId);
            p.setString(5, rpc);
            p.setString(6, explorer);
            p.setInt(7, testnet ? 1 : 0);
            p.setString(8, symbolOrDefault(nativeSymbol, family));
            p.executeUpdate();
        }
    }

    public static void setNetworkEnabled(String key, boolean enabled) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("UPDATE networks SET enabled=? WHERE network_key=?")) {
            p.setInt(1, enabled ? 1 : 0);
            p.setString(2, key);
            p.executeUpdate();
        }
    }

    public record PlannedTransfer(String address, java.math.BigDecimal amount, Long retryOf) {
    }

    public static long createSimulationJob(String network, String sender, String asset,
                                           List<PlannedTransfer> plan, String config) throws SQLException {
        try (var c = Database.connect()) {
            c.setAutoCommit(false);
            try (var job = c.prepareStatement("INSERT INTO simulation_jobs(network_key,status,recipient_count,config_json) VALUES(?,'RUNNING',?,?) RETURNING id")) {
                job.setString(1, network);
                job.setInt(2, plan.size());
                job.setString(3, config);
                long id;
                try (var keys = job.executeQuery()) {
                    if (!keys.next()) throw new SQLException("Could not save simulation.");
                    id = keys.getLong(1);
                }
                try (var row = c.prepareStatement("""
                        INSERT INTO transactions(network_key,from_address,to_address,amount,asset,status,job_id,retry_of)
                        SELECT ?1,?2,?3,?4,?5,'PLANNED',?6,?7
                        WHERE ?7 IS NULL OR EXISTS (
                            SELECT 1 FROM transactions old
                            WHERE old.id=?7 AND old.network_key=?1 AND old.from_address=?2 AND old.to_address=?3
                              AND old.amount=?4 AND old.asset=?5
                              AND (old.status='PLANNED' OR (old.status='FAILED' AND old.tx_hash IS NOT NULL AND old.tx_hash<>''))
                        )
                        """)) {
                    for (PlannedTransfer transfer : plan) {
                        row.setString(1, network);
                        row.setString(2, sender);
                        row.setString(3, transfer.address());
                        row.setString(4, transfer.amount().toPlainString());
                        row.setString(5, asset);
                        row.setLong(6, id);
                        row.setObject(7, transfer.retryOf());
                        if (row.executeUpdate() != 1)
                            throw new SQLException("A selected transfer is no longer eligible for retry.");
                    }
                }
                c.commit();
                return id;
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    public static List<Tx> retryableTransfers(long jobId) throws SQLException {
        var rows = new ArrayList<Tx>();
        try (var c = Database.connect(); var p = c.prepareStatement("""
                SELECT t.* FROM transactions t WHERE t.job_id=?
                  AND (t.status='PLANNED' OR (t.status='FAILED' AND t.tx_hash IS NOT NULL AND t.tx_hash<>''))
                  AND NOT EXISTS (SELECT 1 FROM transactions retry WHERE retry.retry_of=t.id)
                ORDER BY t.id
                """)) {
            p.setLong(1, jobId);
            try (var results = p.executeQuery()) {
                while (results.next()) rows.add(txFrom(results));
            }
        }
        return rows;
    }

    public static boolean claimPlannedTransfer(long id) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                UPDATE transactions SET status='SUBMITTING',submission_started_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')
                WHERE id=?1 AND status='PLANNED'
                  AND NOT EXISTS (SELECT 1 FROM transactions retry WHERE retry.retry_of=?1)
                """)) {
            p.setLong(1, id);
            return p.executeUpdate() == 1;
        }
    }

    public static void claimBitcoinBatch(long jobId, int outputCount) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                WITH eligible AS MATERIALIZED (
                    SELECT COUNT(*) FROM transactions WHERE job_id=?1
                    HAVING COUNT(*)=?2 AND COUNT(*)=SUM(
                        status='PLANNED' AND NOT EXISTS (SELECT 1 FROM transactions AS retry WHERE retry.retry_of=transactions.id)
                    )
                )
                UPDATE transactions SET status='SUBMITTING',submission_started_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')
                WHERE job_id=?1 AND EXISTS (SELECT 1 FROM eligible)
                """)) {
            p.setLong(1, jobId);
            p.setInt(2, outputCount);
            if (p.executeUpdate() != outputCount)
                throw new SQLException("The Bitcoin batch has already been claimed or an output was retried.");
        }
    }

    public static void recordBitcoinBatch(long jobId, int outputCount, String hash, String fee, String status, String error) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                WITH eligible AS MATERIALIZED (
                    SELECT MIN(id) AS first_id FROM transactions WHERE job_id=?1
                    HAVING COUNT(*)=?6 AND COUNT(*)=SUM(status='SUBMITTING')
                )
                UPDATE transactions SET tx_hash=COALESCE(?2,tx_hash),status=?3,error=?4,
                    resolved_at=CASE WHEN ?3 IN ('CONFIRMED','SUCCESS','FAILED')
                        THEN COALESCE(resolved_at,strftime('%Y-%m-%dT%H:%M:%fZ','now')) ELSE resolved_at END,
                    fee=CASE
                    WHEN id=(SELECT first_id FROM eligible) THEN ?5 ELSE NULL END
                WHERE job_id=?1 AND EXISTS (SELECT 1 FROM eligible)
                """)) {
            p.setLong(1, jobId);
            p.setString(2, hash);
            p.setString(3, status);
            p.setString(4, error);
            p.setString(5, fee);
            p.setInt(6, outputCount);
            if (p.executeUpdate() != outputCount) throw new SQLException("Could not record all Bitcoin outputs.");
        }
    }

    public static boolean updatePolledBitcoinOutputs(Tx previous, String status, String fee, String error) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                WITH payment AS (SELECT job_id FROM transactions WHERE id=?1)
                UPDATE transactions SET status=?2,error=?3,
                    resolved_at=CASE WHEN job_id IS NOT NULL AND ?2 IN ('CONFIRMED','SUCCESS','FAILED')
                        THEN COALESCE(resolved_at,strftime('%Y-%m-%dT%H:%M:%fZ','now')) ELSE resolved_at END,
                    fee=CASE
                    WHEN id=(SELECT MIN(id) FROM transactions
                      WHERE job_id=(SELECT job_id FROM payment) AND tx_hash=?4) THEN COALESCE(?5,fee)
                    WHEN (SELECT job_id FROM payment) IS NULL THEN COALESCE(?5,fee)
                    ELSE NULL END
                WHERE tx_hash=?4 AND status=?6 AND direction='OUT'
                  AND (id=?1 OR job_id=(SELECT job_id FROM payment))
                """)) {
            p.setLong(1, previous.id());
            p.setString(2, status);
            p.setString(3, error);
            p.setString(4, previous.hash());
            p.setString(5, fee);
            p.setString(6, previous.status());
            return p.executeUpdate() > 0;
        }
    }

    public static boolean updatePolledTransaction(Tx previous, String status, String fee, String error) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("""
                UPDATE transactions SET status=?1,fee=?2,error=?3,
                    resolved_at=CASE WHEN job_id IS NOT NULL AND ?1 IN ('CONFIRMED','SUCCESS','FAILED')
                        THEN COALESCE(resolved_at,strftime('%Y-%m-%dT%H:%M:%fZ','now')) ELSE resolved_at END
                WHERE id=?4 AND status=?5 AND tx_hash=?6
                """)) {
            p.setString(1, status);
            p.setString(2, fee);
            p.setString(3, error);
            p.setLong(4, previous.id());
            p.setString(5, previous.status());
            p.setString(6, previous.hash());
            return p.executeUpdate() == 1;
        }
    }

    public static void updateSimulationJob(long id, String status, int completed, int failed) throws SQLException {
        try (var c = Database.connect(); var p = c.prepareStatement("UPDATE simulation_jobs SET status=?,completed_count=?,failed_count=? WHERE id=?")) {
            p.setString(1, status);
            p.setInt(2, completed);
            p.setInt(3, failed);
            p.setLong(4, id);
            p.executeUpdate();
        }
    }

    public static int count(String table) throws SQLException {
        try (var c = Database.connect(); var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return r.next() ? r.getInt(1) : 0;
        }
    }
}
