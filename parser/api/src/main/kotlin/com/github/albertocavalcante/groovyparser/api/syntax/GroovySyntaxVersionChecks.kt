// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.api.syntax

import java.util.ServiceLoader

/** Finds the [GroovySyntaxVersionCheck] on the class path. */
object GroovySyntaxVersionChecks {
    /**
     * The first implementation visible to this library's class loader, or `null` when none is on the class path.
     * Callers must treat `null` as "not checked", not as "accepted".
     */
    fun default(): GroovySyntaxVersionCheck? = find(GroovySyntaxVersionChecks::class.java.classLoader)

    /** The first implementation registered in [classLoader], or `null` when there is none. */
    fun find(classLoader: ClassLoader?): GroovySyntaxVersionCheck? =
        ServiceLoader.load(GroovySyntaxVersionCheck::class.java, classLoader).iterator().let {
            if (it.hasNext()) it.next() else null
        }
}
