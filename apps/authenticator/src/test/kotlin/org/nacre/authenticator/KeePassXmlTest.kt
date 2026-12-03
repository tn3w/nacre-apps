package org.nacre.authenticator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KeePassXmlTest {
    private val sample = javaClass.classLoader!!.getResource("keepassxc.xml")!!.readText()

    private fun parse(xml: String) = KeePassXml.parse(xml.toByteArray())

    @Test
    fun detectsFormat() {
        assertTrue(KeePassXml.isXml(sample.toByteArray()))
        assertTrue(KeePassXml.isXml("﻿<KeePassFile>".toByteArray()))
        assertFalse(KeePassXml.isXml(byteArrayOf(3, -39, -94, -102, 103, -5, 75, -75)))
    }

    @Test
    fun importsEntriesFromNestedGroups() {
        val (mail, vpn) = parse(sample)

        assertEquals("Mail", mail.title)
        assertEquals("alice@example.com", mail.username)
        assertEquals("correct horse", mail.password)
        assertEquals("https://mail.example.com", mail.url)
        assertEquals("line one\nline two", mail.notes)
        assertEquals("", mail.group)
        assertEquals("JBSWY3DPEHPK3PXP", base32Encode(mail.otp!!.secret))
        assertEquals("11111111-1111-1111-1111-111111111101", mail.id)

        assertEquals("s3cret", vpn.password)
        assertEquals("Servers", vpn.group)
        assertEquals(8, vpn.otp!!.digits)
    }

    @Test
    fun skipsHistoryAndRecycleBin() {
        val titles = parse(sample).map { it.title }
        assertEquals(listOf("Mail", "VPN"), titles)
    }

    @Test
    fun rejectsDoctype() {
        val hostile = sample.replace(
            "<KeePassFile>",
            "<!DOCTYPE KeePassFile [<!ENTITY lol \"lol\">]><KeePassFile>"
        )
        assertThrows(UnsafeXmlException::class.java) { parse(hostile) }
    }

    @Test
    fun rejectsOversizedFile() {
        val padding = " ".repeat(MAX_XML_BYTES)
        assertThrows(DatabaseTooLargeException::class.java) { parse(sample + padding) }
    }

    @Test
    fun rejectsOversizedField() {
        val huge = sample.replace("s3cret", "x".repeat((1 shl 20) + 1))
        assertThrows(DatabaseTooLargeException::class.java) { parse(huge) }
    }

    @Test
    fun rejectsOtherDocuments() {
        assertThrows(IllegalArgumentException::class.java) {
            parse("<?xml version=\"1.0\"?><a/>")
        }
    }
}
