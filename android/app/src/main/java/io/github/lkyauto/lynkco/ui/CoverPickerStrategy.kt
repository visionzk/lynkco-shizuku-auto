package io.github.lkyauto.lynkco.ui

import android.content.Intent
import android.provider.MediaStore

internal enum class CoverPickerSource {
    PHOTO_PICKER,
    GALLERY_ACTION_PICK,
    DOCUMENT_FALLBACK
}

internal fun resolveCoverPickerOrder(
    photoPickerAvailable: Boolean,
    galleryIntentResolvable: Boolean
): List<CoverPickerSource> = buildList {
    if (photoPickerAvailable) {
        add(CoverPickerSource.PHOTO_PICKER)
    }
    if (galleryIntentResolvable) {
        add(CoverPickerSource.GALLERY_ACTION_PICK)
    }
    add(CoverPickerSource.DOCUMENT_FALLBACK)
}

internal fun buildGalleryPickImageIntent(): Intent =
    Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
        type = "image/*"
    }
