package io.spiralhouse.cycletime.cli.bridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class WorkspaceHeaderTest : StringSpec({
    val oneCharacter = "/Users/zo\u00EB/my projet \u00E9"
    val letterAndAccent = "/Users/zoe\u0308/my projet e\u0301"

    "a Mac folder is the same one however its accents are spelled" {
        encodeHeader(letterAndAccent, onMac = true) shouldBe "%2FUsers%2Fzo%C3%AB%2Fmy%20projet%20%C3%A9"
        encodeHeader(oneCharacter, onMac = true) shouldBe encodeHeader(letterAndAccent, onMac = true)
    }

    "elsewhere the two spellings are two folders" {
        encodeHeader(letterAndAccent, onMac = false) shouldNotBe encodeHeader(oneCharacter, onMac = false)
    }

    "folders that differ in an accent stay apart" {
        encodeHeader("/zo\u00EB", onMac = true) shouldNotBe encodeHeader("/zo\u00E9", onMac = true)
    }
})
