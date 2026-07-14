package io.github.ghostcode94.gateway.config

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RawQueryValidatorTest {
    @Test
    fun `accepts an RFC query with valid UTF-8 escapes`() {
        assertTrue(RawQueryValidator.isValid("tag=a%20b&name=caf%C3%A9&next=%2Fitems%3Fx%3D1"))
    }

    @Test
    fun `rejects malformed escaped and raw query characters`() {
        listOf("x=%zz", "x=%2", "x=%C0%AF", "x=%00", "x=bad value", "x=é", "x=bad\\value")
            .forEach { query -> assertFalse(RawQueryValidator.isValid(query), query) }
    }
}
