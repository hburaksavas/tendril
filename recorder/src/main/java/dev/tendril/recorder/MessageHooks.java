package dev.tendril.recorder;

import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;

/** Report only installed adapters, never bean names, destinations or message contents. */
abstract class MessageHooks {
    final Set<String> installed = new ConcurrentSkipListSet<>();
    final Set<String> failed = new ConcurrentSkipListSet<>();

    static void capture(String transport, boolean sent, String destination, Object value, Throwable error) {
        try {
            if (!Sender.active()) return;
            long time = System.currentTimeMillis(), flow = Flow.current();
            byte[] data = value instanceof byte[] bytes ? Values.cut(bytes) :
                    value instanceof String text ? Values.cut(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) : null;
            String type = value == null ? null : value.getClass().getName();
            String failure = error == null ? null : error.getClass().getSimpleName();
            Sender.send(() -> {
                Json event = Json.object().source().str("kind", "message").str("transport", transport)
                        .str("direction", sent ? "out" : "in").str("destination", destination)
                        .num("time", time).num("flow", flow).str("valueType", type).str("error", failure);
                if (data != null) event.body("body", data, value instanceof String ? "text/plain" : null);
                return event.build();
            }, 1024L + (data == null ? 0 : data.length));
        } catch (RuntimeException ignored) { }
    }

    static String describe(ApplicationContext context) {
        if (!(context instanceof ConfigurableApplicationContext app)) return null;
        try {
            var beans = app.getBeanFactory();
            var results = new ArrayList<String>();
            for (String name : new String[]{"tendrilKafkaRecording", "tendrilRabbitRecording", "tendrilJmsRecording", "tendrilStreamRecording"}) {
                if (!beans.containsSingleton(name)) continue;
                if (beans.getSingleton(name) instanceof MessageHooks hooks) {
                    var label = name.contains("Kafka") ? "Kafka" : name.contains("Rabbit") ? "RabbitMQ" : name.contains("Jms") ? "JMS" : "Cloud Stream";
                    var status = hooks.installed.isEmpty() ? "no hooks" : String.join(", ", hooks.installed);
                    if (!hooks.failed.isEmpty()) status += " (failed: " + String.join(", ", hooks.failed) + ")";
                    results.add(label + ": " + status);
                }
            }
            return String.join(" · ", results);
        } catch (RuntimeException | LinkageError ignored) {
            return null; // diagnostics must never interrupt the heartbeat
        }
    }
}
