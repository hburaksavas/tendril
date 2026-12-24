package dev.tendril.recorder;

import org.aopalliance.aop.Advice;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.amqp.core.Correlation;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.config.AbstractRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Records the messages @RabbitListener methods receive, and the ones RabbitTemplate beans publish (as they leave,
 * after conversion: the bytes that go to the broker). The recorder is added to the advice chain of every listener
 * container factory, next to whatever advice the application configured (retry, for example).
 */
final class RabbitRecording extends MessageHooks implements BeanPostProcessor {

    private static final MethodInterceptor RECORDER = invocation -> {
        long startedAt = System.currentTimeMillis();
        long started = System.nanoTime();
        String error = null;
        try {
            return invocation.proceed();
        } catch (Throwable t) {
            error = t.getClass().getSimpleName() + ": " + t.getMessage();
            throw t;
        } finally {
            try {
                for (Object argument : invocation.getArguments()) {
                    if (argument instanceof Message message) {
                        record(message, error, startedAt, (System.nanoTime() - started) / 1_000_000);
                    } else if (argument instanceof List<?> batch) {
                        for (Object item : batch) {
                            if (item instanceof Message message) {
                                record(message, error, startedAt, (System.nanoTime() - started) / 1_000_000);
                            }
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // recording must never affect the application
            }
        }
    };

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        if (bean instanceof AbstractRabbitListenerContainerFactory<?> factory) {
            try {
                Advice[] existing = (Advice[]) adviceChain(factory.getClass()).get(factory);
                List<Advice> merged = new ArrayList<>(existing == null ? List.of() : Arrays.asList(existing));
                if (!merged.contains(RECORDER)) {
                    merged.add(RECORDER);
                }
                factory.setAdviceChain(merged.toArray(new Advice[0]));
                installed.add("listener");
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                failed.add("listener");
                // an unexpected Spring AMQP version: record nothing rather than break the application
            }
        }
        return bean;
    }

    /** Publishing: on the sending thread, so a message sent while handling a request belongs to its flow. */
    private static final MessagePostProcessor PUBLISHED = new MessagePostProcessor() {
        @Override
        public Message postProcessMessage(Message message) {
            return message;
        }

        @Override
        public Message postProcessMessage(Message message, Correlation correlation, String exchange, String routingKey) {
            try {
                recordPublished(message, exchange, routingKey);
            } catch (RuntimeException ignored) {
                // recording must never affect the application
            }
            return message;
        }
    };

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof RabbitTemplate template) {
            try {
                template.addBeforePublishPostProcessors(PUBLISHED);
                installed.add("producer");
            } catch (RuntimeException | LinkageError ignored) {
                failed.add("producer");
                // an unexpected Spring AMQP version: record nothing rather than break the application
            }
        }
        return bean;
    }

    private static void recordPublished(Message message, String exchange, String routingKey) {
        if (!Sender.active()) {
            return; // nobody to record for
        }
        // taken now, on the sending thread (the flow, and a message the application may reuse);
        // the JSON is written on the sender thread
        MessageProperties p = message.getMessageProperties();
        String exchangeName = exchange == null ? "" : exchange;
        long time = System.currentTimeMillis();
        long flow = Flow.current();
        String contentType = p.getContentType();
        List<String[]> headers = headers(p);
        byte[] body = Values.cut(message.getBody());
        long bytes = 1024 + (body == null ? 0 : body.length) + 64L * headers.size();
        Sender.send(() -> Json.object(bytes)
                .str("kind", "message")
                .str("direction", "out")
                .str("transport", "rabbit")
                .source()
                .num("time", time)
                .num("durationMs", 0)
                .num("flow", flow)
                // the default exchange routes by queue name: the routing key is where it goes
                .str("destination", exchangeName.isEmpty() ? routingKey : exchangeName)
                .str("exchange", exchangeName)
                .str("routingKey", routingKey)
                .str("contentType", contentType)
                .headers("headers", headers)
                .body("body", body, contentType)
                .bool("replayable", true)
                .build(), bytes);
    }

    private static List<String[]> headers(MessageProperties p) {
        List<String[]> headers = new ArrayList<>();
        for (Map.Entry<String, Object> e : p.getHeaders().entrySet()) {
            headers.add(new String[]{e.getKey(), String.valueOf(e.getValue())});
        }
        return headers;
    }

    /** The field moved from AbstractRabbitListenerContainerFactory (2.x) to BaseRabbitListenerContainerFactory (3.x). */
    private static Field adviceChain(Class<?> type) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField("adviceChain");
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // look in the superclass
            }
        }
        throw new NoSuchFieldException("adviceChain");
    }

    static void record(Message message, String error, long startedAt, long millis) {
        if (!Sender.active()) {
            return; // nobody to record for
        }
        // taken now (the listener may change the message); the JSON is written on the sender thread
        MessageProperties p = message.getMessageProperties();
        List<String[]> headers = headers(p);
        String queue = p.getConsumerQueue();
        String exchange = p.getReceivedExchange() == null ? "" : p.getReceivedExchange();
        String routingKey = p.getReceivedRoutingKey();
        String contentType = p.getContentType();
        byte[] body = Values.cut(message.getBody());
        long bytes = 1024 + (body == null ? 0 : body.length) + 64L * headers.size();
        Sender.send(() -> {
            Json event = Json.object(bytes)
                    .str("kind", "message")
                    .str("transport", "rabbit")
                    .source()
                    .num("time", startedAt)
                    .num("durationMs", millis)
                    .num("flow", 0)
                    .str("destination", queue)
                    .str("exchange", exchange)
                    .str("routingKey", routingKey)
                    .str("contentType", contentType)
                    .headers("headers", headers)
                    .body("body", body, contentType)
                    .bool("replayable", true);
            if (error != null) {
                event.str("error", error);
            }
            return event.build();
        }, bytes);
    }
}
