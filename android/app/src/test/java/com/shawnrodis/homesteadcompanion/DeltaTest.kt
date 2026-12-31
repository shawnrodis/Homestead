package com.shawnrodis.homesteadcompanion

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Delta consumer tests (patched 2026-12-31). Fixture is
 *  the same bsdiff4-generated patch as src/delta.rs tests:
 *  old = fox sentence x40 + 0..255 x4. */
class DeltaTest {

    private fun fixtureOld(): ByteArray {
        val sentence =
            "The quick brown fox jumps over the lazy dog. "
                .toByteArray(Charsets.US_ASCII)
        val out = mutableListOf<Byte>()
        repeat(40) { sentence.forEach { out.add(it) } }
        repeat(4) { for (i in 0..255) out.add(i.toByte()) }
        return out.toByteArray()
    }

    private fun fixturePatch(): ByteArray = Base64.getDecoder().decode(
        "QlNESUZGNDArAAAAAAAAADoAAAAAAAAADAsAAAAAAABCWmg5MUFZJlNZfFovYwAABcAAVZAgADDABkzUxY2Hy4XckU4UJB8Wi9jAQlpoOTFBWSZTWSSVW6EAAADgANAAYABMACAAUIYAKVA0zmqjKjgVeqO7CeE3UYJ8XckU4UJAklVuhEJaaDkxQVkmU1m2+U57AABE/////////////////////////////////////////////8ACHAABJgAJgACYAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJMABMAATAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABJgAJgACYAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABVVSAGgGgAmmAAAAATACYAAAABoBoJgRiYNAAAAAAAAAAAAEwBoAACGEGIcQ8iBESJETIoRUixAkXIwRkjRGyOEdIIjxHyQEhJESMkhJSTEnPwJQfiSklUAlZBy0lxLyYExJkTMmhNSbE3JwTknROyeE9J8T8oBQShFDKIUUoxRykH5FJKUUsphTSnFPKgVEqR+ZUyqFVKsVcrBWStFbK4V0rxXywFhLEWMshZSzFnLQWktRCWwtpbi3lwLiXIgyBuZUiI3Qupdi7l4LyQhBEJei9l8L6foX4v5gDAmCMGfqfsYQwphj9zDmIMSYoxZCmMMaY4x5kDImSMmZQypljLmYMyZozZnDOmeM+aA0JojRmkNKaY05qDUmqNWaw1prjXmwNibI2ZtDam2Nubg3Jujdm8N6b435wDgnCOGcQ4pxjjnIOSco5ZzDmnOOedA6J0jpnUOqfwdY652DsnaO2dw7p3iGO+eA8J4jxnkPKeY856D0nqPWew9p7j3nwP5P6P7PifI+Z9D/D/T/j/z6n2IWAhvuLuSKcKEhbfKc9g==")

    @Test
    fun applyBsdiffRoundtrip() {
        val new = Delta.applyBsdiff(fixtureOld(), fixturePatch())
        assertEquals(2828, new.size)
        assertEquals(
            "efd420707fc5722aae5f8e09fc5b68ac51e599f8fb927beedf7f79136fe45211",
            Delta.sha256(new))
    }

    @Test
    fun applyBsdiffRejectsGarbage() {
        assertThrows(Exception::class.java) {
            Delta.applyBsdiff(fixtureOld(), ByteArray(0))
        }
        assertThrows(Exception::class.java) {
            Delta.applyBsdiff(fixtureOld(),
                "BSDIFF40".toByteArray(Charsets.US_ASCII))
        }
        val truncated = fixturePatch().copyOf(100)
        assertThrows(Exception::class.java) {
            Delta.applyBsdiff(fixtureOld(), truncated)
        }
    }

    private fun manifest(): String = """
        {"schema": 1, "app": "homestead-companion",
         "version": "0.14.0",
         "assets": [{
           "platform": "android",
           "asset_name": "Homestead-Companion-v0.14.0.apk",
           "full_sha256": "${"a".repeat(64)}",
           "full_size": 1000,
           "deltas": [{
             "from_sha256": "${"b".repeat(64)}",
             "from_size": 900,
             "delta_asset": "Homestead-Companion-v0.14.0.apk.delta-bbbbbbbbbbbb.bsdiff",
             "delta_sha256": "${"c".repeat(64)}",
             "delta_size": 100,
             "algorithm": "bsdiff"
           }]
         }]}
    """.trimIndent()

    @Test
    fun selectDeltasValidates() {
        val deltas = Delta.selectDeltas(
            manifest(), "homestead-companion", "0.14.0",
            "android", "Homestead-Companion-v0.14.0.apk",
            "a".repeat(64), 1000)
        assertEquals(1, deltas.size)
        assertEquals(100L, deltas[0].deltaSize)
        // Digest disagreement refuses (full-download fallback).
        assertThrows(Exception::class.java) {
            Delta.selectDeltas(
                manifest(), "homestead-companion", "0.14.0",
                "android", "Homestead-Companion-v0.14.0.apk",
                "d".repeat(64), 1000)
        }
        assertThrows(Exception::class.java) {
            Delta.selectDeltas(
                manifest(), "homestead-companion", "0.15.0",
                "android", "Homestead-Companion-v0.14.0.apk",
                "a".repeat(64), 1000)
        }
    }
}
