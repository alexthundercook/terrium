import java.net.URI
import java.security.MessageDigest

plugins {
    id("net.fabricmc.fabric-loom") version "1.19.3"
}

group = "dev.terrium"
version = "0.1.0+mc26.3"

base {
    archivesName = "terrium"
}

// Every dependency at the version gradle.lockfile locks, and each artefact checked against
// gradle/verification-metadata.xml. Loom builds the Minecraft jar locally.
dependencyLocking {
    lockAllConfigurations()
    lockMode = LockMode.STRICT
    ignoredDependencies.add("net.minecraft:*")
}

dependencies {
    minecraft("com.mojang:minecraft:26.3")
    implementation("net.fabricmc:fabric-loader:0.20.1")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

// Reproducible archives: the same source gives the same jar, byte for byte.
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.processResources {
    val modVersion = project.version.toString()
    inputs.property("version", modVersion)
    filesMatching("fabric.mod.json") {
        filter { line -> line.replace("\${version}", modVersion) }
    }
}

loom {
    val wideners = file("src/main/resources")
        .listFiles { f -> f.name.endsWith(".accesswidener") }
        .orEmpty()
        .sortedBy { it.name }
    if (wideners.size > 1) {
        throw GradleException("expected at most one src/main/resources/*.accesswidener")
    }
    wideners.firstOrNull()?.let { accessWidenerPath = it }
}

// Natives: each one in native/ compiled from its release source with the one pinned C cross
// compiler, zig, for every pinned target; an output is kept only when it hashes to its pin. The
// recipes below are the release jar's own. The directory `buildNatives` stages goes into the jar
// as `terrium/natives/`: `<name>/<triple>/<library>` per target, each native's licence at
// `<name>/<file name>`, and `SHA256SUMS` listing each library with its pin.
// `-Pzig=<path>` names the zig to run; without it the pinned zig is downloaded into the Gradle
// user home and checked, on an x86_64 Linux host only. `-Pterrium.withoutNatives` builds a jar
// with no native library, which runs on the mod's pure-Java deflate.
data class NativeTarget(val triple: String, val output: String, val sha256: String)

data class NativeRecipe(
    val name: String,
    val notice: String,
    val flags: List<String>,
    val sources: List<String>,
    val targets: List<NativeTarget>,
)

val nativeRecipes = listOf(
    NativeRecipe(
        name = "libdeflate",
        notice = "COPYING",
        flags = listOf("-shared", "-std=c99", "-O2", "-DNDEBUG", "-DLIBDEFLATE_DLL", "-fvisibility=hidden", "-g0", "-s"),
        sources = listOf("lib/adler32.c", "lib/crc32.c", "lib/deflate_compress.c", "lib/deflate_decompress.c", "lib/gzip_compress.c", "lib/gzip_decompress.c", "lib/utils.c", "lib/zlib_compress.c", "lib/zlib_decompress.c", "lib/x86/cpu_features.c", "lib/arm/cpu_features.c"),
        targets = listOf(
            NativeTarget("x86_64-linux-gnu.2.17", "libdeflate.so", "721cd7cdde71d364fffbc0f11af00cd345a94ce61dd414784951c28cc0c5057f"),
            NativeTarget("aarch64-linux-gnu.2.17", "libdeflate.so", "929656f4bed130d4629c19cf464ce3decd8453066130349d919592ee0bb6481a"),
            NativeTarget("x86_64-windows-gnu", "libdeflate.dll", "ccb33ec316afa2c32143696b82be00caf5575cd4812eef1a709e48cedb15285f"),
            NativeTarget("aarch64-windows-gnu", "libdeflate.dll", "fa2bb7e655199501639ebe6e5d3749fa67bad1ba57998801a8e0fba55a2e96dc"),
            NativeTarget("x86_64-macos.11.0", "libdeflate.dylib", "9147abf37afd50684b866b6037933e4ab81b2c4ada08b74890c33b3772c7f0f7"),
            NativeTarget("aarch64-macos.11.0", "libdeflate.dylib", "a894c89afbde5b0c151afa54dea92483065e02e3784f4ad679bb51f064bb2fff"),
        ),
    ),
)

abstract class BuildNatives : DefaultTask() {
    @get:Internal abstract val recipes: ListProperty<NativeRecipe>
    @get:Input val recipe: String get() = recipes.get().toString()
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: DirectoryProperty
    @get:Input @get:Optional abstract val zig: Property<String>
    @get:Input abstract val zigVersion: Property<String>
    @get:Input abstract val zigUrl: Property<String>
    @get:Input abstract val zigSha256: Property<String>
    @get:Input abstract val zigTree: Property<String>
    @get:Internal abstract val zigCache: DirectoryProperty
    @get:OutputDirectory abstract val staged: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations
    @get:Inject abstract val fs: FileSystemOperations

    @TaskAction
    fun build() {
        val compiler = zig.orNull ?: pinnedZig()
        val out = staged.get().asFile
        fs.delete { delete(out) }
        out.mkdirs()
        val sums = StringBuilder()
        for (recipe in recipes.get()) {
            val source = sources.get().dir(recipe.name).asFile
            source.resolve(recipe.notice).copyTo(out.resolve("${recipe.name}/${File(recipe.notice).name}"))
            for (target in recipe.targets) {
                // A fresh directory and compiler cache per target, the library written under its
                // bare name: Mach-O records the path it was written to.
                val work = temporaryDir.resolve("${recipe.name}-${target.triple}")
                fs.delete { delete(work) }
                val src = work.resolve("src")
                fs.copy { from(source); into(src) }
                val cache = work.resolve("zig-cache").absolutePath
                exec.exec {
                    workingDir = src
                    environment = System.getenv().filterKeys { !it.startsWith("ZIG_") } +
                        mapOf("ZIG_GLOBAL_CACHE_DIR" to cache, "ZIG_LOCAL_CACHE_DIR" to cache)
                    commandLine(
                        listOf(compiler, "cc", "-target", target.triple) + recipe.flags +
                            listOf("-o", target.output) + recipe.sources,
                    )
                }
                val built = src.resolve(target.output)
                val found = sha256(built)
                if (found != target.sha256) {
                    throw GradleException(
                        "${recipe.name} for ${target.triple} built with SHA-256 $found, not the " +
                            "pinned ${target.sha256}: the pins are zig ${zigVersion.get()}'s",
                    )
                }
                val place = "${recipe.name}/${target.triple}/${target.output}"
                built.copyTo(out.resolve(place))
                sums.append("${target.sha256}  $place\n")
            }
        }
        out.resolve("SHA256SUMS").writeText(sums.toString())
    }

    private fun pinnedZig(): String {
        val os = System.getProperty("os.name")
        val arch = System.getProperty("os.arch")
        if (os != "Linux" || arch !in setOf("amd64", "x86_64")) {
            throw GradleException(
                "the pinned zig ${zigVersion.get()} is downloaded on x86_64 Linux only: on $os " +
                    "$arch pass -Pzig=<path> to zig ${zigVersion.get()} (https://ziglang.org/download/)",
            )
        }
        val home = zigCache.get().asFile
        val executable = home.resolve("${zigTree.get()}/zig")
        if (executable.canExecute()) {
            return executable.absolutePath
        }
        val unpacking = home.resolveSibling("${home.name}.unpacking")
        fs.delete { delete(unpacking) }
        unpacking.mkdirs()
        val archive = unpacking.resolve("zig.tar.xz")
        URI(zigUrl.get()).toURL().openStream().use { input ->
            archive.outputStream().use { input.copyTo(it) }
        }
        val found = sha256(archive)
        if (found != zigSha256.get()) {
            throw GradleException("${zigUrl.get()} has SHA-256 $found, not the pinned ${zigSha256.get()}")
        }
        exec.exec { commandLine("tar", "-xJf", archive.absolutePath, "-C", unpacking.absolutePath) }
        archive.delete()
        fs.delete { delete(home) }
        if (!unpacking.renameTo(home)) {
            throw GradleException("could not move the unpacked zig to $home")
        }
        return executable.absolutePath
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
}

val buildNatives = tasks.register<BuildNatives>("buildNatives") {
    group = "build"
    description = "Compiles native/ for every pinned target, each output checked against its pin."
    recipes = nativeRecipes
    sources = layout.projectDirectory.dir("native")
    zig = providers.gradleProperty("zig")
    zigVersion = "0.17.1"
    zigUrl = "https://ziglang.org/download/0.17.1/zig-x86_64-linux-0.17.1.tar.xz"
    zigSha256 = "3581863e3cbcfd0fce0efc682ce7e9e93da96668a977791d356a26d2a7e9b17a"
    zigTree = "zig-x86_64-linux-0.17.1"
    zigCache = layout.dir(provider { gradle.gradleUserHomeDir.resolve("caches/terrium/zig-0.17.1") })
    staged = layout.buildDirectory.dir("natives")
}

tasks.jar {
    if (!providers.gradleProperty("terrium.withoutNatives").isPresent) {
        from(buildNatives) {
            into("terrium/natives")
            filePermissions { unix("rw-r--r--") }
            dirPermissions { unix("rwxr-xr-x") }
        }
    }
}
