package com.vibeteaching.parsing.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.parsing.ParseWorker;
import com.vibeteaching.parsing.config.ParseProperties;
import java.util.HashMap;
import java.util.Map;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 通过真实配置绑定和消费者连接入口验证 SDK 参数，不启动 Broker。 */
class RocketMqParseTransportTest {
    @Test
    void defaultsToFourThreadsAndKeepsSingleMessageBatch() throws Exception {
        assertConsumerSettings(Map.of(), 4);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8, 64})
    void explicitConcurrencySetsBothThreadBounds(int threads) throws Exception {
        assertConsumerSettings(Map.of("app.parse.consume-thread-count", Integer.toString(threads)), threads);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 65})
    void rejectsUnsafeConcurrencyAtConfigurationBinding(int threads) {
        assertThatThrownBy(() -> properties(Map.of("app.parse.consume-thread-count", Integer.toString(threads))))
                .isInstanceOf(BindException.class)
                .hasRootCauseMessage("app.parse.consume-thread-count 必须在 1 到 64 之间");
    }

    private void assertConsumerSettings(Map<String, String> overrides, int threads) throws Exception {
        ParseProperties properties = properties(overrides);
        assertThat(properties.consumeThreadCount()).isEqualTo(threads);
        try (var construction = mockConstruction(DefaultMQPushConsumer.class)) {
            var transport = new RocketMqParseTransport(properties, mock(ParseWorker.class), new ObjectMapper());
            try {
                transport.connectConsumer();
                assertThat(construction.constructed()).hasSize(1);
                var candidate = construction.constructed().get(0);
                verify(candidate).setConsumeThreadMin(threads);
                verify(candidate).setConsumeThreadMax(threads);
                verify(candidate).setConsumeMessageBatchMaxSize(1);
                verify(candidate).start();
            } finally {
                transport.close();
            }
            verify(construction.constructed().get(0)).shutdown();
        }
    }

    private ParseProperties properties(Map<String, String> overrides) {
        var values = new HashMap<>(Map.of("app.parse.nameserver", "127.0.0.1:9876"));
        values.putAll(overrides);
        return new Binder(new MapConfigurationPropertySource(values))
                .bind("app.parse", Bindable.of(ParseProperties.class)).get();
    }
}
