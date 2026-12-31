plugins {
    `java-library`
}

repositories {
    mavenCentral()
}

dependencies {
    // Everything is compileOnly: the recorder runs inside the application and uses the application's own classes.
    compileOnly(platform("org.springframework.boot:spring-boot-dependencies:3.5.16"))
    compileOnly("org.springframework.boot:spring-boot")
    compileOnly("org.springframework.boot:spring-boot-autoconfigure")
    compileOnly("org.springframework:spring-web")
    compileOnly("org.springframework:spring-context")
    compileOnly("org.springframework:spring-jms")
    compileOnly("jakarta.jms:jakarta.jms-api")
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    compileOnly("io.github.openfeign:feign-core:13.6")
    compileOnly("org.springframework.amqp:spring-rabbit")
    compileOnly("org.springframework.kafka:spring-kafka")
    compileOnly("jakarta.persistence:jakarta.persistence-api")
    compileOnly("org.springframework.data:spring-data-redis")
}

tasks.compileJava {
    options.release = 17
    options.compilerArgs.add("-Xlint:-options")
}

tasks.jar {
    archiveFileName = "tendril-recorder.jar"
    manifest {
        attributes(
            "Premain-Class" to "dev.tendril.recorder.RecorderAgent",
            "Implementation-Version" to project.version.toString(),
        )
    }
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // ControlServer mentions ApplicationContext in its signature
    testRuntimeOnly(platform("org.springframework.boot:spring-boot-dependencies:3.5.16"))
    testRuntimeOnly("org.springframework:spring-context")
    testImplementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.16"))
    testImplementation("org.springframework.boot:spring-boot-starter-web")
    testImplementation("org.springframework.boot:spring-boot-starter-jdbc")
    testRuntimeOnly("com.h2database:h2")
    testImplementation("io.github.openfeign:feign-core:13.6")
    testImplementation("org.springframework.kafka:spring-kafka")
    testImplementation("org.springframework.amqp:spring-rabbit")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa")
    testImplementation("org.springframework.data:spring-data-redis")
}

tasks.test {
    useJUnitPlatform()
}

// The recorder keeps its state in statics, as one application has one recorder. A JVM per test class keeps the events
// and the connection state of one class out of the next.
tasks.withType<Test>().configureEach {
    forkEvery = 1
}

tasks.test {
    dependsOn(tasks.jar)
    systemProperty("tendril.recorder.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
}

// The recorder is compiled against one Spring Boot and runs inside applications on others: the same tests run again
// with the libraries of the oldest and the newest Spring Boot line it supports. `test` runs them all.
val springBootLines = mapOf("Boot34" to "3.4.13", "Boot41" to "4.1.3")
springBootLines.forEach { (name, version) ->
    val runtime = configurations.create("test${name}Runtime")
    dependencies {
        runtime(platform("org.springframework.boot:spring-boot-dependencies:$version"))
        runtime(platform("org.junit:junit-bom:5.11.4"))
        runtime("org.junit.jupiter:junit-jupiter")
        runtime("org.junit.platform:junit-platform-launcher")
        runtime("org.springframework.boot:spring-boot-starter-web")
        runtime("org.springframework.boot:spring-boot-starter-jdbc")
        runtime("org.springframework.boot:spring-boot-starter-data-jpa")
        runtime("com.h2database:h2")
        runtime("io.github.openfeign:feign-core:13.6")
        runtime("org.springframework.kafka:spring-kafka")
        runtime("org.springframework.amqp:spring-rabbit")
        runtime("org.springframework.data:spring-data-redis")
        // the tests read the recorded events with Jackson 2; Spring Boot 4 brings Jackson 3 (the recorder uses neither)
        runtime("com.fasterxml.jackson.core:jackson-databind:2.19.2")
    }
    val compat = tasks.register<Test>("test$name") {
        description = "Runs the recorder tests with the libraries of Spring Boot $version."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().output + sourceSets.main.get().output + runtime
        useJUnitPlatform()
        dependsOn(tasks.jar)
        systemProperty("tendril.recorder.jar", tasks.jar.get().archiveFile.get().asFile.absolutePath)
    }
    tasks.test { dependsOn(compat) }
}

// Real, in-process brokers stay off the agent and the compatibility test classpaths.
val broker = sourceSets.create("broker")
dependencies {
    add("brokerImplementation", sourceSets.main.get().output)
    add("brokerImplementation", platform("org.springframework.boot:spring-boot-dependencies:3.5.16"))
    add("brokerImplementation", "org.springframework:spring-jms")
    add("brokerImplementation", "org.springframework.integration:spring-integration-core")
    add("brokerImplementation", "org.apache.activemq:activemq-broker")
    add("brokerImplementation", "org.springframework.kafka:spring-kafka")
    add("brokerImplementation", "org.springframework.kafka:spring-kafka-test")
    add("brokerImplementation", "org.junit.jupiter:junit-jupiter")
    add("brokerRuntimeOnly", "org.junit.platform:junit-platform-launcher")
}
tasks.register<Test>("brokerTest") {
    testClassesDirs = broker.output.classesDirs
    classpath = broker.runtimeClasspath
    // Kafka testkit uppercases "classic" with the host locale.
    systemProperty("user.language", "en")
    useJUnitPlatform()
}
