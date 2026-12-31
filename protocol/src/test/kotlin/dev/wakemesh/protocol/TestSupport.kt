package dev.wakemesh.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf

fun WireCodec.encoded(payload: Payload, header: EnvelopeHeader = Samples.header): ByteArray =
    assertInstanceOf(EncodeResult.Encoded::class.java, encode(header, payload)).bytes

fun WireCodec.accepted(frame: ByteArray): DecodeResult.Decoded =
    assertInstanceOf(DecodeResult.Decoded::class.java, decode(frame))

fun WireCodec.rejected(frame: ByteArray): WireError =
    assertInstanceOf(DecodeResult.Rejected::class.java, decode(frame)).error

fun assertError(code: WireErrorCode, field: String?, error: WireError) =
    assertEquals(code to field, error.code to error.field, error.problem)
