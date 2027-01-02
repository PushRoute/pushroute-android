plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.google.services) apply false
}

allprojects {
    // A domain of ours, also registered as a namespace of Maven Central. The Kotlin package is still `pushroute`: apps import that one.
    group = "dev.pushroute"
    version = "0.7.1"
}

// What goes to https://maven.pushroute.dev is staged here first.
val stagingDir = layout.buildDirectory.dir("maven-staging")
val cleanStaging = tasks.register<Delete>("cleanStaging") { delete(stagingDir) }

// The armored private key itself, not a path to it. Without one nothing is signed and every other task still works.
fun secret(property: String, variable: String) =
    providers.gradleProperty(property).orElse(providers.environmentVariable(variable)).orNull?.takeIf { it.isNotBlank() }
val signingKey = secret("signingKey", "SIGNING_KEY")
val signingPassword = secret("signingPassword", "SIGNING_PASSWORD")

subprojects {
    plugins.withId("maven-publish") {
        apply(plugin = "signing")

        // A pointer to where the documentation is: the KDoc is in the sources. Maven Central would ask for the file.
        val javadocJar = tasks.register<Jar>("docsJar") {
            archiveClassifier = "javadoc"
            from(resources.text.fromString("The documentation: https://github.com/PushRoute/pushroute-android\nThe KDoc is in the sources jar.\n")) {
                rename { "README.md" }
            }
        }

        // The list of parts (CycloneDX, https://cyclonedx.org): what an app takes with this module, from the resolution
        // that Gradle makes, so it cannot differ from the .pom and the .module. No plugin and no time in it: the same
        // build gives the same file. It goes out with the module, signed and with its checksums, as <artifact>-<version>-cyclonedx.json.
        val classpath = if (plugins.hasPlugin("com.android.library")) "releaseRuntimeClasspath" else "runtimeClasspath"
        val sbomFile = layout.buildDirectory.file("sbom/cyclonedx.json")
        val sbom = tasks.register("sbom") {
            val resolved = configurations.named(classpath).flatMap { it.incoming.resolutionResult.rootComponent }
            val artifact = "pushroute-${project.name}"
            val packaging = if (plugins.hasPlugin("com.android.library")) "aar" else "jar"
            val own = "${project.group}"
            val release = project.version.toString()
            inputs.property("coordinates", "$own:$artifact:$release:$packaging")
            inputs.property("graph", resolved.map { root -> sbomGraph(root, own).toString() })
            outputs.file(sbomFile)
            doLast {
                val graph = sbomGraph(resolved.get(), own)
                val self = sbomPurl(own, artifact, release) + "?type=$packaging"
                fun component(purl: String): String {
                    val (group, name, at) = Regex("pkg:maven/([^/]+)/([^@]+)@([^?]+)").find(purl)!!.destructured
                    return """{"type":"library","bom-ref":"$purl","group":"$group","name":"$name","version":"$at","purl":"$purl"}"""
                }
                val parts = graph.keys.filter { it != SBOM_ROOT }.sorted()
                val edges = graph.toSortedMap().map { (from, to) ->
                    """{"ref":"${if (from == SBOM_ROOT) self else from}","dependsOn":[${to.sorted().joinToString(",") { "\"$it\"" }}]}"""
                }
                val serial = java.util.UUID.nameUUIDFromBytes("$own:$artifact:$release".toByteArray())
                val text = """{"bomFormat":"CycloneDX","specVersion":"1.6","serialNumber":"urn:uuid:$serial","version":1,""" +
                    """"metadata":{"component":{"type":"library","bom-ref":"$self","group":"$own","name":"$artifact","version":"$release","purl":"$self",""" +
                    """"licenses":[{"license":{"id":"Apache-2.0"}}]}},""" +
                    """"components":[${parts.joinToString(",") { component(it) }}],"dependencies":[${edges.joinToString(",")}]}""" + "\n"
                sbomFile.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
            }
        }

        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "Staging"
                    url = uri(stagingDir)
                }
            }
            publications.withType<MavenPublication>().configureEach {
                artifact(javadocJar)
                artifact(sbomFile) {
                    classifier = "cyclonedx"
                    extension = "json"
                    builtBy(sbom)
                }
                pom {
                    name = provider { artifactId }
                    description = provider { project.description }
                    url = "https://pushroute.dev"
                    licenses {
                        license {
                            name = "Apache-2.0"
                            url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                        }
                    }
                    developers {
                        developer {
                            name = "Pushroute"
                            email = "support@pushroute.dev"
                            url = "https://pushroute.dev"
                        }
                    }
                    scm {
                        url = "https://github.com/PushRoute/pushroute-android"
                        connection = "scm:git:https://github.com/PushRoute/pushroute-android.git"
                        developerConnection = "scm:git:ssh://git@github.com/PushRoute/pushroute-android.git"
                    }
                }
            }
        }

        if (signingKey != null) extensions.configure<SigningExtension> {
            useInMemoryPgpKeys(signingKey, signingPassword.orEmpty())
            sign(extensions.getByType<PublishingExtension>().publications)
        }

        tasks.withType<PublishToMavenRepository>().configureEach { dependsOn(cleanStaging) }
    }
}

// What a release publishes: `core` and `fcm`, signed. Not `calls`: the platform does not offer them yet. It publishes nothing.
tasks.register<Zip>("mavenBundle") {
    val signed = signingKey != null
    doFirst { check(signed) { "A release is signed: set SIGNING_KEY and SIGNING_PASSWORD" } }
    dependsOn(":core:publishAllPublicationsToStagingRepository", ":fcm:publishAllPublicationsToStagingRepository")
    from(stagingDir)
    // The list of versions is made when it is published; checksums of signatures are of no use.
    exclude("**/maven-metadata.xml*", "**/*.asc.*")
    destinationDirectory = layout.buildDirectory
    archiveFileName = "maven-bundle.zip"
}

// ---- The list of parts: the graph of a resolution, as purls ----

val SBOM_ROOT = "<root>"

fun sbomPurl(group: String, name: String, version: String) = "pkg:maven/$group/$name@$version"

/** Each component that an app takes with the module, and what each one takes: a module of this build by the name it is published with. */
fun sbomGraph(root: org.gradle.api.artifacts.result.ResolvedComponentResult, own: String): Map<String, Set<String>> {
    fun purl(component: org.gradle.api.artifacts.result.ResolvedComponentResult): String {
        val module = component.moduleVersion!!
        val project = component.id is org.gradle.api.artifacts.component.ProjectComponentIdentifier
        return if (project) sbomPurl(own, "pushroute-${module.name}", module.version) else sbomPurl(module.group, module.name, module.version)
    }
    val graph = sortedMapOf<String, Set<String>>()
    val seen = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
    fun walk(component: org.gradle.api.artifacts.result.ResolvedComponentResult, key: String) {
        if (!seen.add(component.id)) return
        val next = component.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>().map { it.selected }.distinctBy { it.id }
        graph[key] = next.map(::purl).toSortedSet()
        for (child in next) walk(child, purl(child))
    }
    walk(root, SBOM_ROOT)
    return graph
}
