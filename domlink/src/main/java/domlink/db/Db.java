package domlink.db;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.logging.Logger;

import domlink.config.LinkConfig;

/** DomDuelと同じ自前プールと入れ子可能なLease。全処理は非同期側から呼ぶ。 */
public class Db {

    protected final Logger log;
    private final ConnectionPool pool;
    /** このスレッドが今借りているもの。入れ子の深さも持つ。 */
    private final ThreadLocal<Lease> held = new ThreadLocal<>();

    public Db(Logger log, LinkConfig.DbSettings s, boolean readOnly) {
        this.log = log;
        this.pool = new ConnectionPool(log, s.jdbcUrl(), s.username, s.password, readOnly, s.poolSize);
    }

    /** 既にある口とプールを共有する。表が増えても接続の本数は増やさない。 */
    protected Db(Db shareWith) {
        this.log = shareWith.log;
        this.pool = shareWith.pool;
    }

    /** 借用。try-with-resources で必ず閉じること。 */
    public final class Lease implements AutoCloseable {

        private final Connection c;
        private final boolean owner;   // いちばん外側の借用か
        private int depth = 1;

        private Lease(Connection c, boolean owner) {
            this.c = c;
            this.owner = owner;
        }

        public Connection conn() {
            return c;
        }

        @Override
        public void close() {
            if (--depth > 0) {
                return;
            }
            if (owner) {
                held.remove();
                pool.giveBack(c);
            }
        }
    }

    protected final Lease lease() throws SQLException {
        Lease cur = held.get();
        if (cur != null) {
            cur.depth++;
            return cur;
        }
        Lease l = new Lease(pool.borrow(), true);
        held.set(l);
        return l;
    }

    /** 借用の中で 1 つの問い合わせを行う。戻り値あり。 */
    protected final <T> T call(SqlCall<T> body) throws SQLException {
        try (Lease l = lease()) {
            return body.run(l.conn());
        }
    }

    /** 借用の中で 1 つの更新を行う。戻り値なし。 */
    protected final void run(SqlRun body) throws SQLException {
        try (Lease l = lease()) {
            body.run(l.conn());
        }
    }

    /**
     * まとめて 1 つのトランザクションにする。
     *
     * 途中で例外が出たら全部巻き戻す。**既にトランザクションの中なら入れ子にせず**、
     * 外側の commit / rollback に合流する（内側が勝手に確定させない）。
     */
    protected final <T> T inTransaction(SqlCall<T> body) throws SQLException {
        try (Lease l = lease()) {
            Connection c = l.conn();
            if (!c.getAutoCommit()) {
                return body.run(c);   // 外側が面倒を見る
            }
            c.setAutoCommit(false);
            try {
                T out = body.run(c);
                c.commit();
                return out;
            } catch (SQLException | RuntimeException e) {
                try {
                    c.rollback();
                } catch (SQLException rollbackError) {
                    try { c.close(); } catch (SQLException ignored) { }
                }
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    @FunctionalInterface
    protected interface SqlCall<T> {
        T run(Connection c) throws SQLException;
    }

    @FunctionalInterface
    protected interface SqlRun {
        void run(Connection c) throws SQLException;
    }

    public final void close() {
        pool.closeAll();
    }

    /** 接続できるかだけ確かめる。 */
    public final boolean ping() {
        try {
            try (Lease l = lease()) {
                return l.conn().isValid(3);
            }
        } catch (SQLException e) {
            log.warning("MySQL へ接続できません（SQL error=" + e.getErrorCode() + "）。");
            return false;
        }
    }

    /** 今この瞬間の本数 [待機中, 存在している全数, 上限]。自己検査と管理コマンド用。 */
    public final int[] poolSnapshot() {
        int[] s = pool.snapshot();
        return new int[]{s[0], s[1], pool.max()};
    }
}
