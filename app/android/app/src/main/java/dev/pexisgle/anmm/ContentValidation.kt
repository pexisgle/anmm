package dev.pexisgle.anmm

import java.time.LocalDate
import kotlinx.serialization.json.*

/** Kotlin counterpart of content.ts. Defaults and unknown-field stripping match the wire schemas. */
object ContentValidation {
    val kinds = setOf("notification", "task", "memo", "alarm", "location", "question", "report", "device")
    private val uuid = Regex("(?:[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}|00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)", RegexOption.IGNORE_CASE)
    fun id(value: String): String = value.also { require(uuid.matches(it)) { "invalid_id" } }
    class Fields(val input: JsonObject) {
        val output = linkedMapOf<String, JsonElement>()
        private fun value(name: String, default: JsonElement?): JsonElement = input[name] ?: default ?: error("invalid_content:$name")
        fun string(name: String, max: Int = 16000, min: Int = 0, trim: Boolean = false, default: String? = null, nullable: Boolean = false): String? {
            val v = value(name, default?.let(::JsonPrimitive) ?: if(nullable) JsonNull else null)
            if(v == JsonNull && nullable) { output[name] = v; return null }
            val p = v as? JsonPrimitive ?: error("invalid_content:$name")
            require(p.isString) { "invalid_content:$name" }
            // z.string().max(...).trim().min(...) checks the untrimmed maximum first.
            require(p.content.length <= max) { "invalid_content:$name" }
            val s = if(trim) p.content.trim() else p.content
            require(s.length >= min) { "invalid_content:$name" }; output[name] = JsonPrimitive(s); return s
        }
        fun id(name: String, nullable: Boolean = false): String? = string(name, nullable=nullable)?.also { ContentValidation.id(it) }
        fun number(name: String, min: Double = 0.0, max: Double = 9007199254740991.0, integral: Boolean = true, default: JsonElement? = null, nullable: Boolean = false): Double? {
            val v = value(name, default ?: if(nullable) JsonNull else null)
            if(v == JsonNull && nullable) { output[name] = v; return null }
            val p = v as? JsonPrimitive ?: error("invalid_content:$name")
            val n = if(p.isString) null else p.doubleOrNull
            require(n != null && n.isFinite() && n >= min && n <= max && (!integral || n % 1.0 == 0.0)) { "invalid_content:$name" }
            output[name] = if(integral) JsonPrimitive(n.toLong()) else v; return n
        }
        fun bool(name: String, default: Boolean? = null): Boolean {
            val v = value(name, default?.let(::JsonPrimitive)); val p = v as? JsonPrimitive
            val b = if(p?.isString == false) p.booleanOrNull else null
            require(b != null) { "invalid_content:$name" }; output[name] = v; return b
        }
        fun enum(name: String, choices: Set<String>, default: String? = null): String = string(name, default=default)!!.also { require(it in choices) { "invalid_content:$name" } }
        fun date(name: String): String = string(name)!!.also {
            require(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(it) && runCatching { LocalDate.parse(it) }.isSuccess) { "invalid_content:$name" }
        }
        fun url(name: String = "url") { val s = string(name,max=2048,nullable=true); require(s == null || taskLink(s) != null) { "invalid_task_url" } }
        fun options(): JsonArray {
            val values = input["options"] ?: JsonArray(emptyList()); require(values is JsonArray && values.size <= 8) { "invalid_question" }
            val parsed = JsonArray(values.map { item ->
                val f = Fields(item as? JsonObject ?: error("invalid_question")); f.string("id",128,1); f.string("label",256,1); JsonObject(f.output)
            })
            require(parsed.map { it.jsonObject.string("id") }.distinct().size == parsed.size) { "invalid_question" }
            output["options"] = parsed; return parsed
        }
    }
    fun parse(kind: String, data: JsonObject): JsonObject {
        require(kind in kinds) { "invalid_kind" }
        val f = Fields(data)
        f.number("created_at"); f.number("updated_at"); f.number("deleted_at",nullable=true)
        if(data.containsKey("purged_at")) {
            f.number("purged_at",min=1.0)
            require(kind in setOf("task","notification")) { "invalid_retention" }
        }
        when(kind) {
            "notification" -> { f.id("source_device_id"); f.string("source_key",2048); f.string("package_name",min=1,trim=true); f.string("app_name",256,default=""); f.string("title"); f.string("body"); f.number("posted_at"); f.number("dismissed_at",nullable=true) }
            "task" -> { f.string("title",min=1,trim=true); f.string("notes",default=""); f.url(); f.number("priority",max=9.0,default=JsonPrimitive(0)); f.number("due_at",nullable=true); f.number("completed_at",nullable=true) }
            "memo" -> f.string("body",min=1,trim=true)
            "alarm" -> { f.id("device_id"); f.string("label"); f.number("trigger_at"); f.enum("repeat_rule",setOf("once","daily","weekly"),"once"); f.bool("enabled",true); f.number("priority",max=3.0,default=JsonPrimitive(2)); f.enum("alert_mode",setOf("auto","notification","vibration","alarm"),"auto") }
            "location" -> { f.id("device_id"); f.number("latitude",-90.0,90.0,false); f.number("longitude",-180.0,180.0,false); f.number("accuracy_m",max=Double.MAX_VALUE,integral=false); f.number("captured_at") }
            "question" -> {
                f.string("prompt",min=1,trim=true); val options = f.options(); val mode = f.enum("selection_mode",setOf("single","multiple"),"single"); val allow = f.bool("allow_text",false)
                val target = f.id("target_device_id",true); val status = f.enum("status",setOf("pending","answered","cancelled","expired")); val expiry = f.number("expires_at",nullable=true)
                require(options.isNotEmpty() || allow) { "invalid_question" }
                val answer = data["answer"] ?: JsonNull
                if(answer != JsonNull) {
                    val a = Fields(answer as? JsonObject ?: error("invalid_answer"))
                    val selected = a.input["selected_option_ids"] as? JsonArray ?: error("invalid_answer")
                    require(selected.all { it is JsonPrimitive && it.isString }) { "invalid_answer" }
                    val ids = selected.map { it.jsonPrimitive.content }; val text = a.string("text",nullable=true); val device = a.id("device_id"); val at = a.number("answered_at")!!
                    require(ids.distinct().size == ids.size && ids.all { choice -> options.any { it.jsonObject.string("id") == choice } } && (mode != "single" || ids.size <= 1) && (allow || text.isNullOrEmpty()) && (ids.isNotEmpty() || !text.isNullOrEmpty()) && (target == null || target == device) && (expiry == null || at < expiry)) { "invalid_answer" }
                    a.output["selected_option_ids"] = selected; f.output["answer"] = JsonObject(a.output)
                } else f.output["answer"] = JsonNull
                require((status == "answered") == (answer != JsonNull)) { "invalid_answer" }
            }
            "report" -> {
                f.string("title",min=1,trim=true); f.string("summary",default=""); f.string("body_markdown",min=1,trim=true); f.enum("severity",setOf("high","normal","low"),"normal")
                if(data.containsKey("severity_counts")) { val counts = Fields(data["severity_counts"] as? JsonObject ?: error("invalid_content:severity_counts")); for(s in listOf("high","normal","low")) counts.number(s); f.output["severity_counts"] = JsonObject(counts.output) }
                f.number("period_start",nullable=true); f.number("period_end",nullable=true); f.date("report_date")
            }
            "device" -> f.string("name",120,1)
        }
        val result=JsonObject(f.output)
        if(RetentionPolicy.purged(result)) require(result == RetentionPolicy.tombstone(kind,result.long("purged_at"))) { "invalid_retention" }
        return result
    }
    fun command(data: JsonObject, expectedRecipient: String? = null): JsonObject {
        val f = Fields(data); f.enum("action",setOf("refresh","dismiss","notify")); f.enum("kind",kinds); f.id("id")
        val recipient = f.id("target_device_id")
        require(expectedRecipient == null || recipient == expectedRecipient) { "command_recipient_mismatch" }
        if(f.output["action"] == JsonPrimitive("dismiss")) { require(data.string("kind") == "notification") { "invalid_command" }; f.string("source_key",2048) }
        return JsonObject(f.output)
    }
}
