// SPDX-FileCopyrightText: 2026 Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.services

import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent

private enum class CoalescedEventKind {
    CREATED,
    CHANGED,
    DELETED,
    RECREATED,
}

/**
 * Coalesces a burst of watched-file events per URI in arrival order.
 *
 * Redundant events for the same URI collapse while preserving distinct URIs, final deletes, and
 * delete-then-recreate pairs (which folder and atomic-save handling need to prune stale children).
 */
internal fun coalesceFileEvents(events: List<FileEvent>): List<FileEvent> {
    if (events.size <= 1) return events
    val byUri = LinkedHashMap<String, CoalescedEventKind>(events.size)
    for (event in events) {
        byUri[event.uri] = mergeEventKind(byUri[event.uri], event.type)
    }
    return buildList(byUri.size) {
        for ((uri, kind) in byUri) {
            when (kind) {
                CoalescedEventKind.CREATED -> add(FileEvent(uri, FileChangeType.Created))
                CoalescedEventKind.CHANGED -> add(FileEvent(uri, FileChangeType.Changed))
                CoalescedEventKind.DELETED -> add(FileEvent(uri, FileChangeType.Deleted))
                CoalescedEventKind.RECREATED -> {
                    add(FileEvent(uri, FileChangeType.Deleted))
                    add(FileEvent(uri, FileChangeType.Created))
                }
            }
        }
    }
}

private fun mergeEventKind(current: CoalescedEventKind?, incoming: FileChangeType): CoalescedEventKind =
    when (incoming) {
        FileChangeType.Deleted -> CoalescedEventKind.DELETED
        FileChangeType.Created -> when (current) {
            CoalescedEventKind.DELETED, CoalescedEventKind.RECREATED -> CoalescedEventKind.RECREATED
            else -> CoalescedEventKind.CREATED
        }
        FileChangeType.Changed -> when (current) {
            null, CoalescedEventKind.CHANGED -> CoalescedEventKind.CHANGED
            CoalescedEventKind.CREATED -> CoalescedEventKind.CREATED
            CoalescedEventKind.DELETED, CoalescedEventKind.RECREATED -> CoalescedEventKind.RECREATED
        }
    }
