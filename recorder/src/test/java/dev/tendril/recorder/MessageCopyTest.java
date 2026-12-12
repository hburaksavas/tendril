package dev.tendril.recorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Messages are recorded from a copy taken when they arrive or leave, whatever the application does with them after. */
class MessageCopyTest {

    private HttpServer ide;
    private final LinkedBlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();

    @BeforeEach
    void start() throws Exception {
        ObjectMapper json = new ObjectMapper();
        ide = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ide.createContext("/events", exchange -> {
            JsonNode event = json.readTree(exchange.getRequestBody().readAllBytes());
            if (event.path("kind").asText().equals("message")) events.add(event);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        ide.start();
        System.setProperty("tendril.recorder.port", Integer.toString(ide.getAddress().getPort()));
    }

    @AfterEach
    void stop() {
        System.clearProperty("tendril.recorder.port");
        ide.stop(0);
    }

    @Test
    void aRabbitMessageIsRecordedAsItArrived() throws Exception {
        MessageProperties properties = new MessageProperties();
        properties.setConsumerQueue("orders");
        properties.setReceivedExchange("shop");
        properties.setReceivedRoutingKey("order.created");
        properties.setContentType("application/json");
        properties.setHeader("tenant", "a");
        byte[] body = "{\"id\":1}".getBytes(StandardCharsets.UTF_8);
        RabbitRecording.record(new Message(body, properties), null, 1000, 5);
        Arrays.fill(body, (byte) '?'); // the listener reuses the array

        JsonNode event = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(event);
        assertEquals("rabbit", event.path("transport").asText());
        assertEquals("orders", event.path("destination").asText());
        assertEquals("shop", event.path("exchange").asText());
        assertEquals("order.created", event.path("routingKey").asText());
        assertEquals("{\"id\":1}", event.path("body").asText());
        assertEquals("a", event.path("headers").get(0).get(1).asText());
        assertTrue(event.path("replayable").asBoolean());
    }

    @Test
    void anObjectValueIsDescribedWhenItArrives() throws Exception {
        StringBuilder value = new StringBuilder("as received");
        KafkaRecording.record(new ConsumerRecord<Object, Object>("payments", 0, 7L, null, value));
        value.setLength(0); // the listener changes the object it was given
        JsonNode event = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(event);
        assertEquals("as received", event.path("body").asText());
    }

    @Test
    void kafkaRecordsAreRecordedWithTheirValue() throws Exception {
        byte[] value = new byte[Config.MAX_BODY + 500];
        Arrays.fill(value, (byte) 'k');
        KafkaRecording.record(new ConsumerRecord<Object, Object>("payments", 2, 42L, "key-1", value));
        JsonNode bytes = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(bytes);
        assertEquals("payments", bytes.path("destination").asText());
        assertEquals("key-1", bytes.path("routingKey").asText());
        assertEquals(2, bytes.path("partition").asInt());
        assertEquals(42, bytes.path("offset").asLong());
        assertEquals(Config.MAX_BODY, bytes.path("body").asText().length());
        assertTrue(bytes.path("bodyTruncated").asBoolean());
        assertTrue(bytes.path("replayable").asBoolean());

        KafkaRecording.record(new ConsumerRecord<Object, Object>("payments", 0, 1L, null, new StringBuilder("an object")));
        JsonNode object = events.poll(5, TimeUnit.SECONDS);
        assertNotNull(object);
        assertEquals("an object", object.path("body").asText());
        assertEquals("java.lang.StringBuilder", object.path("valueType").asText());
        assertFalse(object.path("replayable").asBoolean());
    }
}
