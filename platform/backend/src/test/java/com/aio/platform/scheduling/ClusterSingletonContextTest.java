package com.aio.platform.scheduling;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** The real wiring: the post-processor proxies the job before the scheduler registers it, so every tick takes the lock. */
class ClusterSingletonContextTest {

    public static class Ticker {
        static final AtomicInteger RUNS = new AtomicInteger();   // static: a class proxy has its own copy of fields

        @ClusterSingleton("context-test")
        @Scheduled(fixedDelay = 10)
        public void tick() { RUNS.incrementAndGet(); }
    }

    @Configuration
    @EnableScheduling
    @Import(ClusterSingletonPostProcessor.class)
    static class App {
        static ClusterLockInterceptorTest.Db db;

        @Bean DataSource dataSource() { return db.ds; }

        @Bean Ticker ticker() { return new Ticker(); }
    }

    private static int runsWithLock(boolean lockFree) throws Exception {
        App.db = new ClusterLockInterceptorTest.Db("PostgreSQL", lockFree, false);
        Ticker.RUNS.set(0);
        try (var ctx = new AnnotationConfigApplicationContext(App.class)) {
            Ticker t = ctx.getBean(Ticker.class);
            assertTrue(AopUtils.isAopProxy(t), "the job bean is proxied");
            long until = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < until && App.db.sql.size() < 6) Thread.sleep(10);
            assertFalse(App.db.sql.isEmpty(), "the scheduler went through the lock");
            return Ticker.RUNS.get();
        }
    }

    @Test
    void scheduledTicksRunOnlyWhileThisReplicaHoldsTheLock() throws Exception {
        assertEquals(0, runsWithLock(false), "another replica holds the lock: no tick runs");
        assertTrue(runsWithLock(true) > 0, "lock free: ticks run");
    }
}
