package com.aio.platform.scheduling;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a scheduled job that changes shared state (database rows, GitOps, Argo CD, the cluster). When several AIO
 * replicas run, only one of them runs a given job at a time; the others skip that tick. Coordination uses a PostgreSQL
 * session advisory lock named after {@link #value()}, so a replica that dies releases its locks with its connection.
 *
 * <p>Jobs that only refresh a replica's own in-memory state (environment list, connector catalog) must not use it:
 * every replica needs its own refresh.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ClusterSingleton {
    /** Stable job name; the lock key is derived from it. Renaming it while two versions run lets both run once. */
    String value();
}
