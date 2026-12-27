package dev.pitayaflow.backend.community;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/** Wires Redis Pub/Sub cross-instance danmu fan-out when Redis is configured and enabled. */
@Configuration
@ConditionalOnProperty(name = "pf.community.danmu-redis-pubsub-enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(RedisConnectionFactory.class)
public class DanmuRedisRelayConfig {

    @Bean
    RedisMessageListenerContainer danmuRedisListenerContainer(
            RedisConnectionFactory connectionFactory,
            DanmuRoomBroadcaster broadcaster) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (message, pattern) -> broadcaster.onRedisBroadcastMessage(
                        new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(DanmuRoomBroadcaster.REDIS_DANMU_CHANNEL));
        return container;
    }
}
