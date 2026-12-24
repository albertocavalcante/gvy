// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

def twice = { it * 2 }
def add = { int a, int b -> a + b }
assert add(twice(1), 3) == 5
