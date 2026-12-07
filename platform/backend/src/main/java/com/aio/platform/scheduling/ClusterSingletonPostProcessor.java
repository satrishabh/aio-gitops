package com.aio.platform.scheduling;

import javax.sql.DataSource;
import org.springframework.aop.framework.autoproxy.AbstractBeanFactoryAwareAdvisingPostProcessor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Wraps every bean with a {@link ClusterSingleton} method in a proxy that takes the job's cluster lock first. Same
 * mechanism Spring uses for {@code @Async}; it needs only spring-aop. The proxy is added before
 * {@code ScheduledAnnotationBeanPostProcessor} registers the job, so the scheduler calls through it.
 */
@Component
public class ClusterSingletonPostProcessor extends AbstractBeanFactoryAwareAdvisingPostProcessor {
    public ClusterSingletonPostProcessor(ObjectProvider<DataSource> dataSource) {
        this.advisor = new DefaultPointcutAdvisor(new AnnotationMatchingPointcut(null, ClusterSingleton.class, true),
                new ClusterLockInterceptor(dataSource::getIfAvailable));
        setProxyTargetClass(true);
        setBeforeExistingAdvisors(true);
    }
}
