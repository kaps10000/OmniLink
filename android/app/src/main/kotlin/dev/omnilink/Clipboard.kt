package dev.omnilink

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import dev.omnilink.net.Handler
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Outcome
import dev.omnilink.net.Partial
import dev.omnilink.net.Progress
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ClipboardText
import dev.omnilink.protocol.v1.FileOffer
import dev.omnilink.protocol.v1.clipboardSync
import dev.omnilink.protocol.v1.clipboardText
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Senders drop text over this size (UTF-8) rather than truncating it. */
const val MAX_CLIPBOARD_BYTES = 256 * 1024

/** Images on the clipboard (feature 2.2 images) travel as file transfers; larger ones are not sent or accepted. */
const val MAX_CLIPBOARD_IMAGE = 32L * 1024 * 1024

/** Image types sent and accepted, as the desktop does. */
val CLIPBOARD_IMAGE_TYPES = listOf("image/png", "image/jpeg", "image/webp", "image/gif")

/** Why a computer's clipboard image offer is refused, or null if it may be received. */
fun imageRefusal(syncOn: Boolean, mimeType: String, size: Long): String? = when {
    !syncOn -> "clipboard sync is off"
    mimeType !in CLIPBOARD_IMAGE_TYPES -> "not an image type for the clipboard"
    size <= 0 || size > MAX_CLIPBOARD_IMAGE -> "the image is over 32 MiB"
    else -> null
}

/** The extra password managers set on a ClipDescription; ClipDescription.EXTRA_IS_SENSITIVE from API 33. */
private const val IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * Clipboard sync (feature 2.2), opt-in per desktop. With it on, text the
 * desktop copies lands on the phone's clipboard, and the user can send the
 * phone's clipboard (or shared text) to it.
 *
 * Android 10+ lets only the focused app read the clipboard, so the phone
 * never watches it: [SendClipboardActivity] reads it when the user asks,
 * from the notification action or the Quick Settings tile. Writing has no
 * such limit and happens straight from the service.
 */
class Clipboard(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: entries of unpaired devices stay until the process ends; sends
    // skip them because they are no longer in app.paired.
    private val links = ConcurrentHashMap<String, Link>()

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.whileConnected {
            clipboardSetting(app.paired, deviceId).collect { link.send(Types.CLIPBOARD_SYNC, clipboardSync { enabled = it }) }
        }
        link.on(Types.CLIPBOARD_TEXT, clipboardReceiver({ enabled(deviceId) }) { text ->
            app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("OmniLink", text))
        })
    }

    private fun enabled(deviceId: String) = app.paired.value.any { it.id == deviceId && it.clipboardSync }

    private val imageDir get() = File(app.cacheDir, "clipboard").apply { mkdirs() }

    /** Where a computer's clipboard image is received; throws (refusing it) unless sync is on and it is a small image. */
    fun partial(deviceId: String, offer: FileOffer): Partial {
        imageRefusal(enabled(deviceId), offer.mimeType, offer.size)?.let { throw IOException(it) }
        val ext = when (offer.mimeType) { "image/jpeg" -> "jpg"; "image/webp" -> "webp"; "image/gif" -> "gif"; else -> "png" }
        val hex = offer.sha256.toByteArray().joinToString("") { "%02x".format(it) }.take(16)
        val whole = File(imageDir, "pasted-$hex.$ext")
        return CachePartial(File(imageDir, "pasted-$hex.part"), whole)
    }

    /** A clipboard image transfer changed: a received one goes on the clipboard; the outcome shows as a Toast. */
    fun imageProgress(computer: String, p: Progress) {
        when (val outcome = p.outcome) {
            null, Outcome.Cancelled -> {}
            is Outcome.Received -> {
                val file = File(outcome.location)
                imageDir.listFiles()?.filter { it != file && it.name.startsWith("pasted-") }?.forEach { it.delete() }
                val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
                app.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newUri(app.contentResolver, "OmniLink image", uri))
                app.toast("Image from $computer copied")
            }
            Outcome.Sent -> app.toast("Image copied to $computer")
            is Outcome.Failed -> app.toast(
                if (p.incoming) "Could not copy the image from $computer: ${outcome.reason}"
                else "Could not copy the image to $computer: ${outcome.reason}",
            )
        }
    }

    /**
     * Sends the image at [uri] (from this phone's clipboard) to every connected computer with clipboard sync on.
     * Blocking: it copies the image into the cache first, while the clipboard's read grant lasts.
     */
    fun sendImage(uri: android.net.Uri, mimeType: String) {
        val states = app.linkStates.value
        val targets = app.paired.value.filter { it.clipboardSync && states[it.id] is LinkState.Connected }
        if (targets.isEmpty()) return app.toast("No computer with clipboard sync is connected")
        val file = try {
            copyImage(uri, mimeType)
        } catch (e: Exception) {
            return app.toast(e.message ?: "Could not read the image")
        }
        val started = app.files.sendClipboardImage(file, mimeType, targets.map { it.id })
        if (started == 0) app.toast("Could not reach ${targets.joinToString { it.name }}")
    }

    /**
     * Sends a screenshot just taken to the clipboard of [deviceIds] (those with screenshots to the clipboard on),
     * quietly: the transfer notification shows it. Blocking; on the photos worker.
     */
    fun sendScreenshot(uri: android.net.Uri, mimeType: String, deviceIds: List<String>) {
        val file = try {
            copyImage(uri, mimeType)
        } catch (e: Exception) {
            Log.w("OmniLink", "screenshot not sent: ${e.message}")
            return
        }
        app.files.sendClipboardImage(file, mimeType, deviceIds)
    }

    /** Copies the image at [uri] into the cache, replacing the last one copied; throws with a message to show. */
    private fun copyImage(uri: android.net.Uri, mimeType: String): File {
        val ext = when (mimeType) { "image/jpeg" -> "jpg"; "image/webp" -> "webp"; "image/gif" -> "gif"; else -> "png" }
        imageDir.listFiles()?.filter { it.name.startsWith("copied-") }?.forEach { it.delete() }
        val file = File(imageDir, "copied-${System.currentTimeMillis()}.$ext")
        try {
            val input = app.contentResolver.openInputStream(uri) ?: throw IOException("the image cannot be read")
            val copied = input.use { from -> FileOutputStream(file).use { to -> copyAtMost(from, to, MAX_CLIPBOARD_IMAGE + 1) } }
            if (copied > MAX_CLIPBOARD_IMAGE) throw IOException("Not sent: the image is over 32 MiB")
        } catch (e: IOException) {
            file.delete()
            throw e
        } catch (e: Exception) {
            file.delete()
            throw IOException("Could not read the image: ${e.message}", e)
        }
        return file
    }

    /** Sends [text] to every connected desktop with clipboard sync on, reporting the outcome in a Toast. */
    fun send(text: CharSequence?, sensitive: Boolean) {
        refusal(text, sensitive)?.let { return app.toast(it) }
        val states = app.linkStates.value
        val targets = app.paired.value.filter { it.clipboardSync && states[it.id] is LinkState.Connected }
        if (targets.isEmpty()) return app.toast("No computer with clipboard sync is connected")
        val message = clipboardText { this.text = text.toString() }
        scope.launch {
            val sent = targets.filter { device ->
                try {
                    links[device.id]?.send(Types.CLIPBOARD_TEXT, message) != null
                } catch (e: IOException) {
                    Log.w("OmniLink", "clipboard to ${device.name} failed", e)
                    false
                }
            }
            app.toast(
                if (sent.isEmpty()) "Could not reach ${targets.joinToString { it.name }}"
                else "Sent to ${sent.joinToString { it.name }}",
            )
        }
    }
}

/** Copies at most [limit] bytes; returns how many. */
private fun copyAtMost(from: java.io.InputStream, to: java.io.OutputStream, limit: Long): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (total < limit) {
        val n = from.read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
        if (n < 0) break
        to.write(buffer, 0, n)
        total += n
    }
    return total
}

/** A clipboard image being received into the cache; committed by renaming. */
private class CachePartial(private val part: File, private val whole: File) : Partial {
    init {
        FileOutputStream(part).close()
    }

    override val length get() = part.length()
    override fun read() = part.inputStream()
    override fun append() = FileOutputStream(part, true)
    override fun commit(): String {
        if (!part.renameTo(whole)) throw IOException("cannot store the image")
        return whole.path
    }

    override fun discard() {
        part.delete()
    }
}

/** Shows a short Toast from any thread. */
fun OmniLinkApp.toast(text: String) = mainExecutor.execute { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }

/** Whether clipboard sync is on for [deviceId]: the current value, then each change. */
fun clipboardSetting(paired: Flow<List<PairedDevice>>, deviceId: String): Flow<Boolean> =
    paired.map { list -> list.any { it.id == deviceId && it.clipboardSync } }.distinctUntilChanged()

/** Applies incoming ClipboardText only while [enabled]; text from a desktop with sync off is dropped. */
fun clipboardReceiver(enabled: () -> Boolean, apply: (String) -> Unit): Handler = { envelope ->
    val text = ClipboardText.parseFrom(envelope.payload).text
    if (enabled()) apply(text)
}

/** Why [text] must not be sent, as a Toast message, or null if it may be. */
fun refusal(text: CharSequence?, sensitive: Boolean): String? = when {
    sensitive -> "Not sent: the clipboard content is marked sensitive"
    text.isNullOrEmpty() -> "There is no text to send"
    text.toString().encodeToByteArray().size > MAX_CLIPBOARD_BYTES -> "Not sent: the text is over 256 KiB"
    else -> null
}

/**
 * Reads the clipboard and sends it. Invisible: it exists because only the
 * focused app may read the clipboard, and focus arrives after onResume, so
 * the read happens in [onWindowFocusChanged]. Not exported: other apps must
 * not be able to make it send the clipboard.
 */
class SendClipboardActivity : Activity() {
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || isFinishing) return
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val app = application as OmniLinkApp
        val sensitive = clip?.description?.extras?.getBoolean(IS_SENSITIVE) == true
        // ponytail: the first item only; multi-item clips are rare for text.
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val uri = item?.uri
        val type = uri?.let { runCatching { contentResolver.getType(it) }.getOrNull() }
        if (!sensitive && uri != null && type in CLIPBOARD_IMAGE_TYPES) {
            // Read while this activity holds focus (and the clipboard's grant), off the main thread.
            kotlin.concurrent.thread {
                try {
                    app.clipboard.sendImage(uri, type!!)
                } finally {
                    runOnUiThread { finish() }
                }
            }
            return
        }
        app.clipboard.send(item?.coerceToText(this), sensitive)
        finish()
    }

    companion object {
        fun intent(context: Context) = Intent(context, SendClipboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Quick Settings tile "Send clipboard". */
class ClipboardTile : TileService() {
    override fun onClick() {
        val intent = SendClipboardActivity.intent(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
