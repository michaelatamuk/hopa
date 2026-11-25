package com.hopa.sidecar.protocol.handler

import com.hopa.sidecar.protocol.Protocol.text
import com.hopa.sidecar.protocol.Stdio
import com.hopa.sidecar.turn.TurnEngine
import kotlinx.serialization.json.JsonObject

/** `model.test`: one tiny completion, answered asynchronously like a turn. */
internal class ModelHandler(
    private val io: Stdio,
    private val engine: TurnEngine,
) : MessageHandler {
    override fun handle(type: String, message: JsonObject): Boolean {
        if (type != "model.test") return false
        val id = message.text("id")
        engine.startModelTest(id)
        return true
    }
}
