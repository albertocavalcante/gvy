// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.gls.providers.ast

import com.github.albertocavalcante.groovyparser.ast.NativeAstNode
import com.github.albertocavalcante.groovyparser.ast.NativeAstRange
import com.github.albertocavalcante.groovyparser.ast.NativeAstSymbolInfo
import com.github.albertocavalcante.groovyparser.ast.NativeAstTypeInfo
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Wire DTO for serialized AST nodes returned by `groovy/ast`.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
@JsonClassDiscriminator("dtoKind")
sealed interface AstNodeDto {
    val id: String
    val type: String
    val range: RangeDto?
    val children: List<AstNodeDto>
    val properties: Map<String, String>
}

@Serializable
data class RangeDto(
    val startLine: Int,
    val startColumn: Int,
    val endLine: Int,
    val endColumn: Int,
)

@Serializable
data class SymbolInfoDto(val kind: String, val scope: String, val visibility: String)

@Serializable
data class TypeInfoDto(val resolvedType: String, val isInferred: Boolean, val typeParameters: List<String>)

@Serializable
@SerialName("native")
data class NativeAstNodeDto(
    override val id: String,
    override val type: String,
    override val range: RangeDto?,
    override val children: List<AstNodeDto>,
    override val properties: Map<String, String>,
    val symbolInfo: SymbolInfoDto? = null,
    val typeInfo: TypeInfoDto? = null,
) : AstNodeDto

fun NativeAstNode.toDto(): NativeAstNodeDto = NativeAstNodeDto(
    id = id,
    type = type,
    range = range?.toDto(),
    children = children.map { it.toDto() },
    properties = properties,
    symbolInfo = symbolInfo?.toDto(),
    typeInfo = typeInfo?.toDto(),
)

private fun NativeAstRange.toDto(): RangeDto = RangeDto(
    startLine = startLine,
    startColumn = startColumn,
    endLine = endLine,
    endColumn = endColumn,
)

private fun NativeAstSymbolInfo.toDto(): SymbolInfoDto = SymbolInfoDto(
    kind = kind,
    scope = scope,
    visibility = visibility,
)

private fun NativeAstTypeInfo.toDto(): TypeInfoDto = TypeInfoDto(
    resolvedType = resolvedType,
    isInferred = isInferred,
    typeParameters = typeParameters,
)
