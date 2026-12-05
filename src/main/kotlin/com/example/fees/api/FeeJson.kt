package com.example.fees.api

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.math.BigDecimal

object FeeJson {
    val mapper: ObjectMapper = jacksonObjectMapper()
        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
        .registerModule(SimpleModule().addSerializer(BigDecimal::class.java, PlainDecimalSerializer()))
}

/** Writes decimals as plain JSON numbers: 1.50 -> 1.5, 1000.00 -> 1000 (never 1E+3). */
private class PlainDecimalSerializer : StdSerializer<BigDecimal>(BigDecimal::class.java) {
    override fun serialize(value: BigDecimal, gen: JsonGenerator, provider: SerializerProvider) {
        gen.writeNumber(value.stripTrailingZeros().toPlainString())
    }
}
