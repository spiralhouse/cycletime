package io.spiralhouse.cycletime.infrastructure.http

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Job

class WebhookUploadsTest : StringSpec({

    "when there is no room, the upload that has waited longest gives way" {
        val uploads = WebhookUploads(max = 100, perAddress = 4)
        val (first, second, third) = listOf("a", "b", "c").map { uploads.begin(it, Job()) }

        uploads.take(first, 50) shouldBe true
        uploads.take(second, 50) shouldBe true
        uploads.take(third, 50) shouldBe true

        listOf(first, second, third).map { it.displaced } shouldBe listOf(true, false, false)
        first.reading.isCancelled shouldBe true
        uploads.take(first, 1) shouldBe false
    }

    "one address has only so many open, its oldest making way" {
        val uploads = WebhookUploads(max = 100, perAddress = 2)
        val other = uploads.begin("other", Job())
        val own = (1..3).map { uploads.begin("shared", Job()) }

        own.map { it.displaced } shouldBe listOf(true, false, false)
        other.displaced shouldBe false
    }

    "a body that has arrived keeps its room until it is done with, and is not displaced" {
        val uploads = WebhookUploads(max = 100, perAddress = 1)
        val whole = uploads.begin("a", Job())
        uploads.take(whole, 80) shouldBe true
        uploads.arrived(whole)

        val next = uploads.begin("a", Job())
        uploads.take(next, 80) shouldBe false
        whole.displaced shouldBe false

        uploads.end(whole)
        uploads.take(next, 80) shouldBe true
    }
})
