// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.native

import com.github.albertocavalcante.gvy.common.fqn.packageName
import com.github.albertocavalcante.gvy.common.text.simpleClassName
import com.github.albertocavalcante.gvy.semantics.SemanticType
import org.codehaus.groovy.ast.ASTNode
import org.codehaus.groovy.ast.ClassHelper
import org.codehaus.groovy.ast.ClassNode
import org.codehaus.groovy.ast.MethodNode
import org.codehaus.groovy.ast.ModuleNode
import org.codehaus.groovy.ast.expr.DeclarationExpression
import org.codehaus.groovy.ast.expr.VariableExpression
import org.codehaus.groovy.ast.stmt.BlockStatement
import org.codehaus.groovy.ast.stmt.ExpressionStatement
import java.lang.reflect.Modifier

/**
 * Extracts symbols from Groovy AST for IDE features like completion and go-to-definition.
 * This is the core component that enables real language server functionality.
 */
object SymbolExtractor {

    private const val MAX_TYPE_FORMAT_DEPTH = 10

    @Suppress("DEPRECATION")
    private fun ClassNode.isDynamicOrObject(): Boolean =
        ClassHelper.isDynamicTyped(this) || this == ClassHelper.OBJECT_TYPE || this == ClassHelper.DYNAMIC_TYPE

    // ... existing extractClassSymbols ...

    /**
     * Extract variable symbols from a method node (parameters and local variables).
     *
     * @param methodNode The method node to extract variables from
     * @param semantics Optional GroovySemantics instance for type inference
     * @param module Optional ModuleNode for multi-document safe type resolution
     */
    fun extractVariableSymbols(
        methodNode: Any,
        semantics: GroovySemantics? = null,
        module: ModuleNode? = null,
    ): List<VariableSymbol> {
        if (methodNode !is MethodNode) return emptyList()

        val variables = mutableListOf<VariableSymbol>()

        // 1. Add parameters
        methodNode.parameters?.forEach { param ->
            variables.add(
                VariableSymbol(
                    name = param.name,
                    type = param.type.displayNameWithArguments(),
                    kind = VariableKind.PARAMETER,
                    line = param.lineNumber - 1,
                ),
            )
        }

        // 2. Add local variables using shared DeclarationWalker
        val code = methodNode.code
        if (code is BlockStatement) {
            val context = if (semantics != null && module != null) {
                semantics.getContext(module)
            } else {
                null
            }

            if (context != null) {
                // Use DeclarationWalker for proper type inference (mapKeys not needed for VariableSymbol)
                val result = DeclarationWalker.walk(code, context, captureMapKeys = false)
                for (decl in result.variables) {
                    variables.add(
                        VariableSymbol(
                            name = decl.name,
                            // What was written reads as written; only `def` shows what was inferred.
                            type =
                            decl.declaredType?.displayNameWithArguments() ?: formatSemanticType(decl.inferredType),
                            kind = VariableKind.LOCAL_VARIABLE,
                            line = decl.line - 1,
                        ),
                    )
                }
            } else {
                // Fallback: basic extraction without semantics (no type inference)
                extractVariablesWithoutSemantics(code, variables)
            }
        }

        return variables
    }

    /**
     * Fallback variable extraction when no semantics context is available.
     * Uses basic AST type info without inference.
     */
    private fun extractVariablesWithoutSemantics(block: BlockStatement, out: MutableList<VariableSymbol>) {
        for (stmt in block.statements) {
            when (stmt) {
                is ExpressionStatement -> extractDeclarationFromExpression(stmt, out)
                is BlockStatement -> extractVariablesWithoutSemantics(stmt, out)
            }
        }
    }

    private fun extractDeclarationFromExpression(stmt: ExpressionStatement, out: MutableList<VariableSymbol>) {
        val expr = stmt.expression
        if (expr !is DeclarationExpression) return

        if (expr.isMultipleAssignmentDeclaration) {
            for (variable in expr.declaredVariables()) {
                val typeName = if (!variable.type.isDynamicOrObject()) {
                    variable.originType.displayNameWithArguments()
                } else {
                    "java.lang.Object"
                }
                val line = variable.lineNumber.takeIf { it > 0 } ?: stmt.lineNumber
                out.add(
                    VariableSymbol(
                        name = variable.name,
                        type = typeName,
                        kind = VariableKind.LOCAL_VARIABLE,
                        line = line - 1,
                    ),
                )
            }
            return
        }

        val variable = expr.leftExpression as? VariableExpression ?: return
        val declaredType = variable.type
        val typeName = if (!declaredType.isDynamicOrObject()) {
            variable.originType.displayNameWithArguments()
        } else {
            expr.rightExpression?.type?.name ?: "java.lang.Object"
        }
        out.add(
            VariableSymbol(
                name = variable.name,
                type = typeName,
                kind = VariableKind.LOCAL_VARIABLE,
                line = stmt.lineNumber - 1,
            ),
        )
    }

    private fun formatSemanticType(type: SemanticType, depth: Int = 0): String {
        if (depth > MAX_TYPE_FORMAT_DEPTH) return "..." // Prevent StackOverflow from potential circularity

        return when (type) {
            is SemanticType.Known -> {
                if (type.typeArgs.isEmpty()) {
                    type.fqn
                } else {
                    "${type.fqn}<${type.typeArgs.joinToString(", ") { formatSemanticType(it, depth + 1) }}>"
                }
            }

            is SemanticType.Primitive -> type.kind.name.lowercase()
            is SemanticType.Dynamic -> "def"
            is SemanticType.Array -> "${formatSemanticType(type.componentType, depth + 1)}[]"
            else -> type.toString()
        }
    }

    /**
     * Extract all class symbols from a compilation unit.
     */
    fun extractClassSymbols(ast: Any): List<ClassSymbol> {
        if (ast !is ModuleNode) return emptyList()

        return ast.classes.map { classNode ->
            ClassSymbol(
                name = classNode.nameWithoutPackage,
                packageName = classNode.packageName,
                astNode = classNode,
                line = classNode.lineNumber - 1, // Convert to 0-based
                column = classNode.columnNumber - 1,
            )
        }
    }

    /**
     * Extract method symbols from a class node.
     */
    fun extractMethodSymbols(classNode: Any): List<MethodSymbol> {
        if (classNode !is ClassNode) return emptyList()

        return classNode.methods.map { methodNode ->
            val parameters = methodNode.parameters.map { param ->
                ParameterInfo(
                    name = param.name,
                    type = param.displayType(),
                )
            }

            MethodSymbol(
                name = methodNode.name,
                returnType = methodNode.returnType.displayName(),
                parameters = parameters,
                line = methodNode.lineNumber - 1,
                column = methodNode.columnNumber - 1,
            )
        }
    }

    /**
     * Extract field symbols from a class node.
     */
    fun extractFieldSymbols(classNode: Any): List<FieldSymbol> {
        if (classNode !is ClassNode) return emptyList()

        return classNode.fields.map { fieldNode ->
            FieldSymbol(
                name = fieldNode.name,
                type = fieldNode.type.displayName(),
                isPrivate = Modifier.isPrivate(fieldNode.modifiers),
                isPublic = Modifier.isPublic(fieldNode.modifiers),
                isProtected = Modifier.isProtected(fieldNode.modifiers),
                isStatic = Modifier.isStatic(fieldNode.modifiers),
                isFinal = Modifier.isFinal(fieldNode.modifiers),
                line = fieldNode.lineNumber - 1,
                column = fieldNode.columnNumber - 1,
            )
        }
    }

    /**
     * Extract import symbols from a compilation unit.
     */
    fun extractImportSymbols(ast: Any): List<ImportSymbol> {
        if (ast !is ModuleNode) return emptyList()

        val imports = mutableListOf<ImportSymbol>()
        imports.addAll(processRegularImports(ast))
        imports.addAll(processStarImports(ast))
        imports.addAll(processStaticImports(ast))
        imports.addAll(processStaticStarImports(ast))

        return imports
    }

    private fun processRegularImports(ast: ModuleNode): List<ImportSymbol> = ast.imports.map { importNode ->
        val className = importNode.className

        ImportSymbol(
            packageName = packageName(className),
            className = className.simpleClassName(),
            isStarImport = false,
            isStatic = false,
            line = importNode.lineNumber - 1,
        )
    }

    private fun processStarImports(ast: ModuleNode): List<ImportSymbol> = ast.starImports.map { importNode ->
        ImportSymbol(
            packageName = importNode.packageName.trimEnd('.'),
            className = null,
            isStarImport = true,
            isStatic = false,
            line = importNode.lineNumber - 1,
        )
    }

    private fun processStaticImports(ast: ModuleNode): List<ImportSymbol> = ast.staticImports.map { (_, importNode) ->
        val className = importNode.className

        ImportSymbol(
            packageName = packageName(className),
            className = className.simpleClassName(),
            isStarImport = false,
            isStatic = true,
            line = importNode.lineNumber - 1,
        )
    }

    private fun processStaticStarImports(ast: ModuleNode): List<ImportSymbol> =
        ast.staticStarImports.map { (className, importNode) ->
            ImportSymbol(
                packageName = className.trimEnd('.'),
                className = null,
                isStarImport = true,
                isStatic = true,
                line = importNode.lineNumber - 1,
            )
        }

    private fun ASTNode.covers(line: Int, character: Int): Boolean {
        val row = line + 1
        val col = character + 1
        val startsBefore = lineNumber < row || (lineNumber == row && columnNumber <= col)
        val endsAfter = lastLineNumber > row || (lastLineNumber == row && lastColumnNumber > col)
        return startsBefore && endsAfter
    }

    /**
     * Extract all symbols relevant for code completion at a given cursor position.
     * [line] and [character] are zero-based Groovy parser coordinates (code-point columns).
     */
    fun extractCompletionSymbols(
        ast: ASTNode,
        line: Int,
        character: Int,
        semantics: GroovySemantics? = null,
    ): SymbolCompletionContext {
        if (ast !is ModuleNode) return SymbolCompletionContext.EMPTY

        val classes = extractClassSymbols(ast)
        val imports = extractImportSymbols(ast)

        // A single line may contain several classes or methods. Prefer the innermost declaration.
        val currentClass = classes.filter { (it.astNode as ClassNode).covers(line, character) }
            .maxWithOrNull(compareBy({ it.line }, { it.column }))
            ?: classes.firstOrNull { symbol ->
                (symbol.astNode as ClassNode).methods.any { it.isScriptBody && it.code === ast.statementBlock }
            }

        val methods = currentClass?.let { extractMethodSymbols(it.astNode) } ?: emptyList()
        val fields = currentClass?.let { extractFieldSymbols(it.astNode) } ?: emptyList()

        // Find current method and extract variables
        var variables: List<VariableSymbol> = emptyList()
        if (currentClass != null) {
            val classNode = currentClass.astNode as ClassNode
            var methodNode = classNode.methods.find { method ->
                method.covers(line, character)
            }

            // Fallback for scripts: use 'run' method if no specific method matches and 'run' has no line info
            if (methodNode == null) {
                methodNode = classNode.methods.find { it.name == "run" && it.lineNumber == -1 }
            }

            if (methodNode != null) {
                variables = extractVariableSymbols(methodNode, semantics, ast)
            }
        }

        return SymbolCompletionContext(
            classes = classes,
            methods = methods,
            fields = fields,
            variables = variables,
            imports = imports,
            currentClass = currentClass,
        )
    }
}

// Data classes for symbol information
data class ClassSymbol(
    val name: String,
    val packageName: String?,
    val astNode: Any,
    val line: Int,
    val column: Int,
)

data class MethodSymbol(
    val name: String,
    val returnType: String,
    val parameters: List<ParameterInfo>,
    val line: Int,
    val column: Int,
)

data class ParameterInfo(val name: String, val type: String)

data class FieldSymbol(
    val name: String,
    val type: String,
    val isPrivate: Boolean = false,
    val isPublic: Boolean = false,
    val isProtected: Boolean = false,
    val isStatic: Boolean = false,
    val isFinal: Boolean = false,
    val line: Int,
    val column: Int,
)

enum class VariableKind { PARAMETER, LOCAL_VARIABLE }

data class VariableSymbol(
    val name: String,
    val type: String,
    val kind: VariableKind,
    val line: Int,
)

data class ImportSymbol(
    val packageName: String,
    val className: String?,
    val isStarImport: Boolean = false,
    val isStatic: Boolean = false,
    val line: Int,
)

/**
 * Contains all symbols available for completion at a specific position.
 */
data class SymbolCompletionContext(
    val classes: List<ClassSymbol>,
    val methods: List<MethodSymbol>,
    val fields: List<FieldSymbol>,
    val imports: List<ImportSymbol>,
    val variables: List<VariableSymbol> = emptyList(),
    val currentClass: ClassSymbol?,
) {
    companion object {
        val EMPTY = SymbolCompletionContext(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null)
    }
}
