package dev.pitayaflow.backend;

import java.util.Arrays;
import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * The producer auto-configuration otherwise starts its own client and Netty threads even
 * when both the outbox publisher and the worker listener are disabled. Keep the default on.
 */
public final class MessagingImportFilter implements AutoConfigurationImportFilter, EnvironmentAware {
    private static final String PRODUCER = "org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration";
    private boolean enabled = true;

    @Override
    public void setEnvironment(Environment environment) {
        enabled = environment.getProperty("pf.mq.enabled", Boolean.class, true);
    }

    @Override
    public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
        boolean[] included = new boolean[candidates.length];
        Arrays.fill(included, true);
        if (!enabled) {
            for (int i = 0; i < candidates.length; i++) {
                if (PRODUCER.equals(candidates[i])) included[i] = false;
            }
        }
        return included;
    }
}
