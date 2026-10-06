package dev.pexisgle.anmm

import dev.pexisgle.anmm.data.RetentionPolicy
import dev.pexisgle.anmm.data.with
import dev.pexisgle.anmm.validation.ContentValidation
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RetentionPolicyTest {
    private val now = RetentionPolicy.KEEP_MS * 2

    @Test
    fun onlyOldNotificationsCompletedOrDeletedTasksExpire() {
        fun data(vararg fields: Pair<String, JsonElement>) = JsonObject(fields.toMap())
        assertTrue(
            RetentionPolicy.due(
                "notification",
                data("posted_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS)),
                now,
            )
        )
        assertFalse(
            RetentionPolicy.due(
                "notification",
                data("posted_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS + 1)),
                now,
            )
        )
        assertFalse(
            RetentionPolicy.due("notification", data("posted_at" to JsonPrimitive(now + 1)), now)
        )
        assertTrue(
            RetentionPolicy.due(
                "task",
                data("completed_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS)),
                now,
            )
        )
        assertTrue(
            RetentionPolicy.due(
                "task",
                data("deleted_at" to JsonPrimitive(now - RetentionPolicy.KEEP_MS)),
                now,
            )
        )
        assertFalse(RetentionPolicy.due("task", data("completed_at" to JsonNull), now))
        assertFalse(RetentionPolicy.due("memo", data("deleted_at" to JsonPrimitive(0)), now))
        assertFalse(RetentionPolicy.due("task", data("completed_at" to JsonPrimitive("0")), now))
    }

    @Test
    fun tombstonesAreValidatedContentWithNoOriginalPayloadAndCannotBeReopened() {
        for (kind in listOf("task", "notification")) {
            val tombstone = RetentionPolicy.tombstone(kind, now)
            assertEquals(tombstone, ContentValidation.parse(kind, tombstone))
            assertTrue(RetentionPolicy.purged(tombstone))
            assertFalse(RetentionPolicy.due(kind, tombstone, now * 2))
            assertEquals(JsonPrimitive(now), tombstone["deleted_at"])
            assertThrows(IllegalArgumentException::class.java) {
                ContentValidation.parse(kind, tombstone.with("deleted_at" to JsonNull))
            }
            assertThrows(IllegalArgumentException::class.java) {
                ContentValidation.parse(
                    kind,
                    tombstone.with("title" to JsonPrimitive("secret retained title")),
                )
            }
        }
    }
}
