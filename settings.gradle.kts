rootProject.name = "zenwave-lsp"

// Sibling checkouts are included as composite builds. The directory defaults to ../<repository>;
// override it (for example to build against a git worktree) with a Gradle property or an
// environment variable. CI resolves the published Kotlin libraries with
// -PuseLocalDependencies=false.
//   -Pzenwave.local.dslKotlinDir=../dsl-kotlin-feature                         (ZENWAVE_LOCAL_DSL_KOTLIN_DIR)
//   -Pzenwave.local.jsonRefParserDir=../json-schema-ref-parser-kmp-feature   (ZENWAVE_LOCAL_JSON_REF_PARSER_DIR)
//   -Pzenwave.local.manifestDir=../zenwave-architecture-feature                  (ZENWAVE_LOCAL_MANIFEST_DIR)
// zenwave-architecture's own settings read ZENWAVE_LOCAL_DSL_KOTLIN_DIR / ZENWAVE_LOCAL_JSON_REF_PARSER_DIR
// too, so the environment variables keep an included zenwave-architecture on the same upstream checkouts.
fun localBuildDir(property: String, environmentVariable: String, default: String): File =
    file(
        providers.gradleProperty(property).orNull
            ?: providers.environmentVariable(environmentVariable).orNull
            ?: default,
    )

val useLocalDependencies = providers.gradleProperty("useLocalDependencies")
    .map { it.toBooleanStrict() }.getOrElse(true)
val localDslKotlin = localBuildDir("zenwave.local.dslKotlinDir", "ZENWAVE_LOCAL_DSL_KOTLIN_DIR", "../dsl-kotlin")
if (useLocalDependencies && localDslKotlin.exists()) {
    includeBuild(localDslKotlin) {
        dependencySubstitution {
            substitute(module("io.zenwave360.dsl:dsl-kotlin")).using(project(":dsl-kotlin"))
            substitute(module("io.zenwave360.dsl:dsl-views")).using(project(":dsl-views"))
            substitute(module("io.zenwave360.dsl:dsl-docs")).using(project(":dsl-docs"))
            substitute(module("io.zenwave360.dsl:dsl-eventmodeling")).using(project(":dsl-eventmodeling"))
        }
    }
}

val localJsonRefParser = localBuildDir("zenwave.local.jsonRefParserDir", "ZENWAVE_LOCAL_JSON_REF_PARSER_DIR", "../json-schema-ref-parser-kmp")
if (useLocalDependencies && localJsonRefParser.exists()) {
    includeBuild(localJsonRefParser) {
        dependencySubstitution {
            substitute(module("io.zenwave360.jsonrefparser:json-schema-ref-parser-kmp")).using(project(":"))
        }
    }
}

val localZenWaveManifest = localBuildDir("zenwave.local.manifestDir", "ZENWAVE_LOCAL_MANIFEST_DIR", "../zenwave-architecture")
if (useLocalDependencies && localZenWaveManifest.exists()) {
    includeBuild(localZenWaveManifest) {
        dependencySubstitution {
            substitute(module("io.zenwave360.architecture:architecture-manifest")).using(project(":architecture-manifest"))
            substitute(module("io.zenwave360.architecture:architecture-graph")).using(project(":architecture-graph"))
            substitute(module("io.zenwave360.architecture:workspace-runtime")).using(project(":workspace-runtime"))
        }
    }
}

include(
    "lsp-core",
    "lsp-jvm",
    "lsp-js"
)

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
