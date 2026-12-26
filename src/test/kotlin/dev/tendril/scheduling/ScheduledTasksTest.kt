package dev.tendril.scheduling

import dev.tendril.SpringTestCase
import java.time.LocalDateTime
import java.time.ZoneOffset

class ScheduledTasksTest : SpringTestCase() {

    private fun addSchedulingStubs() {
        myFixture.addClass(
            """
            package org.springframework.scheduling.annotation;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) @Repeatable(Schedules.class)
            public @interface Scheduled { String cron() default ""; String zone() default "";
                long fixedRate() default -1; String fixedRateString() default "";
                long fixedDelay() default -1; String fixedDelayString() default "";
                long initialDelay() default -1; String initialDelayString() default "";
                java.util.concurrent.TimeUnit timeUnit() default java.util.concurrent.TimeUnit.MILLISECONDS; }
            """.trimIndent(),
        )
        myFixture.addClass(
            """
            package org.springframework.scheduling.annotation;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) public @interface Schedules { Scheduled[] value(); }
            """.trimIndent(),
        )
        myFixture.addClass(
            "package org.springframework.scheduling.annotation; public @interface EnableScheduling {}",
        )
    }

    fun `test finds scheduled methods and reads how often they run`() {
        assertFalse(ScheduledTasks.isPresent(project))
        addSchedulingStubs()
        assertTrue(ScheduledTasks.isPresent(project))
        myFixture.addClass(
            """
            package app;
            import org.springframework.scheduling.annotation.*;
            import java.util.concurrent.TimeUnit;
            public class Jobs {
                @Scheduled(fixedDelay = 2, timeUnit = TimeUnit.HOURS) void cleanup() {}
                @Scheduled(cron = "0 30 14 * * *") void report() {}
                @Scheduled(cron = "-") void off() {}
                @Scheduled(fixedRateString = "PT30S") void poll() {}
                @Scheduled(cron = "0 0 1 * * *") @Scheduled(fixedRate = 60000) void twice() {}
                void plain() {}
                public static class Inner { @Scheduled(fixedRate = 1000) void tick() {} }
            }
            """.trimIndent(),
        )
        val tasks = ScheduledTasks.scan(project)
        assertEquals(
            listOf("Jobs.cleanup", "Jobs.off", "Jobs.poll", "Jobs.report", "Jobs.twice", "Jobs.Inner.tick"),
            tasks.map { it.label },
        )
        val byName = tasks.associateBy { it.method }
        assertEquals("app.Jobs\$Inner.tick", byName.getValue("tick").taskName)
        assertEquals("app", byName.getValue("tick").packageName)
        assertEquals("every 2 h after each run", byName.getValue("cleanup").schedules.single().text)
        assertTrue(byName.getValue("off").schedules.single().disabled)
        assertEquals("every 30 s", byName.getValue("poll").schedules.single().text)
        val report = byName.getValue("report").schedules.single()
        assertEquals("0 30 14 * * *", report.text)
        assertNotNull(report.next)
        assertEquals(listOf("0 0 1 * * *", "every 1 min"), byName.getValue("twice").schedules.map { it.text })
    }

    fun `test initial delay and time unit`() {
        addSchedulingStubs()
        myFixture.addClass(
            """
            package app;
            import org.springframework.scheduling.annotation.*;
            import java.util.concurrent.TimeUnit;
            public class Once {
                @Scheduled(initialDelay = 10, timeUnit = TimeUnit.SECONDS) void warmUp() {}
                @Scheduled(fixedRate = 5, initialDelay = 1, timeUnit = TimeUnit.MINUTES) void every() {}
            }
            """.trimIndent(),
        )
        val tasks = ScheduledTasks.scan(project).associateBy { it.method }
        assertEquals("once, after 10 s", tasks.getValue("warmUp").schedules.single().text)
        val every = tasks.getValue("every").schedules.single()
        assertEquals("every 5 min", every.text)
        assertEquals("first after 1 min", every.initialDelay)
    }

    fun `test parses the actuator's scheduled tasks`() {
        val json = """
            {"cron":[{"runnable":{"target":"app.Jobs.report"},"expression":"0 30 14 * * *",
                      "nextExecution":{"time":"2026-11-30T14:30:00Z"},
                      "lastExecution":{"time":"2026-11-29T14:30:00.012Z","status":"SUCCESS"}}],
             "fixedDelay":[{"runnable":{"target":"app.Jobs.cleanup"},"initialDelay":0,"interval":5000,
                      "lastExecution":{"time":"2026-11-30T10:00:00Z","status":"ERROR",
                      "exception":{"type":"java.lang.IllegalStateException","message":"disk full"}}}],
             "fixedRate":[{"runnable":{"target":"app.Jobs.old"},"initialDelay":0,"interval":1000}],
             "custom":[]}
        """.trimIndent()
        val tasks = ActuatorScheduledTasks.parse(json, ZoneOffset.UTC)
        assertEquals(setOf("app.Jobs.report", "app.Jobs.cleanup", "app.Jobs.old"), tasks.keys)
        assertEquals(LocalDateTime.of(2026, 11, 30, 14, 30), tasks.getValue("app.Jobs.report").next)
        assertEquals("SUCCESS", tasks.getValue("app.Jobs.report").lastStatus)
        assertEquals("IllegalStateException: disk full", tasks.getValue("app.Jobs.cleanup").lastError)
        // Boot before 3.4 reports neither
        assertNull(tasks.getValue("app.Jobs.old").next)
        assertNull(tasks.getValue("app.Jobs.old").lastStatus)
    }

    fun `test row text puts the live data after the schedule`() {
        val now = LocalDateTime.of(2026, 11, 30, 12, 0)
        val task = ScheduledMethod("app.Jobs", "Jobs", "app", "report", listOf(Schedule("cron", "0 30 14 * * *", "14:30")), pointer())
        assertEquals(listOf("next 14:30", "0 30 14 * * *"), TaskRowText.parts(task, null, now).map { it.first })

        val live = LiveTask(LocalDateTime.of(2026, 12, 1, 14, 30), LocalDateTime.of(2026, 11, 29, 14, 30), "ERROR", "boom")
        val parts = TaskRowText.parts(task, live, now)
        assertEquals(listOf("next tomorrow 14:30", "failed yesterday 14:30", "0 30 14 * * *"), parts.map { it.first })
        assertEquals(TaskRowText.Tone.FAILED, parts[1].second)
        assertEquals("12:00:30", TaskRowText.describe(now.plusSeconds(30), now))
        assertEquals("12:05", TaskRowText.describe(now.plusMinutes(5).plusSeconds(10), now))

        val off = task.copy(schedules = listOf(Schedule("cron", "disabled", disabled = true)))
        assertEquals(listOf("disabled"), TaskRowText.parts(off, null, now).map { it.first })
    }

    fun `test warns when nothing enables scheduling and offers to add it`() {
        addSchedulingStubs()
        myFixture.addClass(
            "package org.springframework.boot.autoconfigure; public @interface SpringBootApplication {}",
        )
        myFixture.addClass(
            """
            package app;
            @org.springframework.boot.autoconfigure.SpringBootApplication
            public class App {}
            """.trimIndent(),
        )
        myFixture.enableInspections(SchedulingNotEnabledInspection())
        myFixture.configureByText(
            "Jobs.java",
            """
            package app;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                <warning descr="Scheduling is not enabled: no @EnableScheduling in the project, so this method never runs">@Sche<caret>duled(fixedRate = 1000)</warning> void tick() {}
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting()
        myFixture.launchAction(myFixture.findSingleIntention("Add @EnableScheduling to 'App'"))
        val app = myFixture.findClass("app.App")
        assertNotNull(app.getAnnotation(SchedulingNotEnabledInspection.ENABLE_SCHEDULING))
        myFixture.checkHighlighting()
    }

    fun `test no warning through a meta-annotation`() {
        addSchedulingStubs()
        myFixture.addClass(
            """
            package app;
            @org.springframework.scheduling.annotation.EnableScheduling
            public @interface EnableJobs {}
            """.trimIndent(),
        )
        myFixture.addClass("package app; @EnableJobs public class Config {}")
        myFixture.enableInspections(SchedulingNotEnabledInspection())
        myFixture.configureByText(
            "Jobs.java",
            """
            package app;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs { @Scheduled(fixedRate = 1000) void tick() {} }
            """.trimIndent(),
        )
        myFixture.checkHighlighting()
    }

    fun `test scheduling stays known while a method body is edited and follows the annotation`() {
        addSchedulingStubs()
        val config = myFixture.addClass(
            "package app; @org.springframework.scheduling.annotation.EnableScheduling public class Config { int f() { return 1; } }",
        ).containingFile
        assertTrue(SchedulingNotEnabledInspection.isEnabled(project))
        val structure = dev.tendril.CodeStructureTracker.getInstance(project)
        fun replace(old: String, new: String) = com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            val documents = com.intellij.psi.PsiDocumentManager.getInstance(project)
            val document = documents.getDocument(config)!!
            val at = document.text.indexOf(old)
            document.replaceString(at, at + old.length, new)
            documents.commitAllDocuments()
        }
        val before = structure.modificationCount
        replace("return 1", "return 2")
        assertEquals(before, structure.modificationCount) // the cached answer is kept
        assertTrue(SchedulingNotEnabledInspection.isEnabled(project))
        replace("@org.springframework.scheduling.annotation.EnableScheduling ", "")
        assertFalse(SchedulingNotEnabledInspection.isEnabled(project))
    }

    fun `test polling the actuator leaves no HTTP client threads behind`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = "{\"cron\":[]}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        fun clientThreads() = Thread.getAllStackTraces().keys.filter { "SelectorManager" in it.name }.toSet()
        try {
            val before = clientThreads()
            repeat(10) { assertTrue(ActuatorScheduledTasks.fetch("http://127.0.0.1:${server.address.port}").isSuccess) }
            assertEmpty(clientThreads() - before)
        } finally {
            server.stop(0)
        }
    }

    private fun pointer() = com.intellij.psi.SmartPointerManager.createPointer<com.intellij.psi.PsiElement>(
        myFixture.addClass("package x; class P {}"),
    )
}
