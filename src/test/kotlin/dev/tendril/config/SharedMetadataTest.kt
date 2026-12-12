package dev.tendril.config

import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class SharedMetadataTest : BasePlatformTestCase() {

    private fun metadata(name: String, vararg keys: String) = LightVirtualFile(
        name,
        """{"properties": [${keys.joinToString { """{"name": "$it", "type": "java.lang.String"}""" }}]}""",
    )

    fun `test modules and windows with the same libraries share one library index`() {
        val boot = metadata("boot.json", "server.port", "spring.application.name")
        val kafka = metadata("kafka.json", "spring.kafka.bootstrap-servers")

        val first = ConfigMetadata.shared(listOf(boot, kafka))
        assertSame(first, ConfigMetadata.shared(listOf(boot, kafka)))
        assertTrue(first.isKnown("spring.kafka.bootstrap-servers"))

        val withoutKafka = ConfigMetadata.shared(listOf(boot))
        assertNotSame(first, withoutKafka)
        assertFalse(withoutKafka.isKnown("spring.kafka.bootstrap-servers"))
    }

    fun `test the project's own keys are merged in once for every module`() {
        val index = ConfigMetadata.index(module)
        assertSame(index, ConfigMetadata.index(module))
    }
}
