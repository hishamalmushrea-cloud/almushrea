package com.almushrea.selfdev.env

import com.almushrea.selfdev.json.JsonNumber
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.JsonValue

/**
 * Pure serial line-parameter parsing/validation ( baud / data bits / stop
 * bits / parity ), shared by the Android serial driver. The mapping to a
 * specific chip's constants stays in the Android shell; what's pure here is
 * argument validation and canonicalization, unit-tested on desktop.
 */
data class SerialLineParams(
    val baudRate: Int = 115200,
    val dataBits: Int = 8,
    val stopBits: String = "1",
    val parity: String = "none",
)

fun parseSerialParams(args: Map<String, JsonValue>): SerialLineParams {
    val baud = (args["baudRate"] as? JsonNumber)?.raw?.toIntOrNull() ?: 115200
    val dataBits = (args["dataBits"] as? JsonNumber)?.raw?.toIntOrNull() ?: 8
    val stopBits = (args["stopBits"] as? JsonString)?.value ?: "1"
    val parity = ((args["parity"] as? JsonString)?.value ?: "none").lowercase()
    require(baud > 0) { "baudRate must be positive, was $baud" }
    require(dataBits in 5..8) { "dataBits must be 5..8, was $dataBits" }
    require(stopBits == "1" || stopBits == "1.5" || stopBits == "2") {
        "stopBits must be \"1\", \"1.5\", or \"2\", was \"$stopBits\""
    }
    require(parity in setOf("none", "odd", "even", "mark", "space")) {
        "parity must be none/odd/even/mark/space, was \"$parity\""
    }
    return SerialLineParams(baud, dataBits, stopBits, parity)
}
