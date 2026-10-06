package dev.pexisgle.anmm

import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.validation.ContractValidation
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ContractParityTest {
    @Test
    fun sharedWorkersFixtures() {
        val resource = checkNotNull(javaClass.classLoader?.getResourceAsStream("fixtures.json"))
        val fixtures =
            Json.parseToJsonElement(resource.bufferedReader().use { it.readText() }).jsonArray
        for (element in fixtures) {
            val fixture = element.jsonObject
            val result = runCatching {
                ContractValidation.parse(fixture.string("schema"), fixture.getValue("input"))
            }
            assertEquals(fixture.string("name"), fixture.bool("valid"), result.isSuccess)
            if (result.isSuccess) {
                assertEquals(
                    fixture.string("name"),
                    fixture.getValue("expected"),
                    result.getOrThrow(),
                )
            }
        }
    }
}
