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

    static String describe(ApplicationContext context) {
        if (!(context instanceof ConfigurableApplicationContext app)) return null;
        try {
            var beans = app.getBeanFactory();
            var results = new ArrayList<String>();
            for (String name : new String[]{"tendrilKafkaRecording", "tendrilRabbitRecording"}) {
                if (!beans.containsSingleton(name)) continue;
                if (beans.getSingleton(name) instanceof MessageHooks hooks) {
                    var label = name.contains("Kafka") ? "Kafka" : "RabbitMQ";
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
