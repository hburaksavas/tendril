package dev.tendril.recorder;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.listener.RecordInterceptor;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Records the records @KafkaListener methods receive, keeping an interceptor the application already set. */
@SuppressWarnings({"rawtypes", "unchecked"})
final class KafkaRecording implements BeanPostProcessor {

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof AbstractKafkaListenerContainerFactory factory) {
            try {
                Field field = AbstractKafkaListenerContainerFactory.class.getDeclaredField("recordInterceptor");
                field.setAccessible(true);
                RecordInterceptor existing = (RecordInterceptor) field.get(factory);
                if (!(existing instanceof Recorder)) {
                    factory.setRecordInterceptor(new Recorder(existing));
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // an unexpected Spring Kafka version: record nothing rather than break the application
            }
        }
        return bean;
    }

    static final class Recorder implements RecordInterceptor<Object, Object> {
        private final RecordInterceptor<Object, Object> next;

        Recorder(RecordInterceptor<Object, Object> next) {
            this.next = next;
        }

        @Override
        public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
                                                        Consumer<Object, Object> consumer) {
            try {
                record(record);
            } catch (RuntimeException ignored) {
                // recording must never affect the application
            }
            return next == null ? record : next.intercept(record, consumer);
        }

        static void record(ConsumerRecord<Object, Object> r) {
            if (!Sender.active()) {
                return; // nobody to record for
            }
            List<String[]> headers = new ArrayList<>();
            for (Header h : r.headers()) {
                headers.add(new String[]{h.key(), h.value() == null ? "" : new String(h.value(), StandardCharsets.UTF_8)});
            }
            // taken now (the listener may change the record's value); the JSON is written on the sender thread
            Object value = r.value();
            byte[] body;
            String bodyType;
            String text = null;
            String valueType = null;
            if (value instanceof byte[] bytes) {
                body = Values.cut(bytes);
                bodyType = null;
            } else if (value instanceof String string) {
                body = Values.cut(string.getBytes(StandardCharsets.UTF_8));
                bodyType = "text/plain";
            } else {
                body = null;
                bodyType = null;
                if (value != null) {
                    // an object produced by a deserializer: shown for reference, but it cannot be republished faithfully
                    text = String.valueOf(value);
                    valueType = value.getClass().getName();
                }
            }
            long time = r.timestamp() > 0 ? r.timestamp() : System.currentTimeMillis();
            String topic = r.topic();
            String key = r.key() == null ? null : String.valueOf(r.key());
            int partition = r.partition();
            long offset = r.offset();
            boolean hasValue = value != null;
            String shown = text;
            String type = valueType;
            long bytes = 1024 + (body == null ? 0 : body.length) + (shown == null ? 0 : shown.length()) + 64L * headers.size();
            Sender.send(() -> {
                Json event = Json.object(bytes)
                        .str("kind", "message")
                        .str("transport", "kafka")
                        .str("project", Config.project()).str("app", Config.instance())
                        .num("time", time)
                        .num("durationMs", 0)
                        .num("flow", 0)
                        .str("destination", topic)
                        .str("routingKey", key)
                        .num("partition", partition)
                        .num("offset", offset)
                        .headers("headers", headers);
                if (body != null) {
                    event.body("body", body, bodyType).bool("replayable", true);
                } else if (hasValue) {
                    event.str("body", shown).str("bodyEncoding", "text").str("valueType", type).bool("replayable", false);
                }
                return event.build();
            }, bytes);
        }
    }
}
