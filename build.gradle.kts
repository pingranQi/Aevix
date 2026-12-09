import com.android.build.api.dsl.ApplicationDefaultConfig
import com.android.build.api.dsl.CommonExtension
import com.android.build.gradle.api.AndroidBasePlugin
import com.ncorti.ktfmt.gradle.tasks.KtfmtFormatTask
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.agp.lib) apply false
    alias(libs.plugins.agp.app) apply false
    // Declaring the Kotlin plugin here pins the version on the buildscript classpath for
    // every module. AGP 9 otherwise supplies its own, older Kotlin, and a module that
    // asks for a specific version fails with "already on the classpath with an unknown
    // version". The Compose stack in :manager needs the newer compiler.
    alias(libs.plugins.kotlin) apply false
    alias(libs.plugins.ktfmt)
}

/** A ValueSource that executes 'git rev-list --count' to get the total commit count. */
abstract class GitCommitCountValueSource : ValueSource<String, ValueSourceParameters.None> {
    @get:Inject abstract val execOperations: ExecOperations

    override fun obtain(): String {
        val output = ByteArrayOutputStream()
        val result = execOperations.exec {
            commandLine("git", "rev-list", "--count", "refs/remotes/origin/master")
            standardOutput = output
            isIgnoreExitValue = true
        }
        // Return the count if successful, otherwise a default of "1".
        return if (result.exitValue == 0 && output.toString().isNotBlank()) {
            output.toString().trim()
        } else {
            "1"
        }
    }
}

/** A ValueSource that executes 'git tag' to get the latest version tag. */
abstract class GitLatestTagValueSource : ValueSource<String, ValueSourceParameters.None> {
    @get:Inject abstract val execOperations: ExecOperations

    override fun obtain(): String {
        val output = ByteArrayOutputStream()
        val result = execOperations.exec {
            // Only release tags. A canary is tagged `canary-<build>`, so including those here made
            // the version name read "canary-3125", which put a second hyphen in the archive name
            // and made the workflow's own parse of it read that tag number back as the build
            // number. Every canary then reused the same number and replaced the same release.
            commandLine("git", "tag", "--list", "v[0-9]*", "--sort=-v:refname")
            standardOutput = output
            isIgnoreExitValue = true
        }
        // If successful, parse the first line. Provide a default if no tags are found.
        return if (result.exitValue == 0 && output.toString().isNotBlank()) {
            output.toString().lineSequence().first().removePrefix("v")
        } else {
            "1.1-rc1"
        }
    }
}

/**
 * Which build this is, in one string: what commit it came from and where it was built.
 *
 * The version code is the commit count on origin/master, so every branch build carries master's
 * number: a build flashed from a feature branch and one flashed from master both report "v2.0
 * (3052)" and cannot be told apart on the device. That is not hypothetical — it cost a real
 * investigation to establish which of the two was installed.
 *
 * **The commit always comes first, and what follows always says where.** Both readers of this
 * string want the commit and nothing else — the manager compares it against the SHA a release was
 * cut from to answer "am I running this build", and the status page sets it in a type the rest is
 * not given — and for both it is now simply the head of the string. No rule has to work out which
 * part is which, so none can get it wrong when a repository or a machine turns out to have a hyphen
 * in its name.
 *
 * The separator says which kind of "where" follows, because they mean opposite things about whether
 * the commit describes the binary:
 *
 * *On GitHub Actions*, `93d66473-JingMatrix-Aevix` — the commit, then the repository the code came
 * from. Forks build the same code from the same commits, so the hash alone identifies a *revision*
 * and not a *build*, and a fork's artifact was indistinguishable from ours.
 *
 * Both halves are the *head* ones, and neither is read from the environment GitHub sets by default,
 * because on a pull request both defaults name something other than the code that was built:
 *
 * `GITHUB_REPOSITORY` is the repository that *ran* the workflow. A pull request from a fork is
 * built here, so it would stamp `JingMatrix/Vector` onto a branch that has never been near it —
 * which is exactly the artifact the name most needs to distinguish.
 *
 * `HEAD` is worse. For a pull request the runner checks out an ephemeral merge of the branch into
 * the base, so `git rev-parse HEAD` names a commit that exists in no repository, cannot be looked
 * up by anyone who reads it off a device, and is gone once the run is. The commit that was pushed
 * is the one that identifies the build.
 *
 * So the workflow passes both in: `AEVIX_BUILD_REPOSITORY` and `AEVIX_BUILD_COMMIT`, each taken
 * from `github.event.pull_request.head.*` when there is a pull request and from the ordinary
 * default when there is not — outside a pull request the two agree anyway. Absent either, this
 * falls back to what the environment says and to `HEAD`, which covers a workflow too old to set
 * them.
 *
 * *Locally*, the bare `93d66473`, or `93d66473+thinkpad` when the tree has uncommitted changes.
 * That build corresponds to no commit at all, so naming the commit alone would name something the
 * binary does not match — and whoever is looking at it is far better served by the machine it was
 * built on than by the word "dirty", since a device that has a hand-built framework on it usually
 * has exactly one candidate author.
 *
 * `+` rather than `-` for that one, in semver's sense of build metadata: after a `-` is a
 * repository that holds this exact commit, and after a `+` is a change that is in no repository at
 * all. That is the one distinction a reader of the stamp cannot afford to lose — a modified build
 * matches no release, and read as a CI build it would claim to be the release it was merely started
 * from. Neither character can occur inside a host name or an `owner/repo`, so the two shapes stay
 * apart.
 *
 * The dirty check is deliberately not applied on CI. The workflow's own "Write key" step appends
 * the signing credentials to the tracked `gradle.properties` before Gradle starts, so every master
 * and tag build reports a modified tree — every published canary has said `-dirty` for that reason
 * and no other, which sent at least one user looking for a fault that was not there (#815).
 *
 * The result goes in module.prop's human-readable version and in BuildConfig.VERSION_HASH, which
 * the manager shows on the status page. BuildConfig.VERSION_NAME is deliberately left clean.
 */
abstract class GitCommitHashValueSource : ValueSource<String, GitCommitHashValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        /**
         * `owner/repo` when GitHub Actions is building this, empty otherwise.
         *
         * Threaded in as parameters rather than read with `System.getenv` inside [obtain], which
         * the configuration cache does not see and therefore does not invalidate on.
         */
        val buildRepository: Property<String>

        /** The full SHA that was pushed, when CI knows one and it is not what is checked out. */
        val buildCommit: Property<String>
    }

    @get:Inject abstract val execOperations: ExecOperations

    /**
     * Runs [command] and returns its trimmed output, or null if it failed or said nothing.
     *
     * `exec` *throws* when the executable cannot be started at all, which `isIgnoreExitValue` does
     * not cover — `hostname` is not on every machine — so the whole call is wrapped rather than
     * just its exit code inspected.
     */
    private fun capture(vararg command: String): String? =
        runCatching {
                val output = ByteArrayOutputStream()
                val result = execOperations.exec {
                    commandLine(command.toList())
                    standardOutput = output
                    errorOutput = ByteArrayOutputStream()
                    isIgnoreExitValue = true
                }
                if (result.exitValue != 0) null else output.toString().trim().ifBlank { null }
            }
            .getOrNull()

    /**
     * The machine's name, reduced to what is safe in a version string.
     *
     * A host name can carry anything the owner typed into it, and this value is interpolated into
     * module.prop and a generated Kotlin string literal. Unknown hosts fall back to "local", which
     * still reads correctly: not a CI build, and not a clean tree.
     */
    private fun hostname(): String {
        val raw = capture("hostname") ?: System.getenv("HOSTNAME") ?: return "local"
        // The short name only. A fully qualified host name is mostly domain, and the domain is the
        // part that is identical across every machine that would ever build this.
        val short = raw.substringBefore('.')
        val safe = short.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        return safe.ifBlank { "local" }
    }

    override fun obtain(): String {
        // Abbreviated by git rather than by hand, so a CI build and a local build of the same
        // commit
        // read identically however long this repository's abbreviation happens to be.
        val head = capture("git", "rev-parse", "--short", "HEAD") ?: return "unknown"

        val repository = parameters.buildRepository.getOrElse("")
        if (repository.isBlank()) {
            val dirty = capture("git", "status", "--porcelain", "--untracked-files=all") != null
            return if (dirty) "$head+${hostname()}" else head
        }

        // The pushed commit is an ancestor of the merge that was checked out, so it is in the
        // repository and git will abbreviate it. The truncation is only reached if it somehow is
        // not, and a slightly odd length beats reporting the merge commit or nothing at all.
        val pushed = parameters.buildCommit.getOrElse("").takeIf { it.isNotBlank() }
        val short =
            pushed?.let { capture("git", "rev-parse", "--short", it) ?: it.take(head.length) }
                ?: head
        return short + "-" + repository.replace('/', '-')
    }
}

// Plain vals plus an explicit `extra.set`, rather than the `by extra(...)` delegate: Gradle 9.6
// deprecated that syntax and drops it in Gradle 10, and every one of these declarations printed a
// deprecation warning of its own. The subprojects read them out of `rootProject.extra` by name, so
// the string here and the property name have to stay in step by hand now.
//
// This defers the execution of the git commands and allows Gradle to cache the results.
// Version codes restart at 1000 with the rename to Aevix and climb by one per commit from
// there, so a canary still gets a number of its own. 3140 is the commit count on master at the
// commit that switched the scheme: that commit reads as 1000, and the one after it as 1001.
//
// `prepareArtifact` in .github/workflows/core.yml repeats this arithmetic for the canary tag.
// Git is not available to the workflow's own reporting any other way, and the archive name has
// hyphens of its own now that the version name carries one, so the two have to agree by hand.
val versionCodeBase = 1000
val versionCodeBaseCommitCount = 3140
val versionCodeProvider =
    providers.of(GitCommitCountValueSource::class.java) {}.map { count ->
        (versionCodeBase + (count.toInt() - versionCodeBaseCommitCount).coerceAtLeast(0)).toString()
    }
val versionHashProvider =
    providers.of(GitCommitHashValueSource::class.java) {
        // Set on every GitHub Actions runner and on nothing else, so the presence of either is
        // the test for "this is a CI build". The workflow's own variables win because they name
        // the branch that was pushed; GitHub's defaults name the run that built it.
        parameters.buildRepository.set(
            providers
                .environmentVariable("AEVIX_BUILD_REPOSITORY")
                .orElse(providers.environmentVariable("GITHUB_REPOSITORY"))
                .orElse("")
        )
        parameters.buildCommit.set(providers.environmentVariable("AEVIX_BUILD_COMMIT").orElse(""))
    }
val versionNameProvider = providers.of(GitLatestTagValueSource::class.java) {}

val injectedPackageName = "com.android.shell"
val injectedPackageUid = 2000
val defaultManagerPackageName = "org.aevix.manager"

val androidTargetSdkVersion = 37
val androidMinSdkVersion = 27
val androidBuildToolsVersion = "37.0.0"
val androidCompileSdkVersion = 37
val androidCompileNdkVersion = "30.0.16248370"
val androidSourceCompatibility = JavaVersion.VERSION_21
val androidTargetCompatibility = JavaVersion.VERSION_21

extra.set("versionCodeProvider", versionCodeProvider)

extra.set("versionHashProvider", versionHashProvider)

extra.set("versionNameProvider", versionNameProvider)

extra.set("injectedPackageName", injectedPackageName)

extra.set("injectedPackageUid", injectedPackageUid)

extra.set("defaultManagerPackageName", defaultManagerPackageName)

extra.set("androidTargetSdkVersion", androidTargetSdkVersion)

extra.set("androidMinSdkVersion", androidMinSdkVersion)

extra.set("androidBuildToolsVersion", androidBuildToolsVersion)

extra.set("androidCompileSdkVersion", androidCompileSdkVersion)

extra.set("androidCompileNdkVersion", androidCompileNdkVersion)

extra.set("androidSourceCompatibility", androidSourceCompatibility)

extra.set("androidTargetCompatibility", androidTargetCompatibility)

subprojects {
    plugins.withType(AndroidBasePlugin::class.java) {
        extensions.configure(CommonExtension::class.java) {
            compileSdk = androidCompileSdkVersion
            // Compose 1.13.1 declares minCompileSdk 37.1. Keep API 37 and
            // select its minor SDK platform explicitly (AGP 9.5+).
            compileSdkMinor = 1
            ndkVersion = androidCompileNdkVersion
            buildToolsVersion = androidBuildToolsVersion

            buildFeatures.buildConfig = true
            externalNativeBuild.cmake {
                version = "3.31.12"
                buildStagingDirectory = layout.buildDirectory.get().asFile
            }

            // CMake 3.28 and later scan for C++ modules by default from C++20 on, and for the
            // standard library that scan runs clang-scan-deps against the *host's* libstdc++
            // sources -- /usr/include/c++/15/bits/std.cc on the runner -- while the compiler is
            // pointed at the NDK sysroot, which has no such file. Nothing in this tree imports a
            // module, so the scan finds nothing and only ever costs a failure.
            //
            // Set as a cache variable rather than a plain `set()` in each CMakeLists: the
            // subdirectory that broke was `external/lsplant/lsplant/src/main/jni`, which is three
            // `add_subdirectory` calls below `external/`, and a plain variable only reaches as far
            // as the directory tree it was set in. `-D` is global.
            // Pass this as a Gradle CMake argument as well as setting it in the CMake roots:
            // nested projects such as LSPlant call project() and can re-seed the cache option.
            defaultConfig.externalNativeBuild.cmake {
                arguments.add("-DCMAKE_CXX_SCAN_FOR_MODULES=OFF")
                arguments.add("-DCMAKE_CXX_MODULE_STD=OFF")
                // AGP otherwise selects the NDK-bundled Ninja 1.10.2, which cannot generate
                // LSPlant C++ module dependencies. CI pins Ninja 1.13.2 explicitly.
                System.getenv("NINJA_EXECUTABLE")?.let {
                    arguments.add("-DCMAKE_MAKE_PROGRAM=$it")
                }
            }

            defaultConfig.apply {
                minSdk = androidMinSdkVersion
                // 64-bit ARM only. ARMv7 devices are a shrinking minority and every one of them
                // cost a second copy of libzygisk, liboat_hook and libdaemon in the module zip,
                // plus a second dex2oat wrapper to keep correct. See customize.sh for the abort
                // that now greets a 32-bit install instead of a half-populated module directory.
                ndk { abiFilters.addAll(listOf("arm64-v8a")) }

                if (this is ApplicationDefaultConfig) {
                    targetSdk = androidTargetSdkVersion

                    versionCode = versionCodeProvider.get().toInt()
                    versionName = versionNameProvider.get()
                }

                val flags =
                    listOf(
                        "-DVERSION_CODE=${versionCodeProvider.get()}",
                        "-DVERSION_NAME='\"${versionNameProvider.get()}\"'",
                    )

                val args =
                    listOf(
                        "-DCMAKE_EXPORT_COMPILE_COMMANDS=ON",
                        "-DAEVIX_ROOT=${rootDir.absolutePath}",
                        // Enforce 16 KB page size alignment for Android 15+ compatibility
                        "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384",
                        "-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384",
                    )

                externalNativeBuild {
                    cmake {
                        cFlags.addAll(flags)
                        cppFlags.addAll(flags)
                        arguments.addAll(args)
                    }
                }
            }

            buildTypes.getByName("release").apply {
                externalNativeBuild {
                    cmake {
                        arguments.add(
                            "-DDEBUG_SYMBOLS_PATH=${
                                layout.buildDirectory.dir("symbols").get().asFile.absolutePath
                            }"
                        )
                    }
                }
            }

            lint.apply {
                abortOnError = true
                checkReleaseBuilds = false
            }

            compileOptions.apply {
                sourceCompatibility = androidSourceCompatibility
                targetCompatibility = androidTargetCompatibility
            }
        }
    }
    plugins.withType(JavaPlugin::class.java) {
        extensions.configure(JavaPluginExtension::class.java) {
            sourceCompatibility = androidSourceCompatibility
            targetCompatibility = androidTargetCompatibility
        }
    }

    // Java that is not ours to modernise, and that javac otherwise comments on twice per build --
    // once per build type, in both the debug and the release halves of `zipAll`.
    //
    // `:external:apache` and `:external:axml` compile vendored upstream sources (commons-lang and
    // ManifestEditor); `:services:*` compile the libxposed submodule and the AIDL stubs AGP
    // generates, neither of which we write. `:legacy` is the de.robv API surface itself: XResources
    // exists precisely to override `getColor`, `getDrawable` and the rest of the deprecated
    // Resources methods, so every one of those overrides is deliberate and none can be dropped
    // while the legacy API is supported.
    //
    // `-nowarn` alone is not enough. The "Note: Some input files use or override a deprecated API"
    // line is a *mandatory* warning summary, emitted precisely because the lint is off, and only
    // `-XDsuppressNotes` silences it.
    val vendoredJava =
        setOf(
            ":external:apache",
            ":external:axml",
            ":legacy",
            ":services:daemon-service",
            ":services:manager-service",
        )
    if (path in vendoredJava) {
        tasks.withType(JavaCompile::class.java).configureEach {
            options.compilerArgs.addAll(listOf("-nowarn", "-XDsuppressNotes"))
        }
    }
}

tasks.register<KtfmtFormatTask>("format") {
    source = project.fileTree(rootDir)
    include(
        "*.gradle.kts",
        "*/build.gradle.kts",
        "hiddenapi/*/build.gradle.kts",
        "services/*-service/build.gradle.kts",
    )
    // The daemon subproject is stuck on ktfmt's default (Meta) style instead of the
    // kotlinLangStyle() applied everywhere else — the wrong style was set for it, but a
    // bulk reformat would wreck git blame across the module, so it is kept as-is. Exclude
    // its build script here so this task's kotlinLangStyle sweep does not fight
    // :daemon:ktfmtFormat, which formats the daemon (scripts included) in Meta style.
    exclude("daemon/**")
    dependsOn(":daemon:ktfmtFormat")
    dependsOn(":manager:ktfmtFormat")
    dependsOn(":xposed:ktfmtFormat")
    dependsOn(":zygisk:ktfmtFormat")
}

ktfmt { kotlinLangStyle() }
