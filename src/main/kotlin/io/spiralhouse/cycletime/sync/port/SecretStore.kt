package io.spiralhouse.cycletime.sync.port

/** Secrets at rest. Implementations encrypt; callers never log what they get back. */
interface SecretStore {
    fun get(name: String): String?
    fun put(name: String, value: String)
    fun delete(name: String)
}
