package com.example.core.backup

import com.example.core.security.SecureFileUtils
import java.io.File
import java.nio.charset.StandardCharsets

enum class PasswordStrength {
    WEAK,
    MODERATE,
    STRONG
}

sealed interface PasswordValidationResult {
    data class Valid(val strength: PasswordStrength) : PasswordValidationResult
    data class Invalid(val reasonFa: String) : PasswordValidationResult
}

/**
 * Validates independent doctor backup passwords without ever persisting or logging them.
 * Supports strong Persian or Latin passphrases (16+ chars) as well as mixed-class passwords (10+ chars).
 */
object BackupPasswordPolicy {
    const val MIN_PASSWORD_LENGTH = 10
    const val MIN_PASSPHRASE_LENGTH = 16
    const val MAX_PASSWORD_LENGTH = 256

    private val COMMON_WEAK_TOKENS = setOf(
        "password",
        "1234567890",
        "123456789012",
        "0987654321",
        "qwertyuiop",
        "doctor1234",
        "doctorassistant",
        "admin12345"
    )

    fun validate(passwordChars: CharArray): PasswordValidationResult {
        if (passwordChars.isEmpty() || passwordChars.all { it.isWhitespace() }) {
            return PasswordValidationResult.Invalid("رمز عبور پشتیبان نمی‌تواند خالی باشد.")
        }
        if (passwordChars.size > MAX_PASSWORD_LENGTH) {
            return PasswordValidationResult.Invalid("طول رمز عبور بیش از حد مجاز است.")
        }
        if (passwordChars.size < MIN_PASSWORD_LENGTH) {
            return PasswordValidationResult.Invalid(
                "رمز عبور باید حداقل $MIN_PASSWORD_LENGTH کاراکتر باشد."
            )
        }

        val uniqueChars = passwordChars.toSet().size
        if (uniqueChars < 4) {
            return PasswordValidationResult.Invalid(
                "رمز عبور بیش از حد تکراری است. از کاراکترهای متنوع‌تری استفاده کنید."
            )
        }

        val normalized = String(passwordChars).trim().lowercase()
        if (normalized in COMMON_WEAK_TOKENS || isSequentialDigits(normalized)) {
            return PasswordValidationResult.Invalid(
                "این رمز عبور بسیار رایج و قابل حدس است. رمز قویتری انتخاب کنید."
            )
        }

        val hasLower = passwordChars.any { it.isLowerCase() }
        val hasUpper = passwordChars.any { it.isUpperCase() }
        val hasDigit = passwordChars.any { it.isDigit() }
        val hasSymbolOrNonAscii = passwordChars.any {
            (!it.isLetterOrDigit() && !it.isWhitespace()) || it.code > 127
        }
        val classCount = listOf(hasLower, hasUpper, hasDigit, hasSymbolOrNonAscii).count { it }

        // Allow natural Persian/Unicode passphrases if sufficiently long & diverse
        val isStrongPassphrase = passwordChars.size >= MIN_PASSPHRASE_LENGTH && uniqueChars >= 6
        if (!isStrongPassphrase && classCount < 3) {
            return PasswordValidationResult.Invalid(
                "از ترکیب حداقل ۳ گروه (حروف کوچک، حروف بزرگ، اعداد یا نمادها) استفاده کنید، یا یک عبارت عبور حداقل $MIN_PASSPHRASE_LENGTH کاراکتری بنویسید."
            )
        }

        val strength = when {
            passwordChars.size >= 14 && (classCount >= 3 || uniqueChars >= 8) -> PasswordStrength.STRONG
            passwordChars.size >= MIN_PASSPHRASE_LENGTH && uniqueChars >= 6 -> PasswordStrength.STRONG
            else -> PasswordStrength.MODERATE
        }
        return PasswordValidationResult.Valid(strength)
    }

    private fun isSequentialDigits(value: String): Boolean {
        if (!value.all { it.isDigit() } || value.length < 6) return false
        val ascending = value.zipWithNext().all { (a, b) -> b - a == 1 }
        val descending = value.zipWithNext().all { (a, b) -> a - b == 1 }
        return ascending || descending
    }
}

data class AttemptGuardStatus(
    val allowed: Boolean,
    val failedAttempts: Int,
    val retryAfterSeconds: Long
)

/**
 * Protects against automated brute-force password guessing and repeated malicious file probing.
 * Stores only non-sensitive counters and timestamps in `noBackupFilesDir`.
 */
class BackupAttemptGuard(
    private val stateFile: File,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    fun checkAllowed(): AttemptGuardStatus {
        val (fails, unlockAtMs) = readState()
        val now = clockMs()
        if (unlockAtMs > now) {
            val remainingSec = ((unlockAtMs - now) + 999L) / 1000L
            return AttemptGuardStatus(allowed = false, failedAttempts = fails, retryAfterSeconds = remainingSec)
        }
        return AttemptGuardStatus(allowed = true, failedAttempts = fails, retryAfterSeconds = 0L)
    }

    fun recordFailure(): AttemptGuardStatus {
        val (prevFails, _) = readState()
        val newFails = prevFails + 1
        val cooldownSec = cooldownSecondsFor(newFails)
        val unlockAtMs = if (cooldownSec > 0L) clockMs() + cooldownSec * 1000L else 0L
        writeState(newFails, unlockAtMs)
        return AttemptGuardStatus(
            allowed = cooldownSec == 0L,
            failedAttempts = newFails,
            retryAfterSeconds = cooldownSec
        )
    }

    fun reset() {
        SecureFileUtils.secureDelete(stateFile)
    }

    private fun cooldownSecondsFor(failedAttempts: Int): Long = when {
        failedAttempts < FREE_ATTEMPTS -> 0L
        failedAttempts == FREE_ATTEMPTS -> 30L
        failedAttempts == FREE_ATTEMPTS + 1 -> 60L
        failedAttempts == FREE_ATTEMPTS + 2 -> 120L
        failedAttempts == FREE_ATTEMPTS + 3 -> 300L
        else -> MAX_COOLDOWN_SECONDS
    }

    private fun readState(): Pair<Int, Long> {
        if (!stateFile.exists()) return 0 to 0L
        return runCatching {
            val parts = stateFile.readText(StandardCharsets.UTF_8).trim().split(":")
            if (parts.size != 2) return@runCatching 0 to 0L
            val fails = parts[0].toIntOrNull()?.coerceAtLeast(0) ?: 0
            val unlockAt = parts[1].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            fails to unlockAt
        }.getOrDefault(0 to 0L)
    }

    private fun writeState(fails: Int, unlockAtMs: Long) {
        runCatching {
            SecureFileUtils.writeAtomicWithSync(
                stateFile,
                "$fails:$unlockAtMs".toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    companion object {
        const val STATE_FILE_NAME = "doctor_assistant_backup_guard.state"
        const val FREE_ATTEMPTS = 5
        const val MAX_COOLDOWN_SECONDS = 900L
    }
}
