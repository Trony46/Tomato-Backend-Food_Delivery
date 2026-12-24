package com.tomato.live.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.time.Duration;
import java.util.List;

@Configuration
public class RedisConfig {

    @Bean
    public LettuceClientConfigurationBuilderCustomizer lettuceCustomizer(RedisProperties redisProps) {
        return builder -> {
            String host = redisProps.getHost() != null ? redisProps.getHost().toLowerCase() : "";
            // Auto-enable TLS for Upstash even if REDIS_SSL_ENABLED env var was omitted on Render
            if (host.endsWith(".upstash.io")) {
                builder.useSsl();
            }
            builder.clientOptions(ClientOptions.builder()
                    .autoReconnect(true)
                    .socketOptions(SocketOptions.builder()
                            .connectTimeout(Duration.ofSeconds(15))
                            .keepAlive(true)
                            .build())
                    .build());
        };
    }

    @Bean
    @SuppressWarnings("rawtypes")
    public DefaultRedisScript<List> evictStaleRidersScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/evict_stale_riders.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean
    @SuppressWarnings("rawtypes")
    public DefaultRedisScript<List> rateLimitScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/rate_limit.lua"));
        script.setResultType(List.class);
        return script;
    }

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory factory) {
        // Override isAutoStartup() so Redis Pub/Sub connects asynchronously and never crashes boot
        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setConnectionFactory(factory);
        return container;
    }
}
