package dev.codeassist.python.project.pip

import dev.codeassist.python.language.imports.PythonNameIndex
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages each module's installed Python packages and their active generation.
 *
 * [PythonPackageManifest] owns manifest discovery, dependency hashing, and symbolic-link validation.
 * This object owns generation storage, activation, leases, cleanup, and the project-side package copy.
 *
 * Packages are installed into private generation directories under sdk.home. Each generation is complete
 * and immutable after activation. The active generation is selected by the `current` pointer, whose
 * replacement is the activation commit point.
 *
 * The `.python_packages` directory inside the project is a copy kept for browsing. The interpreter and
 * language server use the active generation under sdk.home instead.
 *
 * Readers hold a [Lease] while using a generation. Activation and cleanup select generations to delete
 * under the same lock used by [acquire], and skip generations with open leases. Deletion happens after
 * releasing that lock.
 *
 * The object lock and [projectLock] are never held together. Project-copy operations acquire a lease
 * under the object lock, release it, and then perform the copy under [projectLock].
 */
internal object PythonPackages {

    const val DIR_NAME = ".python_packages"

    /** Temporary directories used while swapping the project-side package copy. */
    const val DIR_NEW = ".python_packages.new"
    const val DIR_OLD = ".python_packages.old"

    private const val GENERATION = "gen-"
    private const val CURRENT = "current"
    private const val SOURCE = "source.txt"
    private const val MIRROR_READY = "mirror-ready"

    /** Generation number and manifest digest, written before a generation is activated. */
    private const val GEN_DIGEST = "install-digest.txt"

    /** SDK version and dependency list recorded for pyproject.toml installations. */
    private const val DEPS = "deps.txt"

    /** Valid generation-and-digest marker written after a project copy is complete. */
    private val READY = Regex("""\d+ [0-9a-f]{64}""")

    /** Valid digest format used by [digestHex]. */
    private val HEX = Regex("[0-9a-f]{64}")

    /** Open lease counts, guarded by this object's monitor. */
    private val readers = HashMap<Path, Int>()

    /**
     * Serializes changes to `.python_packages`, its temporary siblings, and the ready marker.
     * Never held together with this object's monitor.
     */
    private val projectLock = Any()

    /** The active generation, the previous generation (0 when absent), and its manifest digest. */
    private class Current(
        val generation: Int,
        val previous: Int,
        val digest: String
    )

    /**
     * Keeps a generation alive while a process reads from it.
     * Close the lease when that process has finished, on every execution path.
     */
    class Lease internal constructor(val path: Path) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                release(path)
            }
        }
    }

    fun manifestFile(moduleDir: Path): Path =
        PythonPackageManifest.requirementsFile(moduleDir)

    fun pyprojectFile(moduleDir: Path): Path =
        PythonPackageManifest.pyprojectFile(moduleDir)

    fun packagesDir(moduleDir: Path): Path =
        moduleDir.resolve(DIR_NAME)

    fun isManifest(path: String): Boolean =
        PythonPackageManifest.isManifest(path)

    fun isRequirementsFile(path: String): Boolean =
        PythonPackageManifest.isRequirementsFile(path)

    fun isPyprojectFile(path: String): Boolean =
        PythonPackageManifest.isPyprojectFile(path)

    fun primaryManifestName(moduleDir: Path): String =
        PythonPackageManifest.primaryManifestName(moduleDir)

    fun hasManifest(moduleDir: Path): Boolean =
        PythonPackageManifest.hasManifest(moduleDir)

    fun hasRequirements(moduleDir: Path): Boolean =
        PythonPackageManifest.hasRequirements(moduleDir)

    fun manifestInputs(moduleDir: Path): List<Path> =
        PythonPackageManifest.inputs(moduleDir)

    fun digestOf(moduleDir: Path): ByteArray? =
        PythonPackageManifest.digestOf(moduleDir)

    fun digestHex(digest: ByteArray): String =
        PythonPackageManifest.digestHex(digest)

    fun depsStamp(dependencies: List<String>): String =
        PythonPackageManifest.depsStamp(dependencies)

    fun unsupportedLink(moduleDir: Path): String? =
        PythonPackageManifest.unsupportedLink(moduleDir)

    /** Whether the active environment was built from the manifest inputs as they are now. */
    fun isInstalled(sdkHome: Path, moduleDir: Path): Boolean {
        if (!hasManifest(moduleDir)) return true

        val root = rootDir(sdkHome, moduleDir)
        val current = readCurrent(root) ?: return false
        val digest = digestOf(moduleDir)?.let { digestHex(it) } ?: return false

        // The pointer digest is written by activation or by one of the recovery paths.
        return current.digest == digest &&
            hasMetadata(generationDir(root, current.generation), current.generation)
    }

    /**
     * Records a new manifest digest without reinstalling when the active generation was built
     * from exactly the same dependency list.
     *
     * Only the pointer changes. The generation and its metadata remain untouched because
     * running processes may be reading them.
     */
    fun resealIfSameDeps(
        sdkHome: Path,
        moduleDir: Path,
        digest: String,
        stamp: String
    ): Boolean = synchronized(this) {
        val root = rootDir(sdkHome, moduleDir)
        val current = readCurrent(root) ?: return@synchronized false
        val dir = generationDir(root, current.generation)

        val recorded = runCatching {
            String(Files.readAllBytes(dir.resolve(DEPS)), Charsets.UTF_8)
        }.getOrNull()

        if (recorded != stamp || !hasMetadata(dir, current.generation)) {
            return@synchronized false
        }

        writeCurrent(root, Current(current.generation, current.previous, digest))
        true
    }

    /**
     * Returns the active generation for [moduleDir], or a nonexistent path when none is active.
     *
     * The generation lives under the plugin's private SDK directory because Android shared storage
     * may not allow executable mappings of compiled extension modules. The project-side copy is
     * intended for browsing; the interpreter and language server use this private generation.
     *
     * Reading this path does not keep the generation alive. Use [acquire] when a process needs it.
     */
    fun stagedDir(sdkHome: Path, moduleDir: Path): Path {
        val root = rootDir(sdkHome, moduleDir)
        val current = readCurrent(root) ?: return root.resolve("none")
        return generationDir(root, current.generation)
    }

    /**
     * Takes a lease on the active generation, or returns null when none is active.
     *
     * Resolving the generation and registering the lease happen under the same lock used by
     * activation and cleanup, preventing deletion between those operations.
     */
    fun acquire(sdkHome: Path, moduleDir: Path): Lease? = synchronized(this) {
        val dir = stagedDir(sdkHome, moduleDir)
        if (!Files.isDirectory(dir)) return@synchronized null

        readers[dir] = (readers[dir] ?: 0) + 1
        Lease(dir)
    }

    /** Creates a private staging directory for one pip build. */
    fun newBuildDir(sdkHome: Path, moduleDir: Path): Path =
        sdkHome.resolve("build").resolve(moduleKey(moduleDir) + "-" + System.nanoTime())

    /**
     * Removes build directories left by an interrupted installation.
     * Call only when no build is running; the installer calls this under its own lock.
     */
    fun discardBuilds(sdkHome: Path) {
        runCatching {
            sdkHome.resolve("build").toFile().deleteRecursively()
        }
    }

    /**
     * Makes [built] the active environment for [moduleDir].
     *
     * The operation proceeds in three stages:
     * 1. Seal and rename the new generation under the lock.
     * 2. Replace `current` under the lock. This rename is the commit point.
     * 3. Select obsolete generations under the lock, then delete them after releasing it.
     *
     * The current and previous generations are retained. Open leases may keep additional generations
     * alive. If sealing or pointer replacement fails, the caller receives the exception and the old
     * environment remains active.
     */
    fun activate(
        sdkHome: Path,
        moduleDir: Path,
        built: Path?,
        digest: String,
        deps: String? = null
    ) {
        // Only renames and small writes run under the lock. Deletion happens after releasing it.
        val doomed = synchronized(this) {
            val root = rootDir(sdkHome, moduleDir)
            Files.createDirectories(root)
            Files.write(
                root.resolve(SOURCE),
                moduleDir.toAbsolutePath().normalize().toString().toByteArray(Charsets.UTF_8)
            )

            val before = readCurrent(root)

            // With a damaged pointer, retain the two newest generations as possible recovery candidates.
            val damagedKeep = if (before == null) retainedWithoutPointer(root) else emptySet()

            val number = (generationNumbers(root) + listOfNotNull(before?.generation))
                .maxOrNull()
                ?.plus(1) ?: 1

            val target = generationDir(root, number)

            // Seal before renaming so a generation is never visible without its metadata and index.
            if (built != null) {
                seal(built, number, digest, deps)
                Files.move(built, target)
            } else {
                Files.createDirectories(target)
                seal(target, number, digest, deps)
            }

            writeCurrent(root, Current(number, before?.generation ?: 0, digest))

            doomedLocked(
                root,
                keep = setOfNotNull(number, before?.generation) + damagedKeep
            )
        }

        deleteGenerations(doomed)
    }

    /**
     * Replaces the project-side package copy with the active generation.
     *
     * The copy is completed before its ready marker is written. The old copy is moved aside only
     * after that marker exists, and the marker is removed last.
     */
    fun mirrorProjectCopy(sdkHome: Path, moduleDir: Path) {
        // Take the lease under the object lock, then copy under projectLock alone.
        val (lease, current) = synchronized(this) {
            val root = rootDir(sdkHome, moduleDir)
            val current = readCurrent(root)
                ?: throw IllegalStateException("no active generation to mirror")

            val dir = generationDir(root, current.generation)
            if (!Files.isDirectory(dir)) {
                throw IllegalStateException("no active generation to mirror")
            }

            readers[dir] = (readers[dir] ?: 0) + 1
            Lease(dir) to current
        }

        try {
            synchronized(projectLock) {
                val dir = packagesDir(moduleDir)
                val old = moduleDir.resolve(DIR_OLD)
                val new = moduleDir.resolve(DIR_NEW)
                val ready = mirrorReady(sdkHome, moduleDir)

                // Do not recreate a project directory that was deleted during installation.
                if (!Files.isDirectory(moduleDir)) return@synchronized

                recoverProjectCopy(sdkHome, moduleDir)
                new.toFile().deleteRecursively()

                copyTree(
                    lease.path,
                    new,
                    skipNames = setOf(PythonNameIndex.PACKAGE_INDEX, GEN_DIGEST, DEPS)
                )

                Files.createDirectories(ready.parent)
                Files.write(
                    ready,
                    "${current.generation} ${current.digest}\n".toByteArray(Charsets.UTF_8)
                )

                if (Files.isDirectory(dir)) Files.move(dir, old)
                Files.move(new, dir)

                old.toFile().deleteRecursively()
                Files.deleteIfExists(ready)
            }
        } finally {
            lease.close()
        }
    }

    /**
     * Startup recovery, run before the language server starts.
     *
     * Removes environments belonging to deleted modules, temporary pointer files, and generations
     * outside the retention set that have no open leases. It also completes or undoes interrupted
     * project-copy swaps. Each operation is idempotent.
     */
    fun sweepStaged(sdkHome: Path) {
        val roots = runCatching {
            Files.newDirectoryStream(sdkHome.resolve("packages")).use { it.toList() }
        }.getOrNull() ?: return

        for (root in roots) {
            if (!Files.isDirectory(root)) continue

            val moduleDir = runCatching {
                Files.readAllBytes(root.resolve(SOURCE))
            }.getOrNull()
                ?.toString(Charsets.UTF_8)
                ?.let { Paths.get(it) }

            if (moduleDir == null || !Files.isDirectory(moduleDir) || !hasManifest(moduleDir)) {
                removeOrphan(root, moduleDir)
                continue
            }

            // Hash manifest inputs outside the lock. The lock covers pointer and metadata operations.
            val digest = digestOf(moduleDir)?.let { digestHex(it) }

            val doomed = synchronized(this) {
                runCatching {
                    Files.deleteIfExists(root.resolve("$CURRENT.tmp"))

                    if (readCurrent(root) == null && digest != null) {
                        adoptGeneration(root, digest)
                    }

                    val current = readCurrent(root)
                    val keep = if (current == null) {
                        retainedWithoutPointer(root)
                    } else {
                        setOfNotNull(
                            current.generation,
                            current.previous.takeIf { it > 0 }
                        )
                    }

                    doomedLocked(root, keep)
                }.getOrDefault(emptyList())
            }

            deleteGenerations(doomed)
            synchronized(projectLock) {
                recoverProjectCopy(sdkHome, moduleDir)
            }
        }
    }

    /**
     * Removes the environment of a module that no longer has a manifest.
     *
     * The pointer is removed first so no new lease can be acquired. Generations with open leases
     * remain until their readers close.
     */
    private fun removeOrphan(root: Path, moduleDir: Path?) {
        val doomed = synchronized(this) {
            // Recheck under the lock in case an activation completed after the caller's check.
            if (moduleDir != null && hasManifest(moduleDir)) return

            runCatching {
                Files.deleteIfExists(root.resolve(CURRENT))
            }

            doomedLocked(root, keep = emptySet())
        }

        deleteGenerations(doomed)

        synchronized(this) {
            if (generationNumbers(root).isEmpty()) {
                runCatching { root.toFile().deleteRecursively() }
            }
        }
    }

    internal fun moduleKey(moduleDir: Path): String =
        MessageDigest.getInstance("SHA-256")
            .digest(moduleDir.toAbsolutePath().normalize().toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)

    /**
     * Selects generations that are neither retained nor leased.
     *
     * Call under the object lock. The returned directories are deleted only after releasing it.
     * A selected generation is not the pointer target, so no new lease can reach it.
     */
    private fun doomedLocked(root: Path, keep: Set<Int>): List<Path> =
        generationNumbers(root)
            .filter { it !in keep }
            .map { generationDir(root, it) }
            .filter { !readers.containsKey(it) }

    /** Deletes selected generations outside the object lock. Failed deletions are retried by later cleanup. */
    private fun deleteGenerations(dirs: List<Path>) {
        for (dir in dirs) {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    /**
     * Writes the metadata that identifies a complete generation.
     * The package index is created if pip did not write one. The generation digest is written last.
     */
    private fun seal(dir: Path, number: Int, digest: String, deps: String?) {
        val index = dir.resolve(PythonNameIndex.PACKAGE_INDEX)

        if (!Files.isRegularFile(index)) {
            Files.write(index, ByteArray(0))
        }

        if (deps != null) {
            Files.write(dir.resolve(DEPS), deps.toByteArray(Charsets.UTF_8))
        }

        Files.write(
            dir.resolve(GEN_DIGEST),
            "$number $digest\n".toByteArray(Charsets.UTF_8)
        )
    }

    /** Checks that a generation has its package index and metadata for the expected generation number. */
    private fun hasMetadata(dir: Path, number: Int): Boolean {
        if (!Files.isDirectory(dir) ||
            !Files.isRegularFile(dir.resolve(PythonNameIndex.PACKAGE_INDEX))
        ) {
            return false
        }

        val recorded = runCatching {
            String(Files.readAllBytes(dir.resolve(GEN_DIGEST)), Charsets.UTF_8).trim()
        }.getOrNull()

        return recorded?.startsWith("$number ") == true
    }

    /** Checks that the generation metadata matches both the generation number and manifest digest. */
    private fun isSealed(dir: Path, number: Int, digest: String): Boolean {
        if (!Files.isDirectory(dir) ||
            !Files.isRegularFile(dir.resolve(PythonNameIndex.PACKAGE_INDEX))
        ) {
            return false
        }

        val recorded = runCatching {
            String(Files.readAllBytes(dir.resolve(GEN_DIGEST)), Charsets.UTF_8).trim()
        }.getOrNull()

        return recorded == "$number $digest"
    }

    private fun release(dir: Path) {
        synchronized(this) {
            val count = readers[dir] ?: return

            if (count <= 1) {
                readers.remove(dir)
            } else {
                readers[dir] = count - 1
            }
        }
    }

    private fun rootDir(sdkHome: Path, moduleDir: Path): Path =
        sdkHome.resolve("packages").resolve(moduleKey(moduleDir))

    private fun generationDir(root: Path, number: Int): Path =
        root.resolve("$GENERATION$number")

    private fun mirrorReady(sdkHome: Path, moduleDir: Path): Path =
        rootDir(sdkHome, moduleDir).resolve(MIRROR_READY)

    private fun generationNumbers(root: Path): List<Int> =
        runCatching {
            Files.newDirectoryStream(root).use { entries ->
                entries.map { it.fileName.toString() }
                    .filter { it.startsWith(GENERATION) }
                    .mapNotNull { it.removePrefix(GENERATION).toIntOrNull() }
                    .toList()
            }
        }.getOrDefault(emptyList())

    /** Reads the pointer written by [writeCurrent]. Invalid or incomplete contents are rejected. */
    private fun readCurrent(root: Path): Current? {
        val lines = runCatching {
            Files.readAllLines(root.resolve(CURRENT))
        }.getOrNull() ?: return null

        if (lines.size != 3) return null

        val generation = lines[0].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val previous = lines[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val digest = lines[2].takeIf { HEX.matches(it) } ?: return null

        return Current(generation, previous, digest)
    }

    /** Retains the two newest generations when the pointer cannot be trusted. */
    private fun retainedWithoutPointer(root: Path): Set<Int> =
        generationNumbers(root).sortedDescending().take(2).toSet()

    /**
     * Repairs a missing or damaged pointer when a sealed generation matches the current manifest.
     * If several generations match, the newest one is selected. Partial or damaged generations are
     * left in place. This does not download or reinstall packages.
     *
     * Call under the object lock.
     */
    private fun adoptGeneration(root: Path, digest: String) {
        val match = generationNumbers(root).sortedDescending()
            .firstOrNull { number ->
                isSealed(generationDir(root, number), number, digest)
            } ?: return

        writeCurrent(root, Current(match, 0, digest))
    }

    private fun writeCurrent(root: Path, current: Current) {
        val tmp = root.resolve("$CURRENT.tmp")

        Files.write(
            tmp,
            "${current.generation}\n${current.previous}\n${current.digest}\n"
                .toByteArray(Charsets.UTF_8)
        )

        Files.move(
            tmp,
            root.resolve(CURRENT),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    }

    /**
     * Recovers an interrupted project-copy swap using the ready marker and the three directories.
     *
     * - If the project copy exists, the swap finished; temporary copies are removed.
     * - If the project copy is missing and the marker is valid, the new copy is promoted.
     * - If the project copy is missing and the marker is invalid, the old copy is restored when available.
     *
     * A new copy is never promoted without a valid marker, and an existing project copy is never removed here.
     */
    private fun recoverProjectCopy(sdkHome: Path, moduleDir: Path) {
        val dir = packagesDir(moduleDir)
        val old = moduleDir.resolve(DIR_OLD)
        val new = moduleDir.resolve(DIR_NEW)
        val ready = mirrorReady(sdkHome, moduleDir)

        val marker = runCatching {
            String(Files.readAllBytes(ready), Charsets.UTF_8).trim()
        }.getOrNull()

        val promotable = marker != null &&
            READY.matches(marker) &&
            Files.isDirectory(new)

        if (!Files.isDirectory(dir)) {
            if (promotable) {
                Files.move(new, dir)
            } else if (Files.isDirectory(old)) {
                Files.move(old, dir)
            }
        }

        if (Files.isDirectory(dir)) {
            old.toFile().deleteRecursively()
        }

        new.toFile().deleteRecursively()
        Files.deleteIfExists(ready)
    }

    private fun copyTree(
        from: Path,
        to: Path,
        skipNames: Set<String> = emptySet()
    ) {
        // The module directory must already exist. Creating it here could restore a deleted project.
        Files.createDirectory(to)

        Files.walk(from).use { walk ->
            walk.forEach { source ->
                val relative = from.relativize(source).toString()
                if (relative in skipNames) return@forEach

                val destination = to.resolve(relative)

                if (Files.isDirectory(source)) {
                    Files.createDirectories(destination)
                } else {
                    Files.createDirectories(destination.parent)
                    Files.copy(
                        source,
                        destination,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }
        }
    }
}
