// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser

import java.io.IOException

/**
 * The compiler's Groovy SDK fallback, for class loaders outside a compile that must agree with it (#2596).
 *
 * It exposes exactly the classes [RuntimeGroovySdk] indexes: the server's own Groovy core, verified by digest. Other
 * Groovy modules the server bundles (`groovy-json`, `groovy-xml`, ...) and the rest of the server's classpath are never
 * returned.
 */
object TrustedGroovyCore {
    /**
     * Whether the server has a trusted Groovy core index. Without one (a build that does not package the index, such as
     * the Bazel deploy jar), [loadClass] always returns null, and the compiler has no SDK fallback either.
     */
    val isAvailable: Boolean get() = RuntimeGroovySdk.current() != null

    /**
     * The server's Groovy core class named [binaryName], or null when it is not in the trusted core set, the server has
     * no trusted Groovy core, or the class no longer matches its recorded digest or origin.
     */
    fun loadClass(binaryName: String): Class<*>? = try {
        RuntimeGroovySdk.current()?.load(binaryName)
    } catch (_: IOException) {
        null
    } catch (_: ClassNotFoundException) {
        null
    }
}
