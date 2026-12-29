// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.provider

import com.github.albertocavalcante.groovyparser.GroovyParserFacade
import com.github.albertocavalcante.groovyparser.api.ParseUnit
import com.github.albertocavalcante.groovyparser.api.ParserCapabilities
import com.github.albertocavalcante.groovyparser.api.ParserProvider
import com.github.albertocavalcante.nativeapi.ParseRequest
import com.github.albertocavalcante.nativeapi.ParseResult
import java.nio.file.Path

class NativeParserProvider internal constructor(private val parseRequest: (ParseRequest) -> ParseResult) :
    ParserProvider {

    constructor(facade: GroovyParserFacade = GroovyParserFacade()) : this(facade::parse)

    override val name: String = "native"

    override val capabilities: ParserCapabilities = ParserCapabilities(
        supportsErrorRecovery = true,
        supportsCommentPreservation = false,
        // The public ParseUnit.typeAt adapter is not wired to the native symbol table.
        supportsSymbolResolution = false,
        supportsRefactoring = false,
    )

    override fun parse(source: String, path: Path?): ParseUnit {
        val uri = path?.toUri() ?: java.net.URI.create("file:///unnamed.groovy")
        val request = ParseRequest(uri = uri, content = source)
        val result = parseRequest(request)
        // NativeParseUnit only retains detached AST/diagnostics/symbol data; close the per-parse loader immediately.
        return result.compilationUnit.classLoader.use {
            NativeParseUnit(source, path, result)
        }
    }
}
