// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

package com.github.albertocavalcante.gvy.semantics.db

/** The result of attributing a call: the method's symbol id, or why the call stays unresolved. */
sealed interface CallOutcome {
    data class Resolved(val symbolId: String) : CallOutcome

    data class Unresolved(val reason: Reason) : CallOutcome

    enum class Reason {
        /** An implicit-this call inside a closure, which its delegate may receive. */
        CLOSURE_DELEGATE,

        /** A java.lang.Class method called on a class reference. */
        CLASS_OBJECT_METHOD,

        /** The receiver has no known static type. */
        UNTYPED_RECEIVER,

        /** A spread argument makes the arity unknown. */
        SPREAD_ARGUMENT,

        /** A class in the hierarchy is not known, or dispatches dynamically. */
        UNKNOWN_HIERARCHY,

        /** A GDK method of that name may be the target. */
        GDK_METHOD,

        /** No method or constructor of that name and arity. */
        NO_CANDIDATE,

        /** More than one method or constructor that can take the arguments. */
        AMBIGUOUS,

        /** A constructor call of a class that is not a source class of this unit (a classpath class). */
        NOT_SOURCE_CLASS,

        /** A constructor call of an enum or a non-static inner class, whose constructors take hidden parameters. */
        HIDDEN_PARAMETERS,

        /** One argument that may be a Map, and a constructor that takes none: Groovy may use it for properties. */
        MAP_ARGUMENT,

        /** `new T() { ... }` creates a class of its own. */
        ANONYMOUS_CLASS,

        /** `this(...)` or `super(...)` in a constructor. */
        SPECIAL_CONSTRUCTOR_CALL,

        /** The class has a constructor its source does not declare, which may take the call. */
        GENERATED_CONSTRUCTOR,

        /** `new T(name: value)` may use the map constructor instead of a declared one. */
        NAMED_ARGUMENTS,
    }
}
