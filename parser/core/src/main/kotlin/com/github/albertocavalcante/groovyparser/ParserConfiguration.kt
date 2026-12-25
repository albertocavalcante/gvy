// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionCheck
import com.github.albertocavalcante.groovyparser.api.syntax.GroovySyntaxVersionChecks
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Configuration for the Groovy parser.
 * Uses a builder-style fluent API for configuration.
 */
class ParserConfiguration {
    /**
     * The language level to check the source against. The bundled Groovy 4.0 parser reads the source whatever the
     * level; constructs that the level rejects are reported as errors and constructs it reads differently as
     * warnings. See [GroovyLanguageLevel].
     */
    var languageLevel: GroovyLanguageLevel = GroovyLanguageLevel.POPULAR
        private set

    /** Tab size for column calculations */
    var tabSize: Int = 1
        private set

    /** Character encoding for reading source files */
    var characterEncoding: Charset = StandardCharsets.UTF_8
        private set

    /** Whether to store tokens in the AST */
    var storeTokens: Boolean = true
        private set

    /** Whether to attribute comments to AST nodes */
    var attributeComments: Boolean = true
        private set

    /**
     * Lenient mode for error recovery.
     * When true, the parser will try to recover from errors and return
     * partial ASTs when possible, collecting all errors as problems.
     * When false, parsing stops at the first critical error.
     */
    var lenientMode: Boolean = true
        private set

    /**
     * Whether to collect warnings in addition to errors.
     * When true, warnings will be included in the problems list.
     * The warning that a [languageLevel] was not checked is included either way.
     */
    var collectWarnings: Boolean = true
        private set

    /**
     * Finds the checker that reports syntax the [languageLevel] does not accept. By default it is looked up on the
     * class path at each parse (`null` when none is there). See [setSyntaxVersionCheck].
     */
    var syntaxVersionCheckSource: () -> GroovySyntaxVersionCheck? = { GroovySyntaxVersionChecks.default() }
        internal set

    /**
     * Uses [check] instead of looking one up on the class path. Pass `null` to run without one, which makes a
     * parse at a level that needs a check report that the level was not checked.
     */
    fun setSyntaxVersionCheck(check: GroovySyntaxVersionCheck?): ParserConfiguration {
        this.syntaxVersionCheckSource = { check }
        return this
    }

    /**
     * Sets the language level.
     */
    fun setLanguageLevel(level: GroovyLanguageLevel): ParserConfiguration {
        this.languageLevel = level
        return this
    }

    /**
     * Sets the tab size for column calculations.
     */
    fun setTabSize(tabSize: Int): ParserConfiguration {
        this.tabSize = tabSize
        return this
    }

    /**
     * Sets the character encoding for reading source files.
     */
    fun setCharacterEncoding(encoding: Charset): ParserConfiguration {
        this.characterEncoding = encoding
        return this
    }

    /**
     * Sets whether to store tokens in the AST.
     */
    fun setStoreTokens(storeTokens: Boolean): ParserConfiguration {
        this.storeTokens = storeTokens
        return this
    }

    /**
     * Sets whether to attribute comments to AST nodes.
     */
    fun setAttributeComments(attributeComments: Boolean): ParserConfiguration {
        this.attributeComments = attributeComments
        return this
    }

    /**
     * Sets lenient mode for error recovery.
     * When true (default), tries to recover and return partial ASTs.
     */
    fun setLenientMode(lenient: Boolean): ParserConfiguration {
        this.lenientMode = lenient
        return this
    }

    /**
     * Sets whether to collect warnings.
     */
    fun setCollectWarnings(collect: Boolean): ParserConfiguration {
        this.collectWarnings = collect
        return this
    }
}
