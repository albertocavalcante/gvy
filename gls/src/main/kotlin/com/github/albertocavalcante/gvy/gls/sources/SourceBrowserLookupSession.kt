package com.github.albertocavalcante.gvy.gls.sources

/** One request's held compilation context and accumulated selected-origin guards; never cached or persisted. */
class SourceBrowserLookupSession(
    val locateType: suspend (String) -> SourceLookupResult,
    val isCurrent: () -> Boolean,
    val validateCurrent: () -> Boolean = isCurrent,
)
