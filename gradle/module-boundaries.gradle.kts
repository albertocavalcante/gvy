// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

// Check declared dependencies without resolving configurations or running the compiler (#2390).
data class ModuleEdge(
    @get:Input val from: String,
    @get:Input val configuration: String,
    @get:Input val to: String,
)

class ModuleGraph(edges: List<ModuleEdge>) {
    companion object {
        private val main = Regex("([a-zA-Z0-9]+Main)?(Api|Implementation|CompileOnly|CompileOnlyApi|RuntimeOnly)")

        fun isProduction(name: String) = main.matches(name.replaceFirstChar { it.uppercaseChar() })
    }

    private val outgoing = edges.groupBy { it.from }

    // Start at the outgoing edges so a return to the starting project proves a non-empty cycle.
    private fun path(from: String, targets: Set<String>): List<ModuleEdge>? {
        val queue = ArrayDeque<List<ModuleEdge>>()
        val visited = mutableSetOf(from)
        queue.add(emptyList())
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            for (edge in outgoing[path.lastOrNull()?.to ?: from].orEmpty()) {
                if (edge.to in targets) return path + edge
                if (visited.add(edge.to)) queue.add(path + edge)
            }
        }
        return null
    }

    fun verify() {
        fun forbid(from: String, targets: Set<String>, direction: String) {
            val violation = path(from, targets) ?: return
            val trace = violation.joinToString("", prefix = from) { " --${it.configuration}--> ${it.to}" }
            throw GradleException("Module boundary violation: $trace\n$direction")
        }

        forbid(
            ":semantics:core",
            setOf(":parser:native"),
            "Analysis owners: depend on :parser:api from :semantics:core. Keep native integration in :semantics-native.",
        )
        forbid(
            ":semantics-native",
            setOf(":parser:core"),
            "Analysis owners: keep :semantics-native off :parser:core. Use :parser:api and ClasspathTypeLookup.",
        )
        forbid(
            ":gls",
            setOf(":parser:core", ":viz:ast-model"),
            "Server owners: keep :gls off :parser:core and :viz:ast-model. Use :parser:api and :parser:native.",
        )
        val analysis = outgoing.keys.filter {
            it.startsWith(":parser:") || it.startsWith(":semantics:") || it == ":semantics-native"
        }
        for (project in analysis) {
            forbid(project, setOf(":gls"), "Server owners: :gls consumes analysis. Analysis cannot depend on :gls.")
        }
        forbid(
            ":source",
            setOf(
                "org.apache.groovy:groovy",
                "org.apache.groovy:groovy-all",
                "org.codehaus.groovy:groovy",
                "org.codehaus.groovy:groovy-all",
            ),
            "Source owners: compiler adapters consume :source. Keep Groovy compiler dependencies in the adapters.",
        )
        for (project in outgoing.keys) {
            forbid(project, setOf(project), "Build owners: remove the return path. Main dependencies must be acyclic.")
        }
    }
}

abstract class CheckModuleBoundaries : DefaultTask() {
    @get:Nested
    abstract val edges: ListProperty<ModuleEdge>

    @TaskAction
    fun verify() {
        val declarations = edges.get()
        check(declarations.any { it.to.startsWith(":") }) { "No main project edges captured. Check configuration selection." }
        declarations.forEach { logger.info("{} --{}--> {}", it.from, it.configuration, it.to) }
        ModuleGraph(declarations).verify()
    }
}

// Exercise the policy in lint even when the current graph contains no forbidden paths.
val testModuleBoundaries = tasks.register("testModuleBoundaries") {
    group = "verification"
    doLast {
        fun reject(expected: String, vararg edges: ModuleEdge) {
            val failure = runCatching { ModuleGraph(edges.toList()).verify() }.exceptionOrNull()
            check(failure is GradleException && expected in failure.message.orEmpty()) {
                "Expected a boundary error containing '$expected', got $failure"
            }
        }

        val core = ModuleEdge(":semantics:core", "implementation", ":parser:api")
        val adapter = ModuleEdge(":parser:api", "api", ":parser:native")
        ModuleGraph(listOf(core, ModuleEdge(":gls", "implementation", ":semantics:core"))).verify()
        reject(":semantics:core --implementation--> :parser:api --api--> :parser:native", core, adapter)
        reject(
            ":semantics-native --implementation--> :parser:core",
            ModuleEdge(":semantics-native", "implementation", ":parser:core"),
        )
        reject(
            ":gls --implementation--> :parser:core",
            ModuleEdge(":gls", "implementation", ":parser:core"),
        )
        reject(
            ":gls --implementation--> :viz:ast-model",
            ModuleEdge(":gls", "implementation", ":viz:ast-model"),
        )
        reject("acyclic", core, ModuleEdge(":parser:api", "api", ":semantics:core"))
        reject("Server owners", ModuleEdge(":parser:core", "jvmMainImplementation", ":gls"))
        reject("Source owners", ModuleEdge(":source", "compileOnly", "org.apache.groovy:groovy"))
        reject("acyclic", ModuleEdge(":common", "api", ":common"))
        check(ModuleGraph.isProduction("api"))
        check(ModuleGraph.isProduction("implementation"))
        check(ModuleGraph.isProduction("jvmMainImplementation"))
        check(ModuleGraph.isProduction("runtimeOnly"))
        check(!ModuleGraph.isProduction("testImplementation"))
        check(!ModuleGraph.isProduction("jvmTestApi"))
    }
}

val checkModuleBoundaries = tasks.register<CheckModuleBoundaries>("checkModuleBoundaries") {
    group = "verification"
    dependsOn(testModuleBoundaries)
    description = "Check main project dependency directions and declared Groovy compiler dependencies."
}

// Capture values during configuration. Do not retain a Project or Configuration in the task action.
gradle.projectsEvaluated {
    checkModuleBoundaries.configure {
        for (owner in rootProject.allprojects) {
            for (name in owner.configurations.names) {
                if (!ModuleGraph.isProduction(name)) continue
                for (dependency in owner.configurations.getByName(name).dependencies) {
                    val target = when (dependency) {
                        is ProjectDependency -> dependency.path
                        is ExternalModuleDependency -> "${dependency.group}:${dependency.name}"
                        else -> continue
                    }
                    edges.add(ModuleEdge(owner.path, name, target))
                }
            }
        }
    }
}
