package com.aio.platform.scheduling;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;

class ClusterLockInterceptorTest {

    /** A scheduled job as the services write them. */
    public static class Job {
        int runs;

        @ClusterSingleton("test-job")
        public void tick() { runs++; }

        public void notLocked() { runs += 10; }
    }

    /** JDBC fakes: answers the lock query with {@code lock}; the unlock query succeeds unless {@code unlockFails}. */
    static final class Db {
        final DataSource ds = mock(DataSource.class);
        final Connection c = mock(Connection.class);
        final List<String> sql = new ArrayList<>();

        Db(String product, boolean lock, boolean unlockFails) throws SQLException {
            when(ds.getConnection()).thenReturn(c);
            DatabaseMetaData meta = mock(DatabaseMetaData.class);
            when(meta.getDatabaseProductName()).thenReturn(product);
            when(c.getMetaData()).thenReturn(meta);
            when(c.prepareStatement(anyString())).thenAnswer(i -> {
                String q = i.getArgument(0);
                sql.add(q);
                PreparedStatement ps = mock(PreparedStatement.class);
                boolean unlock = q.contains("unlock");
                if (unlock && unlockFails) {
                    when(ps.executeQuery()).thenThrow(new SQLException("connection lost"));
                } else {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.next()).thenReturn(true);
                    when(rs.getBoolean(1)).thenReturn(unlock || lock);
                    when(ps.executeQuery()).thenReturn(rs);
                }
                return ps;
            });
        }
    }

    private static Job proxy(Job target, DataSource ds) {
        ProxyFactory f = new ProxyFactory(target);
        f.setProxyTargetClass(true);
        f.addAdvisor(new DefaultPointcutAdvisor(new AnnotationMatchingPointcut(null, ClusterSingleton.class, true),
                new ClusterLockInterceptor(() -> ds)));
        return (Job) f.getProxy();
    }

    @Test
    void runsWhileHoldingTheLockThenReleasesIt() throws Exception {
        Db db = new Db("PostgreSQL", true, false);
        Job job = new Job();
        proxy(job, db.ds).tick();
        assertEquals(1, job.runs);
        assertEquals(List.of("select pg_try_advisory_lock(?, hashtext(?))", "select pg_advisory_unlock(?, hashtext(?))"), db.sql);
        verify(db.c).close();
    }

    @Test
    void skipsWhenAnotherReplicaHoldsTheLock() throws Exception {
        Db db = new Db("PostgreSQL", false, false);
        Job job = new Job();
        proxy(job, db.ds).tick();
        assertEquals(0, job.runs);
        assertEquals(1, db.sql.size(), "no unlock for a lock it never held");
        verify(db.c).close();
    }

    @Test
    void aConnectionThatMayStillHoldTheLockIsNotReturnedToThePool() throws Exception {
        Db db = new Db("PostgreSQL", true, true);   // the unlock query fails
        Connection physical = mock(Connection.class);
        when(db.c.unwrap(Connection.class)).thenReturn(physical);
        Job job = new Job();
        proxy(job, db.ds).tick();
        assertEquals(1, job.runs);
        verify(physical).close();
    }

    @Test
    void otherDatabasesAndUnannotatedMethodsRunAsUsual() throws Exception {
        Db h2 = new Db("H2", false, false);
        Job job = new Job();
        Job p = proxy(job, h2.ds);
        p.tick();
        p.notLocked();
        assertEquals(11, job.runs);
        assertTrue(h2.sql.isEmpty());
        verify(h2.c).close();

        Job noDatabase = new Job();
        proxy(noDatabase, null).tick();
        assertEquals(1, noDatabase.runs);
    }

    @Test
    void theJobIsSkippedWhenNoConnectionIsAvailable() throws Exception {
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenThrow(new SQLException("pool exhausted"));
        Job job = new Job();
        proxy(job, ds).tick();
        assertEquals(0, job.runs);
    }
}
