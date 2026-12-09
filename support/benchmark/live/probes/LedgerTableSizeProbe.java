import java.sql.*;
import java.util.*;

/**
 * Proves where the in-engine ledger cost comes from by holding everything constant except table size.
 *
 * Same driver, same URL, same 277-row payload, same `addBatch` path. The only difference is which table is
 * written:
 *   - `probe_ledger_fresh`  : just created, 0 rows (fits in the 128 MB buffer pool trivially)
 *   - `probe_ledger_warm`   : pre-filled to N rows, so its B+tree is larger than the buffer pool
 *   - `pekko_sync_cdc_group_ledger` : the real table under test (~730k rows, 1.35 GB on disk)
 *
 * If fresh is fast and warm/real are slow by the same factor, the cost is buffer-pool miss per inserted row,
 * not the insert protocol and not the server's CPU.
 */
public final class LedgerTableSizeProbe {

  public static void main(String[] args) throws Exception {
    String host = args[0], port = args[1], db = args[2], user = args[3], pass = args[4];
    int rows = 277;
    String url = "jdbc:mysql://" + host + ":" + port + "/" + db +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true" +
      "&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=120000";

    String digest = repeat("c", 64);
    long tag = System.nanoTime();

    ddl(url, user, pass);
    report("fresh table, 0 rows", rows, timeInserts(url, user, pass, "probe_ledger_fresh", rows, digest, tag, 5));
    report("real ledger, " + countRows(url, user, pass, "pekko_sync_cdc_group_ledger") + " rows", rows,
      timeInserts(url, user, pass, "pekko_sync_cdc_group_ledger", rows, digest, tag, 3));

    int fill = Integer.parseInt(System.getProperty("fill", "200000"));
    fillTable(url, user, pass, "probe_ledger_warm", fill);
    report("warm table, " + countRows(url, user, pass, "probe_ledger_warm") + " rows", rows,
      timeInserts(url, user, pass, "probe_ledger_warm", rows, digest, tag, 3));

    cleanup(url, user, pass, "probe_ledger_fresh");
    cleanup(url, user, pass, "probe_ledger_warm");
    cleanupPrefix(url, user, pass, "pekko_sync_cdc_group_ledger", "p" + tag + "_");
  }

  private static void ddl(String url, String user, String pass) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass)) {
      Statement st = c.createStatement();
      for (String t : new String[]{"probe_ledger_fresh", "probe_ledger_warm"}) {
        st.execute("CREATE TABLE IF NOT EXISTS " + t + "(" +
          "group_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY," +
          "evidence LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL," +
          "committed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) ENGINE=InnoDB");
      }
      st.close();
    }
  }

  private static void fillTable(String url, String user, String pass, String table, int n) throws Exception {
    if (countRows(url, user, pass, table) >= n) return;
    System.out.println("filling " + table + " to " + n + " rows (this is setup, not measured)...");
    try (Connection c = DriverManager.getConnection(url, user, pass)) {
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + "(group_id,evidence) VALUES (?,?)")) {
        for (int i = 0; i < n; i++) {
          ps.setString(1, "fill" + i);
          ps.setString(2, repeat("d", 64));
          ps.addBatch();
          if (i % 5000 == 4999) ps.executeBatch();
        }
        ps.executeBatch();
      }
      c.commit();
    }
  }

  private static List<Long> timeInserts(String url, String user, String pass, String table,
                                        int rows, String payload, long tag, int reps) throws Exception {
    List<Long> times = new ArrayList<>();
    for (int rep = 0; rep < reps; rep++) {
      try (Connection c = DriverManager.getConnection(url, user, pass)) {
        c.setAutoCommit(false);
        long t0 = System.nanoTime();
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + table + "(group_id,evidence) VALUES (?,?)")) {
          for (int i = 0; i < rows; i++) {
            ps.setString(1, "p" + tag + "_" + rep + "_" + i);
            ps.setString(2, payload);
            ps.addBatch();
          }
          ps.executeBatch();
        }
        c.commit();
        times.add((System.nanoTime() - t0) / 1_000_000L);
      }
    }
    Collections.sort(times);
    return times;
  }

  private static long countRows(String url, String user, String pass, String table) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass);
         Statement st = c.createStatement();
         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void cleanup(String url, String user, String pass, String table) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass); Statement st = c.createStatement()) {
      st.execute("DROP TABLE IF EXISTS " + table);
    }
  }

  private static void cleanupPrefix(String url, String user, String pass, String table, String prefix) throws Exception {
    try (Connection c = DriverManager.getConnection(url, user, pass); Statement st = c.createStatement()) {
      st.executeUpdate("DELETE FROM " + table + " WHERE group_id LIKE '" + prefix + "%'");
    }
  }

  private static void report(String label, int rows, List<Long> times) {
    long median = times.get(times.size() / 2);
    System.out.printf("%-34s rows=%d  median=%4d ms  perRow=%6.3f ms  samples=%s%n",
      label, rows, median, (double) median / rows, times);
  }

  private static String repeat(String s, int n) {
    StringBuilder b = new StringBuilder(n);
    for (int i = 0; i < n; i++) b.append(s);
    return b.toString();
  }
}
