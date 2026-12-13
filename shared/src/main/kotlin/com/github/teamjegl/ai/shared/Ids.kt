package com.github.teamjegl.ai.shared

import java.util.Locale
import java.util.UUID

private val uuid7 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

/** True for the lowercase canonical text of an RFC 9562 UUID v7. */
fun isUuid7(value: String?): Boolean = value != null && uuid7.matches(value)

/** Parses a lowercase canonical UUID v7, or returns null. */
fun parseUuid7(value: String?): UUID? = if (isUuid7(value)) UUID.fromString(value) else null

/** True when the UUID is an RFC 9562 version 7 identifier. */
fun UUID.isVersion7(): Boolean = version() == 7 && variant() == 2

/** Canonical lowercase text. */
fun UUID.text(): String = toString().lowercase(Locale.ROOT)
