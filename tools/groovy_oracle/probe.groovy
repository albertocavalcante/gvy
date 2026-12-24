// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Parse-only probe. Runs on every Groovy release line from 2.4 to 6.0, so it sticks to syntax all of them accept.
// Usage: groovy.ui.GroovyMain probe.groovy <source-file>...
// Each source file yields one stdout line: "@@ORACLE <json>". No CompilationUnit is created, so no AST transform runs.

import org.codehaus.groovy.control.CompilerConfiguration
import org.codehaus.groovy.control.ErrorCollector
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

println('@@ENV ' + GroovySystem.getVersion() + ' ' + System.getProperty('java.version') + ' ' + System.getProperty('java.vendor'))

args.each { String path ->
    String text = new File(path).getText('UTF-8')
    CompilerConfiguration config = new CompilerConfiguration()
    SourceUnit unit = new SourceUnit(new File(path).name, text, config, null, new ErrorCollector(config))
    String crash = null
    try {
        unit.parse()
        unit.completePhase()
        unit.nextPhase()
        unit.convert()
    } catch (Throwable t) {
        crash = t.getClass().getName()
    }
    def errors = unit.getErrorCollector().getErrors()
    String json
    if (errors == null || errors.isEmpty()) {
        json = crash == null
            ? '{"accepted":true}'
            : '{"accepted":false,"line":0,"column":0,"message":"' + esc('crash: ' + crash) + '"}'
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
        } else {
            message = String.valueOf(first)
        }
        message = message.readLines().find { it.trim() } ?: ''
        json = '{"accepted":false,"line":' + line + ',"column":' + column + ',"message":"' + esc(message.trim()) + '"}'
    }
    println('@@ORACLE ' + json)
}
