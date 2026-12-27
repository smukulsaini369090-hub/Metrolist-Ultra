/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

private const val FLAC_BLOCK_STREAMINFO = 0
private const val FLAC_BLOCK_PADDING = 1
private const val FLAC_BLOCK_VORBIS_COMMENT = 4
private const val FLAC_BLOCK_PICTURE = 6
private const val FLAC_LAST_METADATA_FLAG = 0x80
private const val FLAC_MAX_BLOCK_LENGTH = 0xFFFFFF
private const val COPY_BUFFER_BYTES = 64 * 1024
private val FLAC_MAGIC = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())

private class FlacMetadataBlock(
    val type: Int,
    val data: ByteArray,
)

/**
 * Pure-Kotlin lossless FLAC metadata writer. Preserves `STREAMINFO` and all encoded audio frames
 * byte-for-byte while embedding Vorbis comments (`TITLE`, `ARTIST`, `ALBUM`, `ENCODER`) and
 * front cover artwork (`PICTURE` block type 3).
 */
internal fun writeFlacTags(
    source: File,
    target: File,
    metadata: AudioExportMetadata,
): Boolean =
    runCatching {
        BufferedInputStream(FileInputStream(source), COPY_BUFFER_BYTES).use { input ->
            val magic = ByteArray(4)
            if (!readFully(input, magic) || !magic.contentEquals(FLAC_MAGIC)) return false

            val preservedBlocks = mutableListOf<FlacMetadataBlock>()
            var isLast = false
            while (!isLast) {
                val header = ByteArray(4)
                if (!readFully(input, header)) return false
                val typeAndFlag = header[0].toInt() and 0xFF
                isLast = (typeAndFlag and FLAC_LAST_METADATA_FLAG) != 0
                val blockType = typeAndFlag and 0x7F
                val length =
                    ((header[1].toInt() and 0xFF) shl 16) or
                        ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)
                if (length < 0 || length > FLAC_MAX_BLOCK_LENGTH) return false
                val body = ByteArray(length)
                if (length > 0 && !readFully(input, body)) return false
                // Replace existing Vorbis comments, picture blocks, and excess padding cleanly.
                if (blockType != FLAC_BLOCK_VORBIS_COMMENT &&
                    blockType != FLAC_BLOCK_PICTURE &&
                    blockType != FLAC_BLOCK_PADDING
                ) {
                    preservedBlocks += FlacMetadataBlock(blockType, body)
                }
            }
            if (preservedBlocks.none { it.type == FLAC_BLOCK_STREAMINFO }) return false

            val outputBlocks = ArrayList<FlacMetadataBlock>(preservedBlocks.size + 2)
            // FLAC spec requires STREAMINFO as the first metadata block.
            outputBlocks += preservedBlocks.first { it.type == FLAC_BLOCK_STREAMINFO }
            preservedBlocks.filterTo(outputBlocks) { it.type != FLAC_BLOCK_STREAMINFO }

            val vorbisPayload = buildFlacVorbisCommentPayload(metadata)
            if (vorbisPayload.size <= FLAC_MAX_BLOCK_LENGTH) {
                outputBlocks += FlacMetadataBlock(FLAC_BLOCK_VORBIS_COMMENT, vorbisPayload)
            }
            metadata.artwork?.let { artwork ->
                val picturePayload = buildFlacPicturePayload(artwork)
                if (picturePayload.size <= FLAC_MAX_BLOCK_LENGTH) {
                    outputBlocks += FlacMetadataBlock(FLAC_BLOCK_PICTURE, picturePayload)
                }
            }

            BufferedOutputStream(FileOutputStream(target), COPY_BUFFER_BYTES).use { output ->
                output.write(FLAC_MAGIC)
                outputBlocks.forEachIndexed { index, block ->
                    val lastFlag = if (index == outputBlocks.lastIndex) FLAC_LAST_METADATA_FLAG else 0
                    val len = block.data.size
                    output.write((lastFlag or (block.type and 0x7F)))
                    output.write((len ushr 16) and 0xFF)
                    output.write((len ushr 8) and 0xFF)
                    output.write(len and 0xFF)
                    output.write(block.data)
                }
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                }
            }
        }
        target.length() > 4L
    }.getOrDefault(false)

private fun buildFlacVorbisCommentPayload(metadata: AudioExportMetadata): ByteArray {
    val vendor = "Metrolist Ultra".encodeToByteArray()
    val entries =
        buildList {
            metadata.title.takeIf(String::isNotBlank)?.let { add("TITLE=$it") }
            metadata.artist.takeIf(String::isNotBlank)?.let { add("ARTIST=$it") }
            metadata.album?.takeIf(String::isNotBlank)?.let { add("ALBUM=$it") }
            add("ENCODER=Metrolist Ultra")
        }.map(String::encodeToByteArray)

    return ByteArrayOutputStream()
        .apply {
            writeIntLe(vendor.size)
            write(vendor)
            writeIntLe(entries.size)
            entries.forEach { entry ->
                writeIntLe(entry.size)
                write(entry)
            }
        }.toByteArray()
}

private fun buildFlacPicturePayload(artwork: AudioExportArtwork): ByteArray =
    ByteArrayOutputStream()
        .apply {
            DataOutputStream(this).use { out ->
                val mime = "image/png".encodeToByteArray()
                // Picture type 3 = Cover (front)
                out.writeInt(3)
                out.writeInt(mime.size)
                out.write(mime)
                out.writeInt(0)
                out.writeInt(artwork.width)
                out.writeInt(artwork.height)
                out.writeInt(32)
                out.writeInt(0)
                out.writeInt(artwork.png.size)
                out.write(artwork.png)
            }
        }.toByteArray()

private fun ByteArrayOutputStream.writeIntLe(value: Int) {
    write(value and 0xFF)
    write((value ushr 8) and 0xFF)
    write((value ushr 16) and 0xFF)
    write((value ushr 24) and 0xFF)
}

private fun readFully(
    input: BufferedInputStream,
    target: ByteArray,
): Boolean {
    var offset = 0
    while (offset < target.size) {
        val read = input.read(target, offset, target.size - offset)
        if (read == -1) return false
        offset += read
    }
    return true
}
