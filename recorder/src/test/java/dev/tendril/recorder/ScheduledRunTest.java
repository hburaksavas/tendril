package dev.tendril.recorder;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ScheduledRunTest {

    static class Jobs {
        final AtomicInteger cleanups = new AtomicInteger();
        final AtomicInteger reports = new AtomicInteger();

        @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS, initialDelay = 1)
        void cleanup() {
            cleanups.incrementAndGet();
        }

        @Scheduled(cron = "-")
        void report() {
            reports.incrementAndGet();
        }

        @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS, initialDelay = 1)
        void broken() {
            throw new IllegalStateException("disk full");
        }
    }

    @Configuration
    @EnableScheduling
    static class App {
        @Bean
        Jobs jobs() {
            return new Jobs();
        }
    }

    private static Map<String, String> form(String method) {
        return Map.of("class", Jobs.class.getName(), "method", method);
    }

    @Test
    void runsTheRegisteredTaskAndTheSwitchedOffOneThroughTheBean() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(App.class)) {
            Jobs jobs = context.getBean(Jobs.class);
            assertNotNull(ScheduledRun.registered(context, Jobs.class.getName(), "cleanup"));
            assertNull(ScheduledRun.registered(context, Jobs.class.getName(), "report"));

            String cleanup = ScheduledRun.run(context, form("cleanup"));
            assertTrue(cleanup.startsWith("Finished in "), cleanup);
            assertEquals(1, jobs.cleanups.get());

            String report = ScheduledRun.run(context, form("report"));
            assertTrue(report.contains("called on the bean"), report);
            assertEquals(1, jobs.reports.get());
        }
    }

    @Test
    void reportsTheExceptionOfAFailedRun() {
        try (var context = new AnnotationConfigApplicationContext(App.class)) {
            var failed = assertThrows(ScheduledRun.Failed.class, () -> ScheduledRun.run(context, form("broken")));
            assertTrue(failed.getMessage().endsWith("IllegalStateException: disk full"), failed.getMessage());
        }
    }

    @Test
    void aLongRunIsLeftRunning() throws Exception {
        String text = ScheduledRun.runAndWait(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
            }
        }, 50, TimeUnit.MILLISECONDS);
        assertTrue(text.startsWith("Started; still running"), text);
    }
}
