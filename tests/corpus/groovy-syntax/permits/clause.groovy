// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

sealed interface Shape permits Circle, Square {}
final class Circle implements Shape {}
final class Square implements Shape {}
