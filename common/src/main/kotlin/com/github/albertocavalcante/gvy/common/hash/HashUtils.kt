// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.common.hash

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

private val LOWER_HEX = HexFormat.of()

/**
 * Utilities for computing cryptographic hashes.
 *
 * Provides functions for:
 * - SHA-256 hashing
 * - Content fingerprinting
 * - Cache key generation
 *
 * All functions are thread-safe and produce deterministic results.
 */

/**
 * Formats a byte array as a lowercase hexadecimal string without per-byte formatter allocations.
 */
fun ByteArray.toHexString(): String = LOWER_HEX.formatHex(this)

/**
 * Computes the SHA-256 hash of a string using UTF-8 encoding.
 *
 * This function:
 * - Uses the SHA-256 algorithm
 * - Returns a hexadecimal string representation (64 characters)
 * - Is deterministic: same input always produces same output
 * - Is thread-safe
 *
 * Common use cases:
 * - Cache key generation
 * - Content fingerprinting
 * - Change detection
 *
 * Examples:
 * - `sha256("hello")` → `"2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"`
 * - `sha256("")` → `"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"`
 *
 * @param input The string to hash
 * @return The SHA-256 hash as a lowercase hexadecimal string (64 characters)
 */
fun sha256(input: String): String = sha256(input.toByteArray(StandardCharsets.UTF_8))

/**
 * Computes the SHA-256 hash of a byte array.
 *
 * @param bytes The bytes to hash
 * @return The SHA-256 hash as a lowercase hexadecimal string (64 characters)
 */
fun sha256(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return LOWER_HEX.formatHex(digest.digest(bytes))
}
