package dev.pexisgle.anmm.validation

import dev.pexisgle.anmm.data.bool
import dev.pexisgle.anmm.data.string
import dev.pexisgle.anmm.network.taskLink
import io.github.optimumcode.json.schema.JsonSchema
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*

/** Normalization annotations and structure both come from server/src/schemas/schema.ts. */
object ContractValidation {
    var loadSchemas: () -> String = {
        checkNotNull(
                ContractValidation::class.java.classLoader?.getResourceAsStream("schemas.json")
            ) {
                "missing_contracts"
            }
            .bufferedReader()
            .use { it.readText() }
    }
    private val definitions by lazy { Json.parseToJsonElement(loadSchemas()).jsonObject }
    private val validators = ConcurrentHashMap<String, JsonSchema>()

    fun parse(name: String, input: JsonElement): JsonElement {
        val definition = definitions[name]?.jsonObject ?: error("unknown_contract:$name")
        val value = normalize(definition, input) ?: error("invalid_content:$name")
        val validator =
            validators.getOrPut(name) {
                JsonSchema.fromDefinition(
                    JsonObject(
                            definition +
                                ("\$schema" to
                                    JsonPrimitive("http://json-schema.org/draft-07/schema#"))
                        )
                        .toString()
                )
            }
        require(validator.validate(value) {}) { "invalid_content:$name" }
        return value
    }

    private fun normalize(schema: JsonObject, input: JsonElement?): JsonElement? {
        if (input == null) return schema["default"]
        schema["anyOf"]?.jsonArray?.let { choices ->
            val branch = choices.firstOrNull {
                (it.jsonObject.string("type") == "null") == (input == JsonNull)
            }
            return if (branch == null) input else normalize(branch.jsonObject, input)
        }
        if (input is JsonObject && schema.string("type") == "object") {
            val properties = schema["properties"] as? JsonObject ?: return input
            val result = linkedMapOf<String, JsonElement>()
            for ((key, property) in properties) {
                normalize(property.jsonObject, input[key])?.let {
                    result[key] = it
                }
            }
            if (!schema.bool("x-strip")) {
                for ((key, value) in input) if (key !in properties) result[key] = value
            }
            return JsonObject(result)
        }
        if (input is JsonArray && schema.string("type") == "array") {
            return JsonArray(input.map { normalize(schema.getValue("items").jsonObject, it)!! })
        }
        if (input is JsonPrimitive && input.isString) {
            val max = schema["maxLength"]?.jsonPrimitive?.intOrNull
            require(max == null || input.content.length <= max) { "invalid_content:length" }
            val value =
                if (schema.bool("x-trim")) {
                    input.content.trim { it.isWhitespace() || it == '\uFEFF' }
                } else {
                    input.content
                }
            require(!schema.bool("x-url") || taskLink(value) != null) { "invalid_task_url" }
            require(
                !schema.bool("x-date") ||
                    (Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(value) &&
                        runCatching { LocalDate.parse(value) }.isSuccess)
            ) {
                "invalid_content:date"
            }
            schema["x-base64"]?.jsonArray?.let { bounds ->
                val decoded =
                    runCatching { Base64.getUrlDecoder().decode(value) }
                        .getOrElse { error("invalid_content:base64") }
                require(
                    Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == value &&
                        decoded.size in bounds[0].jsonPrimitive.int..bounds[1].jsonPrimitive.int
                ) {
                    "invalid_content:base64"
                }
            }
            return JsonPrimitive(value)
        }
        if (input is JsonPrimitive && !input.isString && schema.string("type") == "integer") {
            input.doubleOrNull?.let {
                if (
                    it.isFinite() &&
                        it % 1.0 == 0.0 &&
                        it >= -9007199254740991.0 &&
                        it <= 9007199254740991.0
                ) {
                    return JsonPrimitive(it.toLong())
                }
            }
        }
        return input
    }
}
