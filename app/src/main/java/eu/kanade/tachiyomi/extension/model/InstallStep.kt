package eu.kanade.tachiyomi.extension.model

enum class InstallStep {
    Idle,
    Pending,
    Downloading,
    Error,
    ;

    fun isCompleted(): Boolean {
        return this == Error || this == Idle
    }
}
