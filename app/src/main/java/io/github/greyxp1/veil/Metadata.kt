package io.github.greyxp1.veil

import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val EXIF_DATE = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss", Locale.US)
private val EXIF_OFFSET = DateTimeFormatter.ofPattern("xxx", Locale.US)

// MP4 dates count seconds from 1904.
private const val MP4_EPOCH = 2_082_844_800L

/** The details of a file that Veil can change. Only files with [writableExif] hold more than a name and date. */
data class Metadata(
    val name: String,
    val date: Long,
    val location: Pair<Double, Double>? = null,
    val make: String = "",
    val model: String = "",
    val description: String = "",
)

/** Whether [ExifInterface] can rewrite the EXIF data of this format. */
val Media.writableExif get() = mime == "image/jpeg" || mime == "image/png" || mime == "image/webp"

fun ExifInterface.text(tag: String) = getAttribute(tag)?.trim().orEmpty()

fun ExifInterface.location() = latLong?.let { it[0] to it[1] }

fun readMetadata(media: Media, file: File): Metadata {
    if (!media.writableExif) return Metadata(media.name, media.date)
    val exif = ExifInterface(file)
    return Metadata(
        media.name,
        media.date,
        exif.location(),
        exif.text(ExifInterface.TAG_MAKE),
        exif.text(ExifInterface.TAG_MODEL),
        exif.text(ExifInterface.TAG_IMAGE_DESCRIPTION),
    )
}

/**
 * Writes everything but the name and preserves the modified time unless the date was explicitly edited.
 */
fun writeMetadata(media: Media, file: File, cacheDir: File, old: Metadata, new: Metadata) {
    if (new.copy(name = old.name) == old) return
    val modified = if (new.date != old.date) new.date else file.lastModified()
    when {
        media.video -> setMp4Date(file, new.date)
        media.writableExif -> rewriteExif(file, cacheDir) { updateMetadata(old, new) }
        else -> patchExifDate(file, new.date)
    }
    if (!file.setLastModified(modified)) throw IOException("Couldn't set the modified time")
}

private fun ExifInterface.updateMetadata(old: Metadata, new: Metadata) {
    if (new.date != old.date) {
        val date = local(new.date)
        setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, EXIF_DATE.format(date))
        setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, EXIF_DATE.format(date))
        setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, EXIF_OFFSET.format(date))
        setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, EXIF_OFFSET.format(date))
        setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, null)
        setAttribute(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, null)
    }
    if (new.location != old.location) {
        val place = new.location
        if (place != null) {
            setLatLong(place.first, place.second)
        } else {
            for (tag in listOf(
                ExifInterface.TAG_GPS_LATITUDE,
                ExifInterface.TAG_GPS_LATITUDE_REF,
                ExifInterface.TAG_GPS_LONGITUDE,
                ExifInterface.TAG_GPS_LONGITUDE_REF,
            )) setAttribute(tag, null)
        }
    }
    if (new.make != old.make) setAttribute(ExifInterface.TAG_MAKE, new.make.ifEmpty { null })
    if (new.model != old.model) setAttribute(ExifInterface.TAG_MODEL, new.model.ifEmpty { null })
    if (new.description != old.description) {
        setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, new.description.ifEmpty { null })
    }
}

/** Edits a copy first, so a file [ExifInterface] can't rewrite is left untouched. */
fun rewriteExif(file: File, cacheDir: File, edit: ExifInterface.() -> Unit) {
    val copy = File.createTempFile("exif", null, cacheDir)
    try {
        file.copyTo(copy, overwrite = true)
        ExifInterface(copy).apply {
            edit()
            saveAttributes()
        }
        copy.writeInto(file)
    } finally {
        copy.delete()
    }
}

private fun local(millis: Long): OffsetDateTime = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toOffsetDateTime()

/** Overwrites the date in formats such as HEIC that [ExifInterface] reads but can't rewrite, where it has a fixed length. */
private fun patchExifDate(file: File, millis: Long) = RandomAccessFile(file, "rw").use { out ->
    val exif = runCatching { ExifInterface(file) }.getOrNull() ?: return@use
    val date = local(millis)
    for ((tag, value) in listOf(
        ExifInterface.TAG_DATETIME_ORIGINAL to EXIF_DATE.format(date),
        ExifInterface.TAG_DATETIME_DIGITIZED to EXIF_DATE.format(date),
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL to EXIF_OFFSET.format(date),
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED to EXIF_OFFSET.format(date),
    )) {
        val (start, length) = exif.getAttributeRange(tag) ?: continue
        if (length < value.length) continue
        out.seek(start)
        out.writeBytes(value)
    }
}

/** Overwrites the creation dates in an MP4 or QuickTime file's headers. Other containers have none of these boxes. */
private fun setMp4Date(file: File, millis: Long) = RandomAccessFile(file, "rw").use { out ->
    val seconds = millis / 1000 + MP4_EPOCH
    fun walk(start: Long, end: Long) {
        var at = start
        while (at + 8 <= end) {
            out.seek(at)
            val short = out.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also(out::readFully).toString(Charsets.ISO_8859_1)
            val size = when (short) {
                0L -> end - at
                1L -> out.readLong()
                else -> short
            }
            val body = out.filePointer
            if (size < body - at || size > end - at) return
            when (type) {
                "moov", "trak", "mdia" -> walk(body, at + size)
                "mvhd", "tkhd", "mdhd" -> {
                    val wide = out.readByte().toInt() == 1
                    out.skipBytes(3)
                    if (wide) out.writeLong(seconds) else out.writeInt(seconds.toInt())
                }
            }
            at += size
        }
    }
    walk(0, out.length())
}

// What describes the encoded picture rather than the photo, which the new file has its own values for.
private val PICTURE_TAGS = Regex(
    "Orientation|Xmp|MakerNote|ImageWidth|ImageLength|Pixel.Dimension|Thumbnail.*|JPEGInterchangeFormat.*|Strip.*|RowsPerStrip|" +
        "Compression|BitsPerSample|SamplesPerPixel|PhotometricInterpretation|PlanarConfiguration|YCbCr.*|TransferFunction|ColorSpace|" +
        "CompressedBitsPerPixel|ComponentsConfiguration|ReferenceBlackWhite|WhitePoint|PrimaryChromaticities|NewSubfileType|SubfileType|" +
        "DNGVersion|DefaultCropSize|PreviewImage.*|AspectFrame|Sensor.*Border|JpgFromRaw",
)

/** Copies the details of a photo, such as its date, place and camera, to an edited version encoded from scratch. */
fun copyExif(from: File, to: File) {
    val old = ExifInterface(from)
    ExifInterface(to).apply {
        // ExifInterface has no list of its tags, so proguard-rules.pro keeps these constants.
        for (field in ExifInterface::class.java.fields) {
            val tag = if (field.name.startsWith("TAG_")) field.get(null) as String else continue
            if (!tag.matches(PICTURE_TAGS)) old.getAttribute(tag)?.let { setAttribute(tag, it) }
        }
        resetOrientation()
        saveAttributes()
    }
}
