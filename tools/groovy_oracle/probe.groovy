// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Oracle probe. Runs on every Groovy release line from 2.4 to 6.0, so it sticks to syntax all of them accept.
// Usage: groovy.ui.GroovyMain probe.groovy <source-file>...
// Each source file yields one stdout line: "@@ORACLE {"parse":<verdict>,"compile":<verdict>}".
//   parse   SourceUnit parse + convert, no CompilationUnit, so no AST transform runs.
//   compile a fresh CompilationUnit taken to CLASS_GENERATION, in memory (nothing is written, no extra classpath).
// A rejected verdict carries line, column and message of the first error; compile adds the failing phase.

import org.codehaus.groovy.control.CompilationUnit
import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.ErrorCollector
import org.codehaus.groovy.control.Phases
import org.codehaus.groovy.control.SourceUnit
import org.codehaus.groovy.control.messages.SyntaxErrorMessage

def esc = { String s ->
    StringBuilder sb = new StringBuilder()
    for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i)
        if (c == (char) '"') sb.append('\\"')
        else if (c == (char) '\\') sb.append('\\\\')
        else if (c == (char) '\n') sb.append('\\n')
        else if (c == (char) '\r') sb.append('\\r')
        else if (c == (char) '\t') sb.append('\\t')
        else if (c < (char) 32) sb.append(String.format('\\u%04x', (int) c))
        else sb.append(c)
    }
    sb.toString()
}

def phaseNames = ['INITIALIZATION', 'PARSING', 'CONVERSION', 'SEMANTIC_ANALYSIS', 'CANONICALIZATION',
                  'INSTRUCTION_SELECTION', 'CLASS_GENERATION', 'OUTPUT', 'FINALIZATION']

// errors: the collector's list; crash: class name of an exception that left no collected error; phase: or null
def verdict = { errors, String crash, String phase ->
    String json
    if (errors == null || errors.isEmpty()) {
        json = crash == null ? '"accepted":true' : '"accepted":false,"line":0,"column":0,"message":"' + esc('crash: ' + crash) + '"'
    } else {
        def first = errors.get(0)
        int line = 0
        int column = 0
        String message
        if (first instanceof SyntaxErrorMessage) {
            def cause = first.getCause()
            line = cause.getStartLine()
            column = cause.getStartColumn()
            message = cause.getOriginalMessage()
        } else if (first.getClass().getSimpleName() == 'ExceptionMessage') {
            message = String.valueOf(first.getCause())
        } else {
            message = String.valueOf(first)
        }
        message = message.readLines().find { it.trim() } ?: ''
        json = '"accepted":false,"line":' + line + ',"column":' + column + ',"message":"' + esc(message.trim()) + '"'
    }
    if (phase != null && !json.startsWith('"accepted":true')) json += ',"phase":"' + phase + '"'
    '{' + json + '}'
}

println('@@ENV ' + GroovySystem.getVersion() + ' ' + System.getProperty('java.version') + ' ' + System.getProperty('java.vendor'))

args.each { String path ->
    String name = new File(path).name
    String text = new File(path).getText('UTF-8')

    CompilerConfiguration parseConfig = new CompilerConfiguration()
    SourceUnit unit = new SourceUnit(name, text, parseConfig, null, new ErrorCollector(parseConfig))
    String parseCrash = null
    try {
        unit.parse()
        unit.completePhase()
        unit.nextPhase()
        unit.convert()
    } catch (Throwable t) {
        parseCrash = t.getClass().getName()
    }
    String parseJson = verdict(unit.getErrorCollector().getErrors(), parseCrash, null)

    CompilationUnit compilation = new CompilationUnit(new CompilerConfiguration())
    compilation.addSource(name, text)
    String compileCrash = null
    try {
        compilation.compile(Phases.CLASS_GENERATION)
    } catch (Throwable t) {
        compileCrash = t.getClass().getName()
    }
    def compileErrors = compilation.getErrorCollector().getErrors()
    boolean failed = compileCrash != null || (compileErrors != null && !compileErrors.isEmpty())
    String phase = failed ? phaseNames[compilation.getPhase() - 1] : null
    String compileJson = verdict(compileErrors, compileCrash, phase)

    println('@@ORACLE {"parse":' + parseJson + ',"compile":' + compileJson + '}')
}
