// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.config

import ch.qos.logback.core.status.OnErrorConsoleStatusListener
import ch.qos.logback.core.status.Status

/** Keep Logback's own startup problems off CLI and protocol stdout without printing routine status messages. */
class StderrWarningStatusListener : OnErrorConsoleStatusListener() {
    override fun start() {
        if (isStarted) return
        // Replay buffered warnings ourselves: the base retrospective printer also prints informational status.
        retrospective = 0
        super.start()
        context?.statusManager?.copyOfStatusList.orEmpty().forEach(::addStatusEvent)
    }

    override fun addStatusEvent(status: Status) {
        if (status.effectiveLevel >= Status.WARN) super.addStatusEvent(status)
    }
}
