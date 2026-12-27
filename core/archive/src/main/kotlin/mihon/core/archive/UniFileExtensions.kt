package mihon.core.archive

import android.content.Context
import android.os.ParcelFileDescriptor
import com.hippo.unifile.UniFile

internal fun UniFile.openFileDescriptor(context: Context, mode: String): ParcelFileDescriptor =
    context.contentResolver.openFileDescriptor(uri, mode) ?: error("Failed to open file descriptor: ${filePath ?: uri}")

fun UniFile.archiveReader(context: Context, indexEntries: Boolean = false) =
    openFileDescriptor(context, "r").use { ArchiveReader(it, indexEntries) }

fun UniFile.epubReader(context: Context) = EpubReader(archiveReader(context))

/** Check a newly written ZIP before publishing it, without decompressing every embedded image. */
fun UniFile.verifyZipEntries(context: Context, expectedSizes: Map<String, Long>) {
    ParcelFileDescriptor.AutoCloseInputStream(openFileDescriptor(context, "r")).use { input ->
        val entries = checkNotNull(ZipCentralDirectory.read(input.channel)) { "Incomplete chapter ZIP" }
        check(
            entries.size == expectedSizes.size &&
                entries.associate { it.name to it.size } == expectedSizes,
        ) { "Chapter ZIP does not match staged files" }
    }
}
