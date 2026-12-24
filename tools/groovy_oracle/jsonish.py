# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

"""Narrowing helpers for decoded JSON and TOML, whose value types are only known at runtime."""

from __future__ import annotations

import json
from typing import cast


class ShapeError(ValueError):
    """A decoded document does not have the expected shape."""


def table(value: object, where: str) -> dict[str, object]:
    """Return value as a string-keyed table, or fail naming where."""
    if not isinstance(value, dict) or not all(
        isinstance(key, str) for key in cast("dict[object, object]", value)
    ):
        raise ShapeError(f"{where}: must be a table")
    return cast("dict[str, object]", value)


def array(value: object, where: str) -> list[object]:
    """Return value as an array, or fail naming where."""
    if not isinstance(value, list):
        raise ShapeError(f"{where}: must be an array")
    return cast("list[object]", value)


def loads(text: str) -> object:
    """Decode JSON text; raises json.JSONDecodeError on bad input."""
    return cast("object", json.loads(text))
