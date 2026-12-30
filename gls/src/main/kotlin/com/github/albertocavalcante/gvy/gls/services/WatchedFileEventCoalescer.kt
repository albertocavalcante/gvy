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
 * Coalesces a burst of watched-file events into one or two ordered batches.
 *
 * Normal bursts without delete-then-recreate transitions collapse into a single batch. When any
 * URI transitions from `Deleted` to `Created`/`Changed`, the burst splits into two ordered passes
 * (deletions first, recreations/changes second) so folder delete-and-recreate bursts still observe
 * child removal before re-adding and re-indexing updated children.
 */
internal fun coalesceFileEventBatches(events: List<FileEvent>): List<List<FileEvent>> {
    if (events.size <= 1) return if (events.isEmpty()) emptyList() else listOf(events)
    val byUri = LinkedHashMap<String, CoalescedEventKind>(events.size)
    for (event in events) {
        byUri[event.uri] = mergeEventKind(byUri[event.uri], event.type)
    }
    if (byUri.values.none { it == CoalescedEventKind.RECREATED }) {
        return listOf(
            byUri.map { (uri, kind) ->
                FileEvent(uri, toSingleChangeType(kind))
            },
        )
    }
    val deletePass = mutableListOf<FileEvent>()
    val applyPass = mutableListOf<FileEvent>()
    for ((uri, kind) in byUri) {
        when (kind) {
            CoalescedEventKind.DELETED -> deletePass.add(FileEvent(uri, FileChangeType.Deleted))
            CoalescedEventKind.CREATED -> applyPass.add(FileEvent(uri, FileChangeType.Created))
            CoalescedEventKind.CHANGED -> applyPass.add(FileEvent(uri, FileChangeType.Changed))
            CoalescedEventKind.RECREATED -> {
                deletePass.add(FileEvent(uri, FileChangeType.Deleted))
                applyPass.add(FileEvent(uri, FileChangeType.Created))
            }
        }
    }
    return listOf(deletePass, applyPass)
}

private fun toSingleChangeType(kind: CoalescedEventKind): FileChangeType = when (kind) {
    CoalescedEventKind.CREATED, CoalescedEventKind.RECREATED -> FileChangeType.Created
    CoalescedEventKind.CHANGED -> FileChangeType.Changed
    CoalescedEventKind.DELETED -> FileChangeType.Deleted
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
