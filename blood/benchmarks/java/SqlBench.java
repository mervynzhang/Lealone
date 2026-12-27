import java.sql.*;

public class SqlBench {
    static final int N = 20000;
    static final int AGG_REPEATS = 50;
    static final int RANGE_REPEATS = 500;

    static void report(String label, long t0, long ops) {
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        long rate = ms == 0 ? ops * 1000 : ops * 1000 / ms;
        System.out.println(label + " ops=" + ops + " ms=" + ms + " ops_per_sec=" + rate);
    }

    static void run() throws Exception {
        String db = "bench_sql_" + System.nanoTime();
        String url = "jdbc:lealone:embed:" + db + "?PERSISTENT=false";
        Connection c = DriverManager.getConnection(url, "root", "");
        try (Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE bench_t (id INT PRIMARY KEY, name VARCHAR)");
        }

        c.setAutoCommit(false);
        PreparedStatement ins = c.prepareStatement("INSERT INTO bench_t VALUES (?, ?)");
        long t0 = System.nanoTime();
        for (int i = 0; i < N; i++) {
            ins.setInt(1, i);
            ins.setString(2, "v" + i);
            ins.executeUpdate();
        }
        c.commit();
        report("sql_bulk_insert", t0, N);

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
        report("sql_point_get", t1, N);
        if (hits != N) throw new RuntimeException("hits=" + hits);

        long t2 = System.nanoTime();
        long scanRows = 0;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT id, name FROM bench_t")) {
            while (rs.next()) scanRows++;
        }
        report("sql_scan", t2, N);
        if (scanRows != N) throw new RuntimeException("scanRows=" + scanRows);

        long t3 = System.nanoTime();
        try (Statement st = c.createStatement(); PreparedStatement ps = c.prepareStatement("SELECT COUNT(*), SUM(id) FROM bench_t")) {
            for (int i = 0; i < AGG_REPEATS; i++) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) throw new RuntimeException("no aggregate row");
                }
            }
        }
        report("sql_aggregate_scan", t3, AGG_REPEATS);

        PreparedStatement range = c.prepareStatement("SELECT COUNT(*) FROM bench_t WHERE id >= ? AND id < ?");
        long t4 = System.nanoTime();
        for (int i = 0; i < RANGE_REPEATS; i++) {
            long lo = ((long) i * 37L) % N;
            long hi = lo + 100L < N ? lo + 100L : N;
            range.setInt(1, (int) lo);
            range.setInt(2, (int) hi);
            try (ResultSet rs = range.executeQuery()) {
                if (!rs.next()) throw new RuntimeException("no range row");
            }
        }
        report("sql_range_count", t4, RANGE_REPEATS);

        c.close();
    }

    public static void main(String[] args) throws Exception {
        Class.forName("com.lealone.client.jdbc.JdbcDriver");
        run();
    }
}
