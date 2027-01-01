// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.jenkins.plugins

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PluginsTxtLineParserTest {

    @Test
    fun `parses pinned plugin with inline comment`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = "5.0", url = null),
            PluginsTxtLineParser.parseLine("git:5.0 # pinned"),
        )
    }

    @Test
    fun `parses unversioned plugin with inline comment`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = null, url = null),
            PluginsTxtLineParser.parseLine("git # latest"),
        )
    }

    @Test
    fun `parses bare plugin name without version`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = null, url = null),
            PluginsTxtLineParser.parseLine("git"),
        )
    }

    @Test
    fun `parses plugin with version and https url`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = "5.0", url = "https://example.com/git.hpi"),
            PluginsTxtLineParser.parseLine("git:5.0:https://example.com/git.hpi"),
        )
    }

    @Test
    fun `parses plugin with version url and inline comment`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = "5.0", url = "https://example.com/git.hpi"),
            PluginsTxtLineParser.parseLine("  git:5.0:https://example.com/git.hpi # custom build  "),
        )
    }

    @Test
    fun `treats empty version segment as null while preserving url`() {
        assertEquals(
            PluginsTxtEntry(name = "git", version = null, url = null),
            PluginsTxtLineParser.parseLine("git:"),
        )
        assertEquals(
            PluginsTxtEntry(name = "git", version = null, url = "https://example.com/git.hpi"),
            PluginsTxtLineParser.parseLine("git::https://example.com/git.hpi"),
        )
    }

    @Test
    fun `returns null for blank lines comments and missing name`() {
        assertNull(PluginsTxtLineParser.parseLine(""))
        assertNull(PluginsTxtLineParser.parseLine("   "))
        assertNull(PluginsTxtLineParser.parseLine("# comment only"))
        assertNull(PluginsTxtLineParser.parseLine("  # indented comment"))
        assertNull(PluginsTxtLineParser.parseLine(":5.0"))
    }
}
