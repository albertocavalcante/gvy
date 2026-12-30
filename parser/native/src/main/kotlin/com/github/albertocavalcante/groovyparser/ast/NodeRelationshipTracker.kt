// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.groovyparser.ast

import io.github.oshai.kotlinlogging.KotlinLogging
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.ModuleNode
import java.net.URI
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks parent-child relationships between AST nodes and their URI mappings.
 * Extracted from the original visitor implementation to provide focused responsibility.
 */
class NodeRelationshipTracker {
    private val logger = KotlinLogging.logger {}

    // Parent tracking using a stack - following fork-groovy pattern
    private val nodeStack = ArrayDeque<ASTNode>()

    // Node storage per URI for cross-file support - using thread-safe collections
    private val nodesByUri = ConcurrentHashMap<URI, MutableCollection<ASTNode>>()
    private val classNodesByUri = ConcurrentHashMap<URI, MutableCollection<ClassNode>>()

    // Lazily built line bucket index per URI for O(nodes on line + multiline) position queries.
    // Invalidated whenever a new node is pushed for that URI or the tracker is cleared.
    private val lineIndexByUri = ConcurrentHashMap<URI, LineNodeIndex>()

    // Module storage - source of truth for class definitions
    private val modulesByUri = ConcurrentHashMap<URI, ModuleNode>()

    // Parent-child relationships
    // NOTE: Tradeoff:
    // Use identity semantics for ASTNode keys to avoid collisions from overridden equals/hashCode (e.g., ClassNode).
    // Synchronization is sufficient here because writes happen during compilation and reads are short-lived queries.
    private val parentMap = Collections.synchronizedMap(IdentityHashMap<ASTNode, ASTNode>())
    private val childrenMap = Collections.synchronizedMap(IdentityHashMap<ASTNode, OrderedIdentitySet<ASTNode>>())

    // URI mapping for nodes
    // NOTE: Tradeoff:
    // Same rationale as parentMap: we need stable, identity-based node->URI mapping across the tracked node graph.
    private val nodeUriMap = Collections.synchronizedMap(IdentityHashMap<ASTNode, URI>())

    /**
     * Push a node onto the tracking stack and establish relationships.
     */
    fun pushNode(node: ASTNode, currentUri: URI?) {
        // Track parent-child relationship
        if (nodeStack.isNotEmpty()) {
            val parent = nodeStack.last()
            parentMap[node] = parent
            childrenMap.computeIfAbsent(parent) { OrderedIdentitySet() }.add(node)
        }

        // Add to stack
        nodeStack.addLast(node)

        // Store by URI if available
        currentUri?.let { uri ->
            nodeUriMap[node] = uri

            // Add to nodes collection (use identity-based Set to avoid ClassNode.equals() deduplication)
            val added = nodesByUri.computeIfAbsent(uri) {
                Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
            }.add(node)
            if (added) {
                lineIndexByUri.remove(uri)
            }

            if (node is ClassNode) {
                if (logger.isDebugEnabled()) {
                    // NOTE: Stdout is reserved for JSON-RPC in stdio mode; debug output must go through the logger.
                    logger.debug {
                        "[pushNode] ClassNode ${node.name} @ ${node.lineNumber}:${node.columnNumber}, " +
                            "id=${System.identityHashCode(node)}, added=$added"
                    }
                }
            }

            // Track class nodes separately for quick access (use identity-based Set)
            if (node is ClassNode) {
                classNodesByUri.computeIfAbsent(uri) {
                    Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
                }.add(node)
            }
        }
    }

    /**
     * Pop the top node from the tracking stack.
     */
    fun popNode() {
        if (nodeStack.isNotEmpty()) {
            nodeStack.removeLast()
        }
    }

    /**
     * Get the parent of the specified node.
     */
    fun getParent(node: ASTNode): ASTNode? = parentMap[node]

    /**
     * Get the direct children of the specified node.
     */
    fun getChildren(node: ASTNode): List<ASTNode> = childrenMap[node]?.toList() ?: emptyList()

    /**
     * Get the URI associated with the specified node.
     */
    fun getUri(node: ASTNode): URI? = nodeUriMap[node]

    /**
     * Get all nodes for a specific URI.
     */
    fun getNodes(uri: URI): List<ASTNode> {
        val set = nodesByUri[uri] ?: return emptyList()
        return synchronized(set) { set.toList() }
    }

    /**
     * Returns only nodes for [uri] whose 1-based Groovy line span covers [groovyLine] (single-line nodes on
     * [groovyLine] plus multi-line nodes spanning it). Avoids copying and scanning all file nodes on every query.
     */
    internal fun getCandidateNodesAtLine(uri: URI, groovyLine: Int): List<ASTNode> =
        getNodesInLineRange(uri, groovyLine, groovyLine)

    /**
     * Returns nodes for [uri] whose 1-based Groovy line span overlaps `[startLine, endLine]` (single-line nodes
     * within the range plus multi-line nodes overlapping it). Avoids copying and scanning all file nodes on
     * viewport-scoped queries.
     */
    fun getNodesInLineRange(uri: URI, startLine: Int, endLine: Int): List<ASTNode> {
        if (endLine < startLine || endLine <= 0) return emptyList()
        val index = lineIndexByUri[uri] ?: run {
            val set = nodesByUri[uri] ?: return emptyList()
            val snapshot = synchronized(set) { set.toList() }
            val built = LineNodeIndex.build(snapshot)
            lineIndexByUri.putIfAbsent(uri, built) ?: built
        }
        return index.nodesInRange(startLine, endLine)
    }

    /**
     * Get all nodes from all URIs.
     */
    fun getAllNodes(): List<ASTNode> = nodesByUri.values.flatMap { set ->
        synchronized(set) { set.toList() }
    }

    /**
     * Store the ModuleNode for a URI.
     * This is used as the source of truth for class definitions.
     */
    fun setModuleNode(uri: URI, module: ModuleNode) {
        modulesByUri[uri] = module
    }

    /**
     * Get all class nodes from all URIs.
     *
     * Returns ONLY class definitions (not type references like imports, superclasses, constructor types).
     * Uses ModuleNode.classes as the source of truth - zero heuristics, deterministic behavior.
     *
     * This approach eliminates:
     * - Type references tracked for navigation (e.g., Person ClassNode at constructor call site)
     * - Library classes (java.*, groovy.*, etc.)
     * - Script wrapper classes (unless user-defined)
     *
     * The Groovy compiler maintains ModuleNode.classes as the definitive list of class declarations,
     * so we leverage that instead of heuristic filtering.
     */
    fun getAllClassNodes(): List<ClassNode> {
        val result = modulesByUri.values.flatMap { module ->
            collectClassDefinitions(module)
        }
        if (logger.isDebugEnabled()) {
            // NOTE: Stdout is reserved for JSON-RPC in stdio mode; debug output must go through the logger.
            logger.debug { "[getAllClassNodes] Found ${result.size} classes:" }
            result.forEach { cls ->
                logger.debug {
                    "- ${cls.name} @ Line ${cls.lineNumber}:${cls.columnNumber}"
                }
            }
        }
        return result
    }

    /**
     * Collect all class definitions from a module, including nested/inner classes.
     *
     * Groovy lists inner and anonymous classes in [ModuleNode.classes] as well as under their
     * enclosing [ClassNode.innerClasses], so track visited instances by identity to emit each
     * class definition once while preserving traversal order.
     */
    private fun collectClassDefinitions(module: ModuleNode): List<ClassNode> {
        val seen = Collections.newSetFromMap(IdentityHashMap<ClassNode, Boolean>())
        val result = mutableListOf<ClassNode>()
        module.classes.forEach { classNode ->
            collectClassHierarchy(classNode, seen, result)
        }
        return result
    }

    /**
     * Recursively collect a class and its inner classes into [result], skipping already visited instances.
     */
    private fun collectClassHierarchy(
        classNode: ClassNode,
        seen: MutableSet<ClassNode>,
        result: MutableList<ClassNode>,
    ) {
        if (!seen.add(classNode)) return
        result.add(classNode)
        val innerIterator = classNode.innerClasses ?: return
        while (innerIterator.hasNext()) {
            collectClassHierarchy(innerIterator.next(), seen, result)
        }
    }

    /**
     * Check if ancestor contains descendant in the node tree.
     */
    fun contains(ancestor: ASTNode, descendant: ASTNode): Boolean {
        val visited = Collections.newSetFromMap(IdentityHashMap<ASTNode, Boolean>())
        var current: ASTNode? = descendant
        while (current != null && visited.add(current)) {
            if (current === ancestor) return true
            current = parentMap[current]
        }
        return false
    }

    /**
     * Clear all tracking data.
     */
    fun clear() {
        nodeStack.clear()
        nodesByUri.clear()
        classNodesByUri.clear()
        lineIndexByUri.clear()
        modulesByUri.clear()
        parentMap.clear()
        childrenMap.clear()
        nodeUriMap.clear()
    }

    /**
     * Get the current stack depth for debugging.
     */
    fun getStackDepth(): Int = nodeStack.size

    private class OrderedIdentitySet<T : Any> {
        private val index = IdentityHashMap<T, Unit>()
        private val items = mutableListOf<T>()
        private val lock = Any()

        fun add(item: T) {
            synchronized(lock) {
                if (index.containsKey(item)) return
                index[item] = Unit
                items.add(item)
            }
        }

        fun toList(): List<T> = synchronized(lock) {
            items.toList()
        }
    }

    private class LineNodeIndex(
        private val singleLineByLine: Map<Int, List<ASTNode>>,
        private val multiLine: List<ASTNode>,
    ) {
        fun nodesInRange(startLine: Int, endLine: Int): List<ASTNode> {
            if (endLine < startLine || endLine <= 0) return emptyList()
            if (startLine == endLine && multiLine.isEmpty()) return singleLineByLine[startLine].orEmpty()
            val clampedStart = maxOf(1, startLine)
            val result = ArrayList<ASTNode>(DEFAULT_MULTILINE_CANDIDATE_CAPACITY)
            val rangeSize = endLine.toLong() - clampedStart.toLong() + 1L
            if (rangeSize <= singleLineByLine.size) {
                for (line in clampedStart..endLine) {
                    singleLineByLine[line]?.let(result::addAll)
                }
            } else {
                for ((line, nodes) in singleLineByLine) {
                    if (line in clampedStart..endLine) {
                        result.addAll(nodes)
                    }
                }
            }
            for (node in multiLine) {
                if (node.lineNumber <= endLine && node.lastLineNumber >= clampedStart) {
                    result.add(node)
                }
            }
            return result
        }

        companion object {
            private const val DEFAULT_MULTILINE_CANDIDATE_CAPACITY = 8

            fun build(nodes: List<ASTNode>): LineNodeIndex {
                val byLine = HashMap<Int, MutableList<ASTNode>>()
                val multiLine = mutableListOf<ASTNode>()
                for (node in nodes) {
                    val startLine = node.lineNumber
                    if (startLine <= 0 || node.columnNumber <= 0) continue
                    val endLine = if (node.lastLineNumber > 0) node.lastLineNumber else startLine
                    if (endLine == startLine) {
                        byLine.getOrPut(startLine) { mutableListOf() }.add(node)
                    } else if (endLine > startLine) {
                        multiLine.add(node)
                    }
                }
                return LineNodeIndex(byLine, multiLine)
            }
        }
    }
}
