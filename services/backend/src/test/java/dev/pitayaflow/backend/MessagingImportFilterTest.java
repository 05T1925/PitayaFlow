package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.rocketmq.spring.autoconfigure.RocketMQAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

class MessagingImportFilterTest {
    @Test
    void disabledMessagingExcludesOnlyTheProducerConfiguration() {
        assertTrue(SpringFactoriesLoader.loadFactories(AutoConfigurationImportFilter.class, getClass().getClassLoader())
                .stream().anyMatch(MessagingImportFilter.class::isInstance));
        var filter = new MessagingImportFilter();
        String[] candidates = {null, RocketMQAutoConfiguration.class.getName(), "other", "test.RocketMQAutoConfiguration"};
        var env = new MockEnvironment();
        filter.setEnvironment(env);
        assertArrayEquals(new boolean[]{true, true, true, true}, filter.match(candidates, null));
        filter.setEnvironment(env.withProperty("pf.mq.enabled", "false"));
        assertArrayEquals(new boolean[]{true, false, true, true}, filter.match(candidates, null));
        filter.setEnvironment(env.withProperty("pf.mq.enabled", "true"));
        assertArrayEquals(new boolean[]{true, true, true, true}, filter.match(candidates, null));
    }
}
