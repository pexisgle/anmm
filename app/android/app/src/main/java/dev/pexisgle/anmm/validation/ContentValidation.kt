package dev.pexisgle.anmm.validation

import dev.pexisgle.anmm.data.RetentionPolicy
import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.long
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.generated.ToolCatalog
import kotlinx.serialization.json.*

object ContentValidation {
    val kinds = ToolCatalog.kinds

    fun id(value: String): String = value.also {
        ContractValidation.parse("uuid", JsonPrimitive(it))
    }

    fun parse(kind: String, data: JsonObject): JsonObject {
        require(kind in kinds) { "invalid_kind" }
        val result = ContractValidation.parse("content.$kind", data).jsonObject
        if (kind == "question") {
            val options = result.getValue("options").jsonArray
            val ids = options.map { it.jsonObject.string("id") }
            require(
                ids.distinct().size == ids.size && (ids.isNotEmpty() || result.bool("allow_text"))
            ) {
                "invalid_question"
            }
            val answer = result.getValue("answer")
            if (answer != JsonNull) {
                val a = answer.jsonObject
                val selected =
                    a.getValue("selected_option_ids").jsonArray.map { it.jsonPrimitive.content }
                val text = a.string("text")
                require(
                    selected.distinct().size == selected.size &&
                        selected.all { it in ids } &&
                        (result.string("selection_mode") != "single" || selected.size <= 1) &&
                        (result.bool("allow_text") || text.isEmpty()) &&
                        (selected.isNotEmpty() || text.isNotEmpty()) &&
                        (result["target_device_id"] == JsonNull ||
                            result.string("target_device_id") == a.string("device_id")) &&
                        (result["expires_at"] == JsonNull ||
                            a.long("answered_at") < result.long("expires_at"))
                ) {
                    "invalid_answer"
                }
            }
            require((result.string("status") == "answered") == (answer != JsonNull)) {
                "invalid_answer"
            }
        }
        if (result.containsKey("purged_at")) {
            require(kind in setOf("task", "notification")) { "invalid_retention" }
        }
        if (RetentionPolicy.purged(result)) {
            require(result == RetentionPolicy.tombstone(kind, result.long("purged_at"))) {
                "invalid_retention"
            }
        }
        return result
    }

    fun command(data: JsonObject, expectedRecipient: String? = null): JsonObject {
        val result = ContractValidation.parse("clearCommand", data).jsonObject
        require(
            expectedRecipient == null || result.string("target_device_id") == expectedRecipient
        ) {
            "command_recipient_mismatch"
        }
        if (result.string("action") == "dismiss") {
            require(result.string("kind") == "notification" && result.containsKey("source_key")) {
                "invalid_command"
            }
        }
        return if (result.string("action") == "dismiss") {
            result
        } else {
            JsonObject(result - "source_key")
        }
    }
}
