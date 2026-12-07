package com.aio.platform.scheduling;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs a {@link ClusterSingleton} method only while holding {@code pg_try_advisory_lock(NAMESPACE, hashtext(name))} on a
 * connection of its own. If another replica holds the lock, the call returns without running (scheduled jobs are void,
 * and the next tick tries again). On a database other than PostgreSQL (H2 in tests) the method simply runs.
 *
 * <p>The lock is released explicitly; if that fails, the connection is evicted from the pool (or closed physically), so
 * a pooled connection never keeps a lock.
 */
public class ClusterLockInterceptor implements MethodInterceptor {
    private static final Logger log = LoggerFactory.getLogger(ClusterLockInterceptor.class);
    /** First key of the two-int advisory lock form, so AIO's locks cannot collide with anyone else's single-key locks. */
    static final int NAMESPACE = 0x41494f;   // "AIO"

    private final Supplier<DataSource> dataSource;
    private volatile Boolean postgres;

    public ClusterLockInterceptor(Supplier<DataSource> dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        ClusterSingleton job = invocation.getMethod().getAnnotation(ClusterSingleton.class);
        DataSource ds = job == null ? null : dataSource.get();
        if (ds == null) return invocation.proceed();
        Connection c;
        try {
            c = ds.getConnection();
        } catch (SQLException e) {
            log.warn("job {} skipped: no database connection for its lock ({})", job.value(), e.getMessage());
            return null;
        }
        boolean locked = false;
        try {
            if (!isPostgres(c)) {
                c.close();
                c = null;
                return invocation.proceed();
            }
            locked = query(c, "select pg_try_advisory_lock(?, hashtext(?))", job.value());
            if (!locked) {
                log.debug("job {} skipped: running on another replica", job.value());
                return null;
            }
            return invocation.proceed();
        } finally {
            if (c != null) release(ds, c, job.value(), locked);
        }
    }

    private boolean isPostgres(Connection c) throws SQLException {
        Boolean p = postgres;
        if (p == null) postgres = p = c.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT).contains("postgres");
        return p;
    }

    private static boolean query(Connection c, String sql, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, NAMESPACE);
            ps.setString(2, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void release(DataSource ds, Connection c, String name, boolean locked) {
        boolean clean = !locked;
        try {
            if (locked) clean = query(c, "select pg_advisory_unlock(?, hashtext(?))", name);
        } catch (SQLException e) {
            log.warn("job {}: could not release its lock: {}", name, e.getMessage());
        }
        try {
            // a connection that may still hold the lock must not go back to the pool
            if (clean) c.close();
            else if (ds instanceof com.zaxxer.hikari.HikariDataSource hikari) hikari.evictConnection(c);
            else {
                c.unwrap(Connection.class).close();
                c.close();
            }
        } catch (SQLException e) {
            log.warn("job {}: closing the lock connection failed: {}", name, e.getMessage());
        }
    }
}
