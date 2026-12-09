import java.sql.*;
import java.util.*;

/**
 * Isolates one question: is the ~1.1 ms/row ledger insert cost the JDBC driver failing to rewrite
 * `addBatch`/`executeBatch` into a single multi-value INSERT, or is it genuinely the server?
 *
 * It runs the SAME 277-row payload through four paths against the same database:
 *   1. addBatch + executeBatch, no rewriteBatchedStatements
 *   2. addBatch + executeBatch, rewriteBatchedStatements=true   (what production uses)
 *   3. one hand-written multi-value INSERT, rewriteBatchedStatements=true
 *   4. one hand-written multi-value INSERT into a narrow table (BINARY(32) key + BINARY(32) evidence)
 *
 * If (2) is much slower than (3), the driver is not rewriting and that alone explains the ceiling.
 * If (2) and (3) are both ~1 ms/row, the server is the wall and no client change helps.
 */
public final class LedgerInsertProbe {

  public static void main(String[] args) throws Exception {
    String host = args[0], port = args[1], db = args[2], user = args[3], pass = args[4];
    int rows = args.length > 5 ? Integer.parseInt(args[5]) : 277;

    String base = "jdbc:mysql://" + host + ":" + port + "/" + db +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000&socketTimeout=60000";

    try (Connection c = DriverManager.getConnection(base, user, pass)) {
      Statement st = c.createStatement();
      st.execute("CREATE TABLE IF NOT EXISTS probe_ledger_wide(" +
        "group_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY," +
        "evidence LONGTEXT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL," +
        "committed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) ENGINE=InnoDB");
      st.execute("CREATE TABLE IF NOT EXISTS probe_ledger_narrow(" +
        "group_id BINARY(32) PRIMARY KEY," +
        "evidence BINARY(32) NOT NULL," +
        "committed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)) ENGINE=InnoDB");
      st.close();
    }

    String hex64 = repeat("a", 64);
    String json1254 = repeat("b", 1254);

    report("A. addBatch,   no rewrite,   wide, 64B", rows,
      timedBatch(base, user, pass, rows, false, "probe_ledger_wide", hex64, false));
    report("B. addBatch,   rewrite=on,  wide, 64B", rows,
      timedBatch(base, user, pass, rows, true, "probe_ledger_wide", hex64, false));
    report("C. multiValue, rewrite=on,  wide, 64B", rows,
      timedBatch(base, user, pass, rows, true, "probe_ledger_wide", hex64, true));
    report("D. addBatch,   rewrite=on,  wide, 1254B", rows,
      timedBatch(base, user, pass, rows, true, "probe_ledger_wide", json1254, false));
    report("E. multiValue, rewrite=on,  wide, 1254B", rows,
      timedBatch(base, user, pass, rows, true, "probe_ledger_wide", json1254, true));

    try (Connection c = DriverManager.getConnection(base, user, pass)) {
      Statement st = c.createStatement();
      st.execute("DELETE FROM probe_ledger_wide");
      st.execute("DELETE FROM probe_ledger_narrow");
      st.close();
    }
  }

  private static List<Long> timedBatch(String url, String user, String pass, int rows,
                                       boolean rewrite, String table, String payload, boolean multiValue) throws Exception {
    String u = url + "&rewriteBatchedStatements=" + rewrite;
    List<Long> times = new ArrayList<>();
    long tag = System.nanoTime();
    for (int rep = 0; rep < 5; rep++) {
      try (Connection c = DriverManager.getConnection(u, user, pass)) {
        c.setAutoCommit(false);
        long t0 = System.nanoTime();
        if (multiValue) {
          StringBuilder sb = new StringBuilder("INSERT INTO ").append(table)
            .append("(group_id,evidence) VALUES ");
          try (PreparedStatement ps = c.prepareStatement("SELECT 1")) { ps.executeQuery().close(); }
          Statement st = c.createStatement();
          for (int i = 0; i < rows; i++) {
            if (i > 0) sb.append(',');
            sb.append("('p").append(tag).append('_').append(rep).append('_').append(i).append("','")
              .append(payload).append("')");
          }
          st.executeUpdate(sb.toString());
          st.close();
        } else {
          try (PreparedStatement ps = c.prepareStatement(
              "INSERT INTO " + table + "(group_id,evidence) VALUES (?,?)")) {
            for (int i = 0; i < rows; i++) {
              ps.setString(1, "p" + tag + "_" + rep + "_" + i);
              ps.setString(2, payload);
              ps.addBatch();
            }
            ps.executeBatch();
          }
        }
        c.commit();
        times.add((System.nanoTime() - t0) / 1_000_000L);
      }
    }
    Collections.sort(times);
    return times;
  }

  private static void report(String label, int rows, List<Long> times) {
    long median = times.get(times.size() / 2);
    System.out.printf("%-42s n=%d  median=%4d ms  perRow=%5.2f ms  all=%s%n",
      label, rows, median, (double) median / rows, times);
  }

  private static String repeat(String s, int n) {
    StringBuilder b = new StringBuilder(n);
    for (int i = 0; i < n; i++) b.append(s);
    return b.toString();
  }
}
