package com.av.contentforge.config;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
public class WorkflowAsyncConfig {

    @Bean("workflowTaskExecutor")
    Executor workflowTaskExecutor(
            @Value("${contentforge.workflow.executor.core-pool-size:2}") int corePoolSize,
            @Value("${contentforge.workflow.executor.max-pool-size:8}") int maxPoolSize,
            @Value("${contentforge.workflow.executor.queue-capacity:100}") int queueCapacity
    ) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("workflow-run-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.setTaskDecorator(task -> {
            var submittingContext = MDC.getCopyOfContextMap();
            return () -> {
                var previousContext = MDC.getCopyOfContextMap();
                try {
                    if (submittingContext == null) {
                        MDC.clear();
                    } else {
                        MDC.setContextMap(submittingContext);
                    }
                    task.run();
                } finally {
                    if (previousContext == null) {
                        MDC.clear();
                    } else {
                        MDC.setContextMap(previousContext);
                    }
                }
            };
        });
        return executor;
    }
}
