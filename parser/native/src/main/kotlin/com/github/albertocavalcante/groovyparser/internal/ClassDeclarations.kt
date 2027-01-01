// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.internal

import com.github.albertocavalcante.groovyparser.api.GroovySourceNesting
import groovyjarjarantlr4.v4.runtime.CharStreams
import groovyjarjarantlr4.v4.runtime.Token
import org.apache.groovy.parser.antlr4.GroovyLangLexer
import org.apache.groovy.parser.antlr4.GroovyLexer
import org.apache.groovy.parser.antlr4.GroovySyntaxError
import org.codehaus.groovy.control.CompilationFailedException
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.ErrorCollector
import org.codehaus.groovy.control.SourceUnit

private val PROPERTY_OPERATORS_WITHOUT_AT = setOf(
    GroovyLexer.DOT,
    GroovyLexer.SAFE_DOT,
    GroovyLexer.SAFE_CHAIN_DOT,
    GroovyLexer.SPREAD_DOT,
    GroovyLexer.METHOD_POINTER,
    GroovyLexer.METHOD_REFERENCE,
)
private val PROPERTY_OPERATORS = PROPERTY_OPERATORS_WITHOUT_AT + GroovyLexer.AT // Direct field access: object.@class.
private val CLASS_NAMES = setOf(GroovyLexer.Identifier, GroovyLexer.CapitalizedIdentifier)
private val TYPE_KEYWORDS = setOf(
    GroovyLexer.CLASS,
    GroovyLexer.TRAIT,
    GroovyLexer.ENUM,
    GroovyLexer.RECORD,
)

/** Lexer summary of a Groovy source's package and top-level type declarations. */
internal data class SourceTypeScan(val packageName: String, val topLevelTypes: Set<String>, val hasAnyType: Boolean)

/** Distinguishes real declarations from class literals and text in comments or strings. */
internal fun hasClassDeclaration(source: String, checkCancelled: () -> Unit): Boolean {
    val lexer = GroovyLangLexer(CharStreams.fromString(source))
    lexer.removeErrorListeners()
    var previous = Token.INVALID_TYPE
    var declarationNameExpected = false
    try {
        while (true) {
            checkCancelled()
            val token = lexer.nextToken()
            when {
                token.type == Token.EOF -> return false
                token.channel != Token.DEFAULT_CHANNEL || token.type == GroovyLexer.NL -> continue
                declarationNameExpected && token.type in CLASS_NAMES -> return true
            }
            declarationNameExpected = token.type == GroovyLexer.CLASS && previous !in PROPERTY_OPERATORS
            previous = token.type
        }
    } catch (_: GroovySyntaxError) {
        // Malformed editor input is not evidence of a declaration. Cancellation and fatal errors propagate.
        return false
    }
}

/**
 * Scans [source] for its package name and top-level type declarations (`class`, `interface`, `@interface`, `trait`,
 * `enum`, `record`) without invoking the parser.
 */
internal fun scanSourceTypes(source: String, checkCancelled: () -> Unit): SourceTypeScan {
    val lexer = GroovyLangLexer(CharStreams.fromString(source))
    lexer.removeErrorListeners()
    val state = TypeScanState()
    try {
        while (true) {
            checkCancelled()
            val token = lexer.nextToken()
            if (token.type == Token.EOF) break
            state.consume(token)
        }
    } catch (_: GroovySyntaxError) {
        // Return whatever was collected before malformed input; cancellation and fatal errors propagate.
    }
    return state.toResult()
}

/**
 * Checks whether a Groovy source file found by name actually declares [className] (#3142).
 *
 * 1. Lexer scan: if the file declares a top-level type matching [className] (with matching package), accept.
 * 2. If the file has no type declarations at all and matches the package, accept (pure script).
 * 3. Otherwise (declares other types, and may also have script statements), parse to CONVERSION and accept only if
 *    one of the resulting `ModuleNode.classes` has exact name [className].
 */
internal fun sourceDeclaresClass(
    source: String,
    sourceName: String,
    className: String,
    maxNesting: Int,
    checkCancelled: () -> Unit,
): Boolean {
    val expectedPackage = className.substringBeforeLast('.', "")
    val simpleName = className.substringAfterLast('.')
    val scan = scanSourceTypes(source, checkCancelled)
    val fastAccept = scan.packageName == expectedPackage &&
        (
            simpleName in scan.topLevelTypes ||
                (!scan.hasAnyType && sourceName.substringBeforeLast('.') == simpleName)
            )
    return fastAccept || conversionDeclaresClass(source, sourceName, className, maxNesting, checkCancelled)
}

private fun conversionDeclaresClass(
    source: String,
    sourceName: String,
    className: String,
    maxNesting: Int,
    checkCancelled: () -> Unit,
): Boolean {
    checkCancelled()
    if (GroovySourceNesting.scan(source, maxNesting, checkCancelled).exceededAt != null) return false
    val config = CompilerConfiguration().apply { sourceEncoding = "UTF-8" }
    return try {
        val module = SourceUnit(sourceName, source, config, null, ErrorCollector(config)).run {
            parse()
            completePhase()
            nextPhase()
            convert()
            ast
        }
        module?.classes?.any { it.name == className } == true
    } catch (_: CompilationFailedException) {
        false
    } catch (_: StackOverflowError) {
        false
    }
}

private class TypeScanState {
    private val packageBuilder = StringBuilder()
    private val topLevelTypes = LinkedHashSet<String>()
    private var hasAnyType = false
    private var packageRecorded = false
    private var readingPackage = false
    private var packageExpectsSegment = false
    private var braceDepth = 0
    private var previous = Token.INVALID_TYPE
    private var declarationNameExpected = false

    fun consume(token: Token) {
        if (token.channel != Token.DEFAULT_CHANNEL) return
        if (readingPackage && consumePackageToken(token)) return
        if (token.type == GroovyLexer.NL) return

        when {
            declarationNameExpected && token.type in CLASS_NAMES -> {
                hasAnyType = true
                if (braceDepth == 0) topLevelTypes.add(token.text)
                declarationNameExpected = false
            }
            token.type == GroovyLexer.PACKAGE && !packageRecorded && !hasAnyType && braceDepth == 0 &&
                previous !in PROPERTY_OPERATORS -> {
                readingPackage = true
                packageExpectsSegment = true
                declarationNameExpected = false
            }
            else -> {
                updateDepth(token.type)
                declarationNameExpected = isTypeKeyword(token.type, previous)
            }
        }
        previous = token.type
    }

    fun toResult(): SourceTypeScan = SourceTypeScan(
        packageName = packageBuilder.toString().removeSuffix("."),
        topLevelTypes = topLevelTypes,
        hasAnyType = hasAnyType,
    )

    private fun consumePackageToken(token: Token): Boolean {
        val consumed = when {
            token.type == GroovyLexer.NL -> packageExpectsSegment
            token.type == GroovyLexer.SEMI -> {
                finishPackage()
                true
            }
            token.type == GroovyLexer.DOT && !packageExpectsSegment -> {
                packageBuilder.append('.')
                packageExpectsSegment = true
                true
            }
            packageExpectsSegment && token.text.isNotEmpty() && Character.isJavaIdentifierStart(token.text[0]) -> {
                packageBuilder.append(token.text)
                packageExpectsSegment = false
                true
            }
            else -> false
        }
        if (!consumed) finishPackage()
        return consumed
    }

    private fun finishPackage() {
        readingPackage = false
        packageRecorded = true
        previous = Token.INVALID_TYPE
    }

    private fun updateDepth(type: Int) {
        when (type) {
            GroovyLexer.LBRACE -> braceDepth++
            GroovyLexer.RBRACE -> braceDepth = (braceDepth - 1).coerceAtLeast(0)
        }
    }

    private fun isTypeKeyword(type: Int, before: Int): Boolean =
        (type in TYPE_KEYWORDS && before !in PROPERTY_OPERATORS) ||
            (type == GroovyLexer.INTERFACE && before !in PROPERTY_OPERATORS_WITHOUT_AT)
}
