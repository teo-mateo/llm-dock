package com.hpz.llmdockchat.testing

import com.hpz.llmdockchat.core.attachment.AttachmentReader

class CannedPiReader(private val attachment: String? = SMALL_DATA_URL) : AttachmentReader {
    var imagesRead = 0

    override fun displayName(uri: String): String? = null

    override fun readInlineText(uri: String): String? = null

    override fun readImageAttachment(uri: String): String? {
        imagesRead += 1
        return attachment
    }

    companion object {
        const val SMALL_DATA_URL = "data:image/jpeg;base64,AAAA"
    }
}
