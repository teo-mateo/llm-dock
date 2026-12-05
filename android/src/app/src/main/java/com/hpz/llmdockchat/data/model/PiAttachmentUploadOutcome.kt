package com.hpz.llmdockchat.data.model

sealed interface PiAttachmentUploadOutcome {
    data class Uploaded(val id: String) : PiAttachmentUploadOutcome
    data class Rejected(val reason: Rejection) : PiAttachmentUploadOutcome
}
