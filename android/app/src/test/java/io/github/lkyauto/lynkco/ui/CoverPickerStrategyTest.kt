package io.github.lkyauto.lynkco.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverPickerStrategyTest {

    @Test
    fun bothAvailablePrefersPhotoPickerThenGalleryThenDocument() {
        assertEquals(
            listOf(
                CoverPickerSource.PHOTO_PICKER,
                CoverPickerSource.GALLERY_ACTION_PICK,
                CoverPickerSource.DOCUMENT_FALLBACK
            ),
            resolveCoverPickerOrder(photoPickerAvailable = true, galleryIntentResolvable = true)
        )
    }

    @Test
    fun photoPickerOnlySkipsGalleryAndKeepsDocumentFallback() {
        assertEquals(
            listOf(
                CoverPickerSource.PHOTO_PICKER,
                CoverPickerSource.DOCUMENT_FALLBACK
            ),
            resolveCoverPickerOrder(photoPickerAvailable = true, galleryIntentResolvable = false)
        )
    }

    @Test
    fun galleryOnlyPrefersGalleryThenDocumentFallback() {
        assertEquals(
            listOf(
                CoverPickerSource.GALLERY_ACTION_PICK,
                CoverPickerSource.DOCUMENT_FALLBACK
            ),
            resolveCoverPickerOrder(photoPickerAvailable = false, galleryIntentResolvable = true)
        )
    }

    @Test
    fun neitherAvailableFallsBackToDocumentPicker() {
        assertEquals(
            listOf(CoverPickerSource.DOCUMENT_FALLBACK),
            resolveCoverPickerOrder(photoPickerAvailable = false, galleryIntentResolvable = false)
        )
    }
}
