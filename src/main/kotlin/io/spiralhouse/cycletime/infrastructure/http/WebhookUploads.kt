package io.spiralhouse.cycletime.infrastructure.http

import kotlinx.coroutines.Job

/**
 * The room for webhook bodies being read. Nothing is known about a sender until its whole body is
 * there, so when room runs out the upload that has waited longest gives way, not the new one: a real
 * sender is done in milliseconds, while somebody holding room open has to take it again and again.
 * The same holds among the uploads from one address, which may be a proxy that everybody shares.
 * A body that has arrived whole keeps its room until it has been handled, and no longer gives way.
 */
internal class WebhookUploads(private val max: Long, private val perAddress: Int) {
    class Upload(val address: String, val reading: Job) {
        var held = 0L
        var displaced = false
    }

    /** Those still arriving, oldest first. */
    private val uploads = ArrayList<Upload>()
    private var used = 0L

    @Synchronized
    fun begin(address: String, reading: Job): Upload {
        val same = uploads.filter { it.address == address }
        if (same.size >= perAddress) displace(same.first())
        return Upload(address, reading).also(uploads::add)
    }

    /** False if [upload] has been displaced, or wants more than there is altogether. */
    @Synchronized
    fun take(upload: Upload, bytes: Int): Boolean {
        if (upload.displaced) return false
        while (used + bytes > max) {
            displace(uploads.firstOrNull { it !== upload && it.held > 0 } ?: return false)
        }
        used += bytes
        upload.held += bytes
        return true
    }

    @Synchronized
    fun arrived(upload: Upload) {
        uploads.remove(upload)
    }

    @Synchronized
    fun end(upload: Upload) {
        uploads.remove(upload)
        used -= upload.held
        upload.held = 0
    }

    private fun displace(upload: Upload) {
        upload.displaced = true
        end(upload)
        upload.reading.cancel()
    }
}
