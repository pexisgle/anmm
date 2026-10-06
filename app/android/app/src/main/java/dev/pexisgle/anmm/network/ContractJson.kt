package dev.pexisgle.anmm.network

import dev.pexisgle.anmm.crypto.KeyCrypto
import kotlinx.serialization.json.*

// JSON is the persisted/encrypted domain representation, after typed HTTP decoding.
inline fun <reified T> T.toContractJson(): JsonObject =
    KeyCrypto.json.encodeToJsonElement(this).jsonObject
