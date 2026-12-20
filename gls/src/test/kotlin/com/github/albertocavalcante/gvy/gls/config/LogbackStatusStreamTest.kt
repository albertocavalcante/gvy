// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.config

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.util.LogbackMDCAdapter
import ch.qos.logback.core.status.ErrorStatus
import ch.qos.logback.core.status.InfoStatus
import ch.qos.logback.core.status.StatusUtil
import ch.qos.logback.core.status.WarnStatus
import ch.qos.logback.core.util.StatusPrinter2
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@ResourceLock(Resources.SYSTEM_OUT)
@ResourceLock(Resources.SYSTEM_ERR)
class LogbackStatusStreamTest {
    @Test
    fun `startup warnings go to stderr without routine status noise or stdout pollution`() {
        val context = LoggerContext().apply { mdcAdapter = LogbackMDCAdapter() }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        try {
            System.setOut(PrintStream(stdout, true, Charsets.UTF_8))
            System.setErr(PrintStream(stderr, true, Charsets.UTF_8))
            context.statusManager.add(WarnStatus("warning before configuration", this))
            JoranConfigurator().apply {
                this.context = context
                doConfigure(assertNotNull(javaClass.classLoader.getResource("logback.xml")))
            }
            // Match LogbackServiceProvider's startup fallback after auto-configuration.
            if (!StatusUtil.contextHasStatusListener(context)) {
                StatusPrinter2().printInCaseOfErrorsOrWarnings(context)
            }
            // Repeated lifecycle start must not replay earlier warnings again.
            context.statusManager.copyOfStatusListenerList
                .filterIsInstance<StderrWarningStatusListener>().single().start()
            context.statusManager.add(InfoStatus("routine configuration status", this))
            context.statusManager.add(WarnStatus("warning after configuration", this))
            context.statusManager.add(ErrorStatus("error after configuration", this))

            assertEquals("", stdout.toString(Charsets.UTF_8))
            val output = stderr.toString(Charsets.UTF_8)
            assertEquals(1, output.lineSequence().count { it.contains("warning before configuration") })
            assertTrue(output.contains("warning after configuration"))
            assertTrue(output.contains("error after configuration"))
            assertTrue(!output.contains("|-INFO"))
        } finally {
            context.stop()
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }
}
