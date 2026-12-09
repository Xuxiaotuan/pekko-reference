import java.sql.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * The decisive test for `ledgerClaim`: same table, same row count, same driver, same `addBatch` path —
 * only the key distribution changes.
 *
 * Production inserts SHA-256 `group_id`s, which are uniformly random. A B+tree with random keys inserts into
 * a different leaf page every time. With a 128 MB buffer pool and a 1.35 GB ledger, that is one disk read per
 * inserted row. Sequential keys all land on the rightmost page and therefore measure almost nothing.
 *
 * If `random` is ~an order of magnitude slower than `sequential`, the cost is buffer-pool misses caused by the
 * unbounded table, and no client-side change can fix it — the table has to be bounded.
 */
public final class LedgerKeyOrderProbe {

  public static void main(String[] args) throws Exception {
    String host = args[0], port = args[1], db = args[2], user = args[3], pass = args[4];
    int rows = args.length > 5 ? Integer.parseInt(args[5]) : 277;
    String table = args.length > 6 ? args[6] : "pekko_sync_cdc_group_ledger";

    String url = "jdbc:mysql://" + host + ":" + port + "/" + db +
      "?useSSL=false&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true" +
      "&rewriteBatchedStatements=true&connectTimeout=5000&socketTimeout=120000";

    String digest = repeat("c", 64);
    long tag = System.nanoTime();

    // Warm the right-most pages first, so the sequential arm is not penalised by a cold table.
    timeInserts(url, user, pass, table, rows, digest, tag, "seq", 1);

    report("sequential keys  -> right-most page", rows,
      timeInserts(url, user, pass, table, rows, digest, tag, "seq", 5));
    report("random sha256 keys -> scattered pages", rows,
      timeInserts(url, user, pass, table, rows, digest, tag, "rand", 5));

    System.out.println("(rows are left in place on purpose: this table forbids DELETE)");
  }

  private static final java.util.concurrent.atomic.AtomicInteger RUN = new java.util.concurrent.atomic.AtomicInteger();

  private static List<Long> timeInserts(String url, String user, String pass, String table,
                                        int rows, String payload, long tag, String mode, int reps) throws Exception {
    List<Long> times = new ArrayList<>();
    for (int rep = 0; rep < reps; rep++) {
      final int run = RUN.incrementAndGet();
      List<String> keys = new ArrayList<>(rows);
      for (int i = 0; i < rows; i++) {
        keys.add("seq".equals(mode) ? String.format("q%08d_%03d_%03d", tag % 100000000L, run, i) : sha256("k" + tag + "_" + run + "_" + i));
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
    Collections.sort(times);
    return times;
  }

  private static String sha256(String s) throws Exception {
    byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
    StringBuilder b = new StringBuilder(64);
    for (byte x : d) b.append(String.format("%02x", x));
    return b.toString();
  }

  private static void report(String label, int rows, List<Long> times) {
    long median = times.get(times.size() / 2);
    System.out.printf("%-40s rows=%d  median=%5d ms  perRow=%6.3f ms  samples=%s%n",
      label, rows, median, (double) median / rows, times);
  }

  private static String repeat(String s, int n) {
    StringBuilder b = new StringBuilder(n);
    for (int i = 0; i < n; i++) b.append(s);
    return b.toString();
  }
}
