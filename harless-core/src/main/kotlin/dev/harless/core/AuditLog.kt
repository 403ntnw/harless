/*
 * Copyright (C) 2026 Enrico-Antonio Busuioc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package dev.harless.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.time.Instant

/**
 * One entry of the audit log.
 *
 * [hash] covers [seq], [timestamp], [actor], [action], [detail] and
 * [prevHash]. [prevHash] is the hash of the entry before this one, or
 * "genesis" for the first entry.
 */
@Serializable
data class AuditEntry(
    val seq: Long,
    val timestamp: String,
    val actor: String,
    val action: String,
    val detail: String,
    val prevHash: String,
    val hash: String,
)

/**
 * An append-only audit log in memory, with a hash chain over its entries.
 *
 * What [verify] detects: an entry that was edited, moved, removed from the
 * middle or put into the middle, as long as the hashes were left as they
 * were.
 *
 * What it does not detect: a removed tail (an emptied log included), an
 * entry added at the end with a hash computed for it, and a chain whose
 * hashes were computed again after an edit. The hash uses no key and nothing
 * outside this process holds the last hash. A caller who needs that has to
 * store the hash of the last entry somewhere the editor cannot reach.
 *
 * The log does not persist anything. [toJsonl] exports it.
 */
class AuditLog(private val clock: () -> Instant = Instant::now) {

    private val entries = ArrayList<AuditEntry>()
    private val json = Json { prettyPrint = false }

    val size: Int
        @Synchronized get() = entries.size

    @Synchronized
    fun append(actor: String, action: String, detail: String): AuditEntry {
        val prev = entries.lastOrNull()?.hash ?: GENESIS
        val seq = entries.size.toLong()
        val timestamp = clock().toString()
        val hash = digest(seq, timestamp, actor, action, detail, prev)
        val entry = AuditEntry(seq, timestamp, actor, action, detail, prev, hash)
        entries.add(entry)
        return entry
    }

    @Synchronized
    fun snapshot(): List<AuditEntry> = entries.toList()

    /**
     * Returns the position of the first entry that does not match, counted
     * from 0, or null when the chain holds. An entry matches when its seq
     * equals its position, its prevHash is the hash of the entry before it
     * and its hash is the hash of its fields.
     */
    fun verify(chain: List<AuditEntry> = snapshot()): Long? {
        var prev = GENESIS
        chain.forEachIndexed { index, entry ->
            val position = index.toLong()
            val expected = digest(entry.seq, entry.timestamp, entry.actor, entry.action, entry.detail, prev)
            if (entry.seq != position || entry.prevHash != prev || entry.hash != expected) return position
            prev = entry.hash
        }
        return null
    }

    fun toJsonl(): String = snapshot().joinToString("\n") { json.encodeToString(it) }

    /**
     * SHA-256 over the six fields. Each field is written as its length in
     * UTF-16 code units in decimal, a colon and the code units, two bytes
     * each, high byte first. A separator character inside a field therefore
     * cannot move a field boundary, and two different strings never give the
     * same input. An encoding to UTF-8 would not keep the second property: it
     * replaces every unpaired surrogate with the same byte.
     */
    private fun digest(
        seq: Long,
        timestamp: String,
        actor: String,
        action: String,
        detail: String,
        prevHash: String,
    ): String {
        val sha = MessageDigest.getInstance("SHA-256")
        for (field in listOf(seq.toString(), timestamp, actor, action, detail, prevHash)) {
            sha.update("${field.length}:".toByteArray(Charsets.US_ASCII))
            for (unit in field) {
                sha.update((unit.code shr 8).toByte())
                sha.update(unit.code.toByte())
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val GENESIS = "genesis"
    }
}
