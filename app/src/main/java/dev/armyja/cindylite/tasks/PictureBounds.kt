package dev.armyja.cindylite.tasks

/** On an IO/Default dispatcher, inspect the oriented bounds without allocating a bitmap. */
internal fun readPictureBounds(bytes: ByteArray): PictureSize? {
    return try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val swapped = if (bounds.outMimeType in setOf("image/jpeg", "image/heif", "image/heic", "image/webp")) {
            bytes.inputStream().use {
                val exif = androidx.exifinterface.media.ExifInterface(it)
                exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1) in
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE..androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
            }
        } else false
        if (swapped) PictureSize.of(bounds.outHeight, bounds.outWidth)
        else PictureSize.of(bounds.outWidth, bounds.outHeight)
    } catch (_: java.io.IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}
