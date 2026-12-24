// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

def x = 1
def r = switch (x) {
    case 1 -> 'one'
    default -> 'other'
}
