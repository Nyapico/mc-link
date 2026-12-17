package domlink.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.logging.Logger;

/**
 * 小さな自前の接続プール。
 *
 * 外部ライブラリ（HikariCP 等）を持ち込まないための最小実装。build.sh は
 * javac 直打ちで依存解決の仕組みが無いので、jar を 1 本増やす代償のほうが大きい。
 *
 * 約束は 3 つだけ。
 *   1. 貸し出す前に {@code isValid} で生きているか見る。死んでいたら捨てて張り直す
 *   2. 返ってきたら autoCommit / readOnly を元に戻してから寝かせる
 *      （トランザクションを開けっ放しの接続を次の借り手に渡さない）
 *   3. 上限まで貸したら待つ。待ち時間を超えたら例外。**無限に接続を作らない**
 *
 * すべてブロックする。呼ぶ側が非同期スレッドに逃がすこと。
 */
final class ConnectionPool {

    /** 空きが出るまで待つ上限。これを超えたら「詰まっている」と判断して例外にする。 */
    private static final long BORROW_TIMEOUT_MS = 10_000L;

    private final Logger log;
    private final String url;
    private final String user;
    private final String password;
    private final boolean readOnly;
    private final int max;

    private final Deque<Connection> idle = new ArrayDeque<>();
    /** 今この瞬間に存在している接続の本数（貸出中＋待機中）。 */
    private int live;
    private boolean closed;

    ConnectionPool(Logger log, String url, String user, String password, boolean readOnly, int max) {
        this.log = log;
        this.url = url;
        this.user = user;
        this.password = password;
        this.readOnly = readOnly;
        this.max = Math.max(1, max);
    }

    int max() {
        return max;
    }

    /** 今この瞬間の本数 [待機中, 存在している全数]。自己検査と /domlink 用。 */
    synchronized int[] snapshot() {
        return new int[]{idle.size(), live};
    }

    /** 1 本借りる。必ず {@link #giveBack} で返すこと。 */
    Connection borrow() throws SQLException {
        long deadline = System.currentTimeMillis() + BORROW_TIMEOUT_MS;
        synchronized (this) {
            while (true) {
                if (closed) {
                    throw new SQLException("接続プールは閉じています。");
                }
                while (!idle.isEmpty()) {
                    Connection c = idle.pollFirst();
                    if (alive(c)) {
                        return c;
                    }
                    live--;   // 死んでいた。数え直して作り直す
                }
                if (live < max) {
                    live++;
                    break;    // 作るのはロックの外（DriverManager は時間がかかる）
                }
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0L) {
                    throw new SQLException("DB の接続プール（上限 " + max + " 本）が "
                            + (BORROW_TIMEOUT_MS / 1000L) + " 秒空きませんでした。");
                }
                try {
                    wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("接続待ちが割り込まれました。");
                }
            }
        }
        try {
            Connection c = open();
            synchronized (this) {
                if (closed) { quietClose(c); throw new SQLException("接続プールは閉じています。"); }
            }
            return c;
        } catch (SQLException e) {
            synchronized (this) {
                live--;       // 作れなかったぶんは数えない
                notifyAll();
            }
            throw e;
        }
    }

    /** 借りたものを返す。壊れていたら寝かせずに捨てる。 */
    void giveBack(Connection c) {
        if (c == null) {
            return;
        }
        boolean reusable = false;
        try {
            if (!c.isClosed()) {
                if (!c.getAutoCommit()) {
                    // トランザクションを開けたまま返された。次の借り手に引き継がせない。
                    c.rollback();
                    c.setAutoCommit(true);
                }
                c.setReadOnly(readOnly);
                reusable = true;
            }
        } catch (SQLException e) {
            log.warning("接続を戻せませんでした（SQL error=" + e.getErrorCode() + "）。");
            reusable = false;
        }
        synchronized (this) {
            if (reusable && !closed) {
                idle.addLast(c);
            } else {
                live--;
                quietClose(c);
            }
            notifyAll();
        }
    }

    /** 全部閉じる。onDisable から呼ぶ。 */
    synchronized void closeAll() {
        closed = true;
        for (Connection c : idle) {
            quietClose(c);
        }
        live -= idle.size();
        idle.clear();
        notifyAll();
    }

    private Connection open() throws SQLException {
        Connection c = DriverManager.getConnection(url, user, password);
        if (readOnly) {
            // 書き込みを投げたら JDBC 側で弾かれるようにする。
            // これだけに頼らず、読み取り専用の口には書き込みメソッド自体を持たせない。
            c.setReadOnly(true);
        }
        return c;
    }

    private static boolean alive(Connection c) {
        try {
            if (!c.isClosed() && c.isValid(3)) return true;
            quietClose(c);
            return false;
        } catch (SQLException e) {
            quietClose(c);
            return false;
        }
    }

    private static void quietClose(Connection c) {
        try {
            c.close();
        } catch (SQLException ignored) {
            // 捨てる接続なので閉じ損ねは無視してよい
        }
    }
}
