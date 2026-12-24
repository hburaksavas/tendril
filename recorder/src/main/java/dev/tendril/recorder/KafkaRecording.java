package dev.tendril.recorder;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.BatchInterceptor;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.ProducerListener;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Records the records @KafkaListener methods receive, one by one and in batches, and the ones KafkaTemplate beans
 * send (once the broker has answered, with the partition and offset, or the error). Interceptors and producer
 * listeners the application set keep working.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
final class KafkaRecording extends MessageHooks implements BeanPostProcessor {

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof AbstractKafkaListenerContainerFactory factory) {
            try {
                RecordInterceptor existing = (RecordInterceptor) field("recordInterceptor").get(factory);
                if (!(existing instanceof Recorder)) {
                    factory.setRecordInterceptor(new Recorder(existing));
                }
                installed.add("listener");
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                failed.add("listener");
                // an unexpected Spring Kafka version: record nothing rather than break the application
            }
            try {
                BatchInterceptor existing = (BatchInterceptor) field("batchInterceptor").get(factory);
                if (!(existing instanceof BatchRecorder)) {
                    factory.setBatchInterceptor(new BatchRecorder(existing));
                }
                installed.add("batch");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                failed.add("batch");
                // Spring Kafka before 2.7 has no batch interceptors
            }
        }
        if (bean instanceof KafkaTemplate template) {
            try {
                Field field = KafkaTemplate.class.getDeclaredField("producerListener");
                field.setAccessible(true);
                ProducerListener existing = (ProducerListener) field.get(template);
                if (!(existing instanceof SendRecorder)) {
                    template.setProducerListener(new SendRecorder(existing));
                }
                installed.add("producer");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                failed.add("producer");
                // an unexpected Spring Kafka version: record nothing rather than break the application
            }
        }
        return bean;
    }

    private static Field field(String name) throws NoSuchFieldException {
        Field field = AbstractKafkaListenerContainerFactory.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class Recorder implements RecordInterceptor<Object, Object> {
        private final RecordInterceptor<Object, Object> next;

        Recorder(RecordInterceptor<Object, Object> next) {
            this.next = next;
        }

        @Override
        public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
                                                        Consumer<Object, Object> consumer) {
            safelyRecord(record, consumer);
            return next == null ? record : next.intercept(record, consumer);
        }

        @Override
        public void success(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
            if (next != null) next.success(record, consumer);
        }

        @Override
        public void failure(ConsumerRecord<Object, Object> record, Exception exception, Consumer<Object, Object> consumer) {
            if (next != null) next.failure(record, exception, consumer);
        }

        @Override
        public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
            if (next != null) next.afterRecord(record, consumer);
        }

        @Override
        public void setupThreadState(Consumer<?, ?> consumer) {
            if (next != null) next.setupThreadState(consumer);
        }

        @Override
        public void clearThreadState(Consumer<?, ?> consumer) {
            if (next != null) next.clearThreadState(consumer);
        }
    }

    private static final class BatchRecorder implements BatchInterceptor<Object, Object> {
        private final BatchInterceptor<Object, Object> next;

        BatchRecorder(BatchInterceptor<Object, Object> next) {
            this.next = next;
        }

        @Override
        public ConsumerRecords<Object, Object> intercept(ConsumerRecords<Object, Object> records, Consumer<Object, Object> consumer) {
            for (ConsumerRecord<Object, Object> record : records) {
                safelyRecord(record, consumer);
            }
            return next == null ? records : next.intercept(records, consumer);
        }

        @Override
        public void success(ConsumerRecords<Object, Object> records, Consumer<Object, Object> consumer) {
            if (next != null) next.success(records, consumer);
        }

        @Override
        public void failure(ConsumerRecords<Object, Object> records, Exception exception, Consumer<Object, Object> consumer) {
            if (next != null) next.failure(records, exception, consumer);
        }

        @Override
        public void setupThreadState(Consumer<?, ?> consumer) {
            if (next != null) next.setupThreadState(consumer);
        }

        @Override
        public void clearThreadState(Consumer<?, ?> consumer) {
            if (next != null) next.clearThreadState(consumer);
        }
    }

    private static final class SendRecorder implements ProducerListener<Object, Object> {
        private final ProducerListener<Object, Object> next;

        SendRecorder(ProducerListener<Object, Object> next) {
            this.next = next;
        }

        @Override
        public void onSuccess(ProducerRecord<Object, Object> record, RecordMetadata metadata) {
            safelyRecordSent(record, metadata, null);
            if (next != null) next.onSuccess(record, metadata);
        }

        @Override
        public void onError(ProducerRecord<Object, Object> record, RecordMetadata metadata, Exception exception) {
            safelyRecordSent(record, metadata, exception);
            if (next != null) next.onError(record, metadata, exception);
        }
    }

    private static void safelyRecordSent(ProducerRecord<Object, Object> r, RecordMetadata metadata, Exception error) {
        try {
            if (!Sender.active()) {
                return; // nobody to record for
            }
            // taken now (the application may reuse the record's value); the JSON is written on the sender thread
            List<String[]> headers = headers(r.headers());
            long time = r.timestamp() != null ? r.timestamp() : System.currentTimeMillis();
            String topic = r.topic();
            String key = r.key() == null ? null : String.valueOf(r.key());
            boolean placed = metadata != null && metadata.hasOffset();
            Integer partition = placed ? Integer.valueOf(metadata.partition()) : r.partition();
            long offset = placed ? metadata.offset() : -1;
            Object value = captured(r.value());
            String failure = error == null ? null : error.getClass().getSimpleName() + ": " + error.getMessage();
            long bytes = size(value, headers);
            Sender.send(() -> {
                Json event = Json.object(bytes)
                        .str("kind", "message")
                        .str("direction", "out")
                        .str("transport", "kafka")
                        .source()
                        .num("time", time)
                        .num("durationMs", 0)
                        .num("flow", 0)
                        .str("destination", topic)
                        .str("routingKey", key)
                        .headers("headers", headers);
                if (partition != null) {
                    event.num("partition", partition);
                }
                if (placed) {
                    event.num("offset", offset);
                }
                value(event, value);
                if (failure != null) {
                    event.str("error", failure);
                }
                return event.build();
            }, bytes);
        } catch (RuntimeException ignored) {
            // recording must never affect the application
        }
    }

    private static void safelyRecord(ConsumerRecord<Object, Object> record, Consumer<?, ?> consumer) {
        try {
            String group = null;
            try {
                if (consumer != null) group = consumer.groupMetadata().groupId();
            } catch (RuntimeException | LinkageError ignored) { }
            record(record, group);
        } catch (RuntimeException ignored) {
            // recording must never affect the application
        }
    }

    static void record(ConsumerRecord<Object, Object> r) { record(r, null); }

    private static void record(ConsumerRecord<Object, Object> r, String group) {
        if (!Sender.active()) {
            return; // nobody to record for
        }
        // taken now (the listener may change the value); the JSON is written on the sender thread
        List<String[]> headers = headers(r.headers());
        long time = r.timestamp() > 0 ? r.timestamp() : System.currentTimeMillis();
        String topic = r.topic();
        String key = r.key() == null ? null : String.valueOf(r.key());
        int partition = r.partition();
        long offset = r.offset();
        Object value = captured(r.value());
        long bytes = size(value, headers);
        Sender.send(() -> {
            Json event = Json.object(bytes)
                    .str("kind", "message")
                    .str("transport", "kafka")
                    .source()
                    .num("time", time)
                    .num("durationMs", 0)
                    .num("flow", 0)
                    .str("destination", topic)
                    .str("routingKey", key)
                    .str("consumerGroup", group)
                    .num("partition", partition)
                    .num("offset", offset)
                    .headers("headers", headers);
            value(event, value);
            return event.build();
        }, bytes);
    }

    private static List<String[]> headers(Iterable<Header> all) {
        List<String[]> headers = new ArrayList<>();
        for (Header h : all) {
            headers.add(new String[]{h.key(), h.value() == null ? "" : new String(h.value(), StandardCharsets.UTF_8)});
        }
        return headers;
    }

    /** An object a (de)serializer turns into bytes, described when it is taken: it may change afterwards. */
    private record Described(String text, String type) {
    }

    /** What of a record's value is kept: a copy of its bytes, the text itself, or a description. */
    private static Object captured(Object value) {
        if (value instanceof byte[] bytes) {
            return Values.cut(bytes);
        }
        if (value == null || value instanceof String) {
            return value;
        }
        return new Described(String.valueOf(value), value.getClass().getName());
    }

    private static long size(Object value, List<String[]> headers) {
        long body = value instanceof byte[] bytes ? bytes.length
                : value instanceof String text ? Math.min(text.length(), Config.MAX_BODY + 1)
                : value instanceof Described d ? Math.min(d.text.length(), Config.MAX_BODY + 1) : 0;
        return 1024 + body + 64L * headers.size();
    }

    private static void value(Json event, Object value) {
        if (value instanceof byte[] bytes) {
            event.body("body", bytes, null).bool("replayable", true);
        } else if (value instanceof String text) {
            event.body("body", text.getBytes(StandardCharsets.UTF_8), "text/plain").bool("replayable", true);
        } else if (value instanceof Described d) {
            // shown for reference, but it cannot be republished faithfully
            event.str("body", d.text).str("bodyEncoding", "text").str("valueType", d.type).bool("replayable", false);
        }
    }
}
