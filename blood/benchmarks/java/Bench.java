import java.sql.*;
import java.util.*;

import com.lealone.db.RunMode;
import com.lealone.db.SysProperties;
import com.lealone.storage.Storage;
import com.lealone.storage.aose.AOStorage;
import com.lealone.storage.aose.AOStorageBuilder;
import com.lealone.storage.aose.btree.BTreeMap;
import com.lealone.transaction.Transaction;
import com.lealone.transaction.TransactionEngine;
import com.lealone.transaction.TransactionMap;
import com.lealone.transaction.aote.AOTransactionEngine;
import com.lealone.transaction.aote.log.LogSyncService;

public class Bench {
    static final int N = 20000;

    static void report(String label, long t0, long ops) {
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        long rate = ms == 0 ? ops * 1000 : ops * 1000 / ms;
        System.out.println(label + " ops=" + ops + " ms=" + ms + " ops_per_sec=" + rate);
    }

    static void benchAose() {
        AOStorageBuilder b = new AOStorageBuilder();
        b.inMemory().storagePath("bench_aose_" + System.nanoTime());
        AOStorage storage = b.openStorage();
        BTreeMap<Integer, String> map = storage.openBTreeMap("bench_map");
        long t0 = System.nanoTime();
        for (int i = 0; i < N; i++) map.put(i, "v" + i);
        report("aose_btree_insert", t0, N);
        long t1 = System.nanoTime();
        long hits = 0;
        for (int i = 0; i < N; i++) {
            int k = (int) (((long) i * 7919L) % N);
            if (map.get(k) != null) hits++;
        }
        report("aose_btree_get", t1, N);
        if (hits != N) throw new RuntimeException("hits=" + hits);
        storage.close();
    }

    static void benchAote() {
        String base = "/tmp/opencode/lealone-aote-bench-" + System.nanoTime();
        SysProperties.setBaseDir(base);
        Map<String, String> config = new HashMap<>();
        config.put("base_dir", base);
        config.put("redo_log_dir", "redo_log");
        config.put("log_sync_type", LogSyncService.LOG_SYNC_TYPE_PERIODIC);
        config.put("embedded", "true");
        config.put("scheduler_count", "1");
        AOTransactionEngine te = new AOTransactionEngine();
        te.init(config);
        AOStorageBuilder b = new AOStorageBuilder();
        b.inMemory().storagePath(base + "/storage");
        AOStorage storage = b.openStorage();

        Transaction t = te.beginTransaction(RunMode.EMBEDDED, Transaction.IL_READ_COMMITTED);
        TransactionMap<String, String> map = t.openMap("bench_map", storage);
        long t0 = System.nanoTime();
        for (int i = 0; i < N; i++) map.put("k" + i, "v" + i);
        t.commit();
        report("aote_tx_bulk_insert", t0, N);

        Transaction rt = te.beginTransaction(RunMode.EMBEDDED, Transaction.IL_READ_COMMITTED);
        TransactionMap<String, String> rmap = rt.openMap("bench_map", storage);
        long t1 = System.nanoTime();
        long hits = 0;
        for (int i = 0; i < N; i++) {
            int k = (int) (((long) i * 7919L) % N);
            if (rmap.get("k" + k) != null) hits++;
        }
        report("aote_tx_point_get", t1, N);
        if (hits != N) throw new RuntimeException("hits=" + hits);
        rt.commit();

        // per-row autocommit style
        long t2 = System.nanoTime();
        for (int i = 0; i < N; i++) {
            Transaction w = te.beginTransaction(RunMode.EMBEDDED, Transaction.IL_READ_COMMITTED);
            TransactionMap<String, String> wm = w.openMap("bench_auto", storage);
            wm.put("k" + i, "v" + i);
            w.commit();
        }
        report("aote_tx_per_row_commit", t2, N);

        storage.close();
        te.close();
    }

    static void benchJdbc() throws Exception {
        String db = "bench_mem_" + System.nanoTime();
        String url = "jdbc:lealone:embed:" + db + "?PERSISTENT=false";
        Connection c = DriverManager.getConnection(url, "root", "");
        try (Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE bench_t (id INT PRIMARY KEY, name VARCHAR)");
        }
        c.setAutoCommit(false);
        PreparedStatement ps = c.prepareStatement("INSERT INTO bench_t VALUES (?, ?)");
        long t0 = System.nanoTime();
        for (int i = 0; i < N; i++) {
            ps.setInt(1, i);
            ps.setString(2, "v" + i);
            ps.addBatch();
            if (i % 500 == 0) ps.executeBatch();
        }
        ps.executeBatch();
        c.commit();
        report("jdbc_embed_bulk_insert", t0, N);

        c.setAutoCommit(true);
        PreparedStatement get = c.prepareStatement("SELECT name FROM bench_t WHERE id = ?");
        long t1 = System.nanoTime();
        long hits = 0;
        for (int i = 0; i < N; i++) {
            int k = (int) (((long) i * 7919L) % N);
            get.setInt(1, k);
            try (ResultSet rs = get.executeQuery()) {
                if (rs.next() && rs.getString(1) != null) hits++;
            }
        }
        report("jdbc_embed_point_get", t1, N);
        if (hits != N) throw new RuntimeException("hits=" + hits);

        // per-row autocommit insert
        c.setAutoCommit(false);
        PreparedStatement p2 = c.prepareStatement("INSERT INTO bench_t VALUES (?, ?)");
        long t2 = System.nanoTime();
        for (int i = 0; i < N; i++) {
            p2.setInt(1, N + i);
            p2.setString(2, "v" + i);
            p2.executeUpdate();
            c.commit();
        }
        report("jdbc_embed_per_row_commit", t2, N);
        c.close();
    }

    public static void main(String[] args) throws Exception {
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        String mode = args.length > 0 ? args[0] : "all";
        if (mode.equals("all") || mode.equals("aose")) benchAose();
        if (mode.equals("all") || mode.equals("aote")) benchAote();
        if (mode.equals("all") || mode.equals("jdbc")) benchJdbc();
    }
}
