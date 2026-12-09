import java.sql.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Measures the one curve that explains `ledgerClaim`: cost per random-digest insert as a function of table size.
 *
 * The ledger's primary key is a random SHA-256, so each inserted row touches a different B+tree leaf page. Once
 * the table exceeds `innodb_buffer_pool_size`, those touches become disk reads. The relation is what tells us
 * whether retention is a throughput feature (it is) and where the knee sits.
 *
 * Held constant: same driver, same URL, same 277-row payload, same `addBatch` path.
 * Varied: only the number of rows already in the table.
 */
public final class LedgerSizeCurveProbe {

  public static void main(String[] args) throws Exception {
    String host = args[0], port = args[1], db = args[2], user = args[3], pass = args[4];
    int rows = 277;
    String url = "jdbc:mysql://" + host + ":" + port + "/" + db +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true" +
      "&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=180000";

    String digest = repeat("e", 64);
    // Row WIDTH is the variable, not row count: the real ledger stores a ~1 KB evidence LONGTEXT per row, so
    // 600k rows is 1.35 GB and cannot live in a 128 MB buffer pool, while 600k narrow rows can.
    String widePayload = repeat("w", 1254);
    int[] levels = {0, 20000, 60000, 120000, 200000};
    long tag = System.nanoTime();

    System.out.printf("%-12s %-14s %-12s %-12s %s%n", "tableRows", "rand median", "perRow", "seq median", "perRow");
    for (int level : levels) {
      String table = "probe_curve";
      recreate(url, user, pass, table);
      if (level > 0) fill(url, user, pass, table, level, widePayload);

      long randMs = median(timeInserts(url, user, pass, table, rows, widePayload, tag, true, 5));
      long seqMs  = median(timeInserts(url, user, pass, table, rows, widePayload, tag, false, 5));
      System.out.printf("%-12d %-14d %-12.3f %-12d %-12.3f%n",
        level, randMs, (double) randMs / rows, seqMs, (double) seqMs / rows);
    }
    drop(url, user, pass, "probe_curve");
  }

  private static void recreate(String url, String user, String pass, String table) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass); Statement st = c.createStatement()) {
      st.execute("DROP TABLE IF EXISTS " + table);
      st.execute("CREATE TABLE " + table + "(" +
        "group_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY," +
        "evidence LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL," +
        "committed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) ENGINE=InnoDB");
      st.execute("CREATE INDEX idx_" + table + "_at ON " + table + "(committed_at)");
    }
  }

  private static void fill(String url, String user, String pass, String table, int n, String payload) throws Exception {
    System.out.println("  filling to " + n + " rows (setup, not measured)...");
    try (Connection c = DriverManager.getConnection(url, user, pass)) {
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + "(group_id,evidence) VALUES (?,?)")) {
        for (int i = 0; i < n; i++) {
          ps.setString(1, String.format("f%063d", i));
          ps.setString(2, payload);
          ps.addBatch();
          if (i % 10000 == 9999) ps.executeBatch();
        }
        ps.executeBatch();
      }
      c.commit();
    }
  }

  private static long median(List<Long> xs) {
    List<Long> s = new ArrayList<>(xs);
    Collections.sort(s);
    return s.get(s.size() / 2);
  }

  private static List<Long> timeInserts(String url, String user, String pass, String table,
                                        int rows, String payload, long tag, boolean randomKeys, int reps) throws Exception {
    List<Long> times = new ArrayList<>();
    for (int rep = 0; rep < reps; rep++) {
      final int run = RUN.incrementAndGet();
      List<String> keys = new ArrayList<>(rows);
      for (int i = 0; i < rows; i++) {
        keys.add(randomKeys ? sha256("c" + tag + "_" + run + "_" + i)
                            : String.format("z%08d_%03d_%03d", tag % 100000000L, run, i));
      }
      try (Connection c = DriverManager.getConnection(url, user, pass)) {
        c.setAutoCommit(false);
        long t0 = System.nanoTime();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + "(group_id,evidence) VALUES (?,?)")) {
          for (int i = 0; i < rows; i++) {
            ps.setString(1, keys.get(i));
            ps.setString(2, payload);
            ps.addBatch();
          }
          ps.executeBatch();
        }
        c.commit();
        times.add((System.nanoTime() - t0) / 1_000_000L);
      }
    }
    return times;
  }

  private static final java.util.concurrent.atomic.AtomicInteger RUN = new java.util.concurrent.atomic.AtomicInteger();

  private static void drop(String url, String user, String pass, String table) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass); Statement st = c.createStatement()) {
      st.execute("DROP TABLE IF EXISTS " + table);
    }
  }

  private static String sha256(String s) throws Exception {
    byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
    StringBuilder b = new StringBuilder(64);
    for (byte x : d) b.append(String.format("%02x", x));
    return b.toString();
  }

  private static String repeat(String s, int n) {
    StringBuilder b = new StringBuilder(n);
    for (int i = 0; i < n; i++) b.append(s);
    return b.toString();
  }
}
