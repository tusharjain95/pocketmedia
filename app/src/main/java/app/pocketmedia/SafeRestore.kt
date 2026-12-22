package app.pocketmedia

import java.io.File

/**
 * Replaces a live file with a staged one, with a rollback copy and a check on both sides of the swap.
 *
 * This is the part of restore that must never leave the app worse off, so it is written against
 * plain [File]s and covered by JVM unit tests: the caller passes the check (for the index, a SQLite
 * `PRAGMA integrity_check`), and this class guarantees that a check that fails, a check that throws,
 * or a swap that half-completes all end with the previous file still in place.
 */
object SafeRestore {

    enum class Outcome {
        /** The staged file is now the live file and the check passed on it. */
        INSTALLED,

        /** The staged file was rejected or unusable; nothing was touched. */
        REJECTED,

        /** The swap failed and the previous file was put back. */
        ROLLED_BACK,
    }

    class Result(
        val outcome: Outcome,
        val reason: String,
        /** False only when a rollback was needed and could not be completed: the caller must say so loudly. */
        val previousRestored: Boolean = true,
    ) {
        val ok: Boolean get() = outcome == Outcome.INSTALLED
    }

    /**
     * @param staged the verified-candidate file, consumed on success and deleted on rejection
     * @param target the live file to replace
     * @param rollback where the current [target] is copied before the swap; kept afterwards
     * @param verify returns null when the file is good, or a human-readable reason it is not
     */
    fun install(staged: File, target: File, rollback: File, verify: (File) -> String?): Result {
        if (!staged.isFile || staged.length() == 0L) {
            return Result(Outcome.REJECTED, "the staged file is missing or empty")
        }
        val before = safeVerify(staged, verify)
        if (before != null) {
            staged.delete()
            return Result(Outcome.REJECTED, before)
        }

        var hadPrevious = false
        if (target.exists()) {
            val copied = try {
                rollback.delete()
                rollback.parentFile?.mkdirs()
                target.copyTo(rollback, overwrite = true)
                true
            } catch (e: Exception) {
                false
            }
            if (!copied) {
                staged.delete()
                return Result(Outcome.REJECTED, "could not keep a rollback copy of the current file; nothing was changed")
            }
            hadPrevious = true
        }

        if (!move(staged, target)) {
            val back = if (hadPrevious) restore(rollback, target) else !target.exists() || target.delete()
            return Result(
                Outcome.ROLLED_BACK,
                "the new file could not be put in place",
                previousRestored = back,
            )
        }

        val after = safeVerify(target, verify)
        if (after != null) {
            val back = if (hadPrevious) restore(rollback, target) else target.delete()
            return Result(Outcome.ROLLED_BACK, after, previousRestored = back)
        }
        return Result(Outcome.INSTALLED, "")
    }

    /** Puts [rollback] back in place of [target]. Used when something fails after a successful swap. */
    fun rollbackTo(rollback: File, target: File): Boolean =
        if (!rollback.isFile) false else restore(rollback, target)

    private fun safeVerify(f: File, verify: (File) -> String?): String? = try {
        verify(f)
    } catch (e: Exception) {
        "the check itself failed: ${e.message ?: e.javaClass.simpleName}"
    }

    private fun move(from: File, to: File): Boolean {
        to.parentFile?.mkdirs()
        if (from.renameTo(to)) return true
        return try {
            from.copyTo(to, overwrite = true)
            from.delete()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun restore(rollback: File, target: File): Boolean = try {
        target.delete()
        rollback.copyTo(target, overwrite = true)
        true
    } catch (e: Exception) {
        false
    }
}
