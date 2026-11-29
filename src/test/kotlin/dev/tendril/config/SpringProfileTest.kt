package dev.tendril.config

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.tendril.feign.FeignResolver

class SpringProfileTest : BasePlatformTestCase() {
    fun `test choosing a profile stores it once and tells the windows`() {
        val heard = mutableListOf<String?>()
        project.messageBus.connect(testRootDisposable).subscribe(SpringProfile.TOPIC, SpringProfile.Listener { heard += it })
        try {
            SpringProfile.set(project, "dev")
            SpringProfile.set(project, "dev") // the same again: nothing to tell
            assertEquals("dev", SpringProfile.get(project))
            assertEquals("dev", FeignResolver.selectedProfile(project)) // what addresses and hints read
            SpringProfile.set(project, null)
            assertNull(SpringProfile.get(project))
            assertEquals(listOf("dev", null), heard)
        } finally {
            FeignResolver.selectProfile(project, null)
        }
    }
}
