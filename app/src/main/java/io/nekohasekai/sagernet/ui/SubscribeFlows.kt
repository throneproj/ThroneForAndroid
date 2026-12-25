package io.nekohasekai.sagernet.ui

import android.content.Context
import android.net.Uri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.GroupRepo
import io.nekohasekai.sagernet.databinding.LayoutRouteRemotePromptBinding
import io.nekohasekai.sagernet.databinding.LayoutSubscribeChoiceBinding
import io.nekohasekai.sagernet.group.SubscriptionClient
import io.nekohasekai.sagernet.group.SubscriptionClient.ImportFile
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.byteOrderMark
import io.nekohasekai.sagernet.ktx.decodeText
import io.nekohasekai.sagernet.ktx.displayName
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readCapped
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.outbound.`import`.ProfileImport
import io.nekohasekai.sagernet.ui.route.RouteImports
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

/**
 * The desktop's import entry points (mainwindow_deeplink.cpp): pasted, scanned or shared text
 * (import_or_handle_deeplink, import_text), the throne:// deep links and the "Add this subscription?" prompt.
 * Imports go to group [gid] of each call, the current group when it is negative; an archived group takes none
 * (importTargetAccepted).
 */
object SubscribeFlows {

    private const val MAX_IMPORT_FILE_SIZE = 50L * 1024 * 1024

    /** Text from the clipboard, a share or a link, into [gid] (current group when negative). */
    fun importText(activity: MainActivity, text: String, gid: Long = -1L) = importTexts(activity, listOf(text), gid)

    /** Several texts at once (importFromFiles), such as the QR codes of several pictures. */
    fun importTexts(activity: MainActivity, texts: List<String>, gid: Long = -1L) =
        importPayloads(activity, texts.map { ImportFile(it.trim()) }.filter { it.text.isNotEmpty() }, gid)

    /** "Add this subscription?" with the "Auto update" checkbox (throne://addsub, clash://install-config). */
    private fun addSubscription(activity: MainActivity, link: String, name: String) {
        val groupName = name.trim().ifEmpty { hostOf(link) }
        val binding = LayoutRouteRemotePromptBinding.inflate(activity.layoutInflater)
        binding.message.text = activity.getString(R.string.grp_add_subscription_prompt, groupName, link)
        binding.autoUpdate.setText(R.string.grp_auto_update)
        binding.autoUpdate.isChecked = true
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.grp_add_subscription)
            .setView(binding.root)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                subscribe(activity, link, groupName, binding.autoUpdate.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** A wrapped subscription link: the refusal as a warning, else "Add this subscription?". */
    private fun addWrapped(activity: MainActivity, wrapped: ProfileImport.WrappedSubscription) {
        if (wrapped.refusal.isNotEmpty()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.grp_add_subscription)
                .setMessage(wrapped.refusal)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        addSubscription(activity, wrapped.url, wrapped.name)
    }

    /**
     * importFromFiles for files picked, opened or shared (backups already taken out): each file's text, or each entry
     * of a zip (Android extra), named after its file; URLs and deep links on their own, the rest as one import. What
     * cannot be read is logged, and shown only when nothing else is left to import.
     */
    fun importUris(activity: MainActivity, uris: List<Uri>, gid: Long = -1L) {
        if (uris.isEmpty()) return
        runOnDefaultDispatcher {
            val target = if (gid > 0) gid else GroupRepo.currentId()
            val payloads = ArrayList<ImportFile>()
            val problems = ArrayList<String>()
            for (uri in uris) readPayloads(activity, uri, payloads, problems)
            for (problem in problems) Logs.w(problem)
            if (payloads.isNotEmpty()) {
                onMainDispatcher { importPayloads(activity, payloads, target) }
            } else {
                val title = if (problems.size == 1) "" else activity.getString(R.string.validation_import_title)
                SubscriptionClient.post(SubscriptionClient.Report(target, title, problems.joinToString("\n")))
            }
        }
    }

    /** Each lone link that [promptFor] knows gets its prompt, the rest is one import. */
    private fun importPayloads(activity: MainActivity, payloads: List<ImportFile>, gid: Long) {
        // A rotation while a cloud file was read has replaced the window.
        val window = listOf(activity, MessageStore.getCurrentActivity()).firstOrNull { it?.isDestroyed == false }
        val documents = payloads.filter { payload ->
            val prompt = promptFor(payload.text, gid)
            if (window != null) prompt?.invoke(window)
            prompt == null
        }
        if (documents.isNotEmpty()) SubscriptionClient.importFiles(documents, gid)
    }

    // ------------------------------------------------------------------------------------------------ flows

    /** import_or_handle_deeplink: how to ask about a lone subscription, route or web link; null for what is imported as text. */
    private fun promptFor(text: String, gid: Long): ((MainActivity) -> Unit)? {
        // A mail breaks a long routing link over several lines.
        val brokenRouteLink = RouteImports.isRouteLink(text) && text.indexOf("://") == text.lastIndexOf("://")
        if (text.contains('\n') && !brokenRouteLink) return null
        // Another app's subscription link (happ://add/..., *://install-config?url=...) is added like throne://addsub.
        val wrapped = ProfileImport.unwrapSubscriptionLink(text)
        val command = Uri.parse(text).host.orEmpty()
        return when {
            !wrapped.none -> { window -> addWrapped(window, wrapped) }
            text.startsWith("http://") || text.startsWith("https://") -> { window -> chooseUrlImport(window, text, gid) }
            RouteImports.isRouteLink(text) -> { window -> window.importRouteLink(text) }
            !text.startsWith("throne://") || command.equals("add", ignoreCase = true) -> null
            else -> { window ->
                val message = window.getString(R.string.grp_unknown_deeplink, command)
                Logs.w(message)
                window.snackbar(message).show()
            }
        }
    }

    /** import_text: "url detected" → ImportUrl into the group / SubscribeUrl / the URL as an HTTP proxy link. */
    private fun chooseUrlImport(activity: MainActivity, url: String, gid: Long) {
        val binding = LayoutSubscribeChoiceBinding.inflate(activity.layoutInflater)
        binding.message.text = activity.getString(R.string.grp_how_to_update, url)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.grp_url_detected)
            .setView(binding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        binding.addProfiles.setOnClickListener {
            dialog.dismiss()
            SubscriptionClient.importUrl(url, gid)
        }
        binding.newGroup.setOnClickListener {
            dialog.dismiss()
            subscribe(activity, url, hostOf(url), true)
        }
        binding.httpProxy.setOnClickListener {
            dialog.dismiss()
            SubscriptionClient.importFiles(listOf(ImportFile(url)), gid)
        }
    }

    /** SubscribeUrl, then SubscriptionNewGroup(gid): the new group is focused on creation, not when its download ends. */
    private fun subscribe(activity: MainActivity, url: String, name: String, autoUpdate: Boolean) {
        runOnDefaultDispatcher {
            val gid = SubscriptionClient.subscribeUrl(url, name, autoUpdate)
            if (gid > 0) {
                GroupRepo.setCurrent(gid)
                onMainDispatcher { activity.showGroup(gid) }
            }
        }
    }

    private fun hostOf(url: String): String = Uri.parse(url).host.orEmpty()

    // ------------------------------------------------------------------------------------------------ files

    private class ImportFileException(message: String) : Exception(message)

    /** QFileInfo::completeBaseName: the file name without its directory and last extension ("a.b.ovpn" → "a.b"). */
    fun fileBaseName(path: String): String = path.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')

    /** The documents of [uri] into [payloads], or why not into [problems]. */
    private fun readPayloads(context: Context, uri: Uri, payloads: MutableList<ImportFile>, problems: MutableList<String>) {
        val displayName = uri.displayName() ?: uri.lastPathSegment?.takeIf { uri.scheme == "file" }
        val name = displayName ?: uri.lastPathSegment ?: uri.toString()
        try {
            val bytes = app.contentResolver.openInputStream(uri)!!.use { readCapped(context, it, name) }
            if (isZip(bytes)) {
                readZip(context, bytes, name, payloads, problems)
                return
            }
            val text = decodeImportedText(bytes)?.trim()
            if (text.isNullOrEmpty()) problems.add(context.getString(R.string.grp_file_not_readable, name))
            else payloads.add(ImportFile(text, displayName?.let(::fileBaseName).orEmpty()))
        } catch (e: Exception) {
            Logs.w(e)
            problems.add((e as? ImportFileException)?.message ?: context.getString(R.string.grp_file_cannot_open, name))
        }
    }

    /** At most [limit] bytes of [input]; more throws, naming [name]. */
    private fun readCapped(context: Context, input: InputStream, name: String, limit: Long = MAX_IMPORT_FILE_SIZE): ByteArray =
        input.readCapped(limit) ?: throw ImportFileException(context.getString(R.string.grp_file_too_large, name))

    /** A local file header, or the end record of an empty archive. */
    private fun isZip(bytes: ByteArray): Boolean = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() &&
        bytes[1] == 'K'.code.toByte() && (bytes[2].toInt() == 3 && bytes[3].toInt() == 4 || bytes[2].toInt() == 5 && bytes[3].toInt() == 6)

    /** Each entry of the zip [name] as a file of its own, named after the entry; macOS metadata is skipped. */
    private fun readZip(context: Context, bytes: ByteArray, name: String, payloads: MutableList<ImportFile>, problems: MutableList<String>) {
        val found = ArrayList<ImportFile>()
        val unreadable = ArrayList<String>()
        try {
            readZipEntries(context, bytes, name, Charsets.UTF_8, found, unreadable)
        } catch (_: IllegalArgumentException) {
            // Entry names in a legacy code page (no UTF-8 flag) do not decode as UTF-8; a single-byte charset reads any.
            found.clear()
            unreadable.clear()
            readZipEntries(context, bytes, name, Charsets.ISO_8859_1, found, unreadable)
        }
        payloads.addAll(found)
        problems.addAll(unreadable)
        if (found.isEmpty() && unreadable.isEmpty()) problems.add(context.getString(R.string.grp_file_not_readable, name))
    }

    private fun readZipEntries(
        context: Context, bytes: ByteArray, name: String, charset: Charset,
        found: MutableList<ImportFile>, unreadable: MutableList<String>,
    ) {
        // The cap covers the inflated total, so a zip bomb stops at it.
        var total = 0L
        ZipInputStream(ByteArrayInputStream(bytes), charset).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val path = entry.name
                val base = path.substringAfterLast('/').substringAfterLast('\\')
                if (entry.isDirectory || base.isEmpty() || base.startsWith("._") || path.startsWith("__MACOSX/")) continue
                val data = readCapped(context, zip, name, MAX_IMPORT_FILE_SIZE - total)
                total += data.size
                val text = decodeImportedText(data)?.trim()
                if (text.isNullOrEmpty()) unreadable.add(context.getString(R.string.grp_file_not_readable, "$name/$path"))
                else found.add(ImportFile(text, fileBaseName(path)))
            }
        }
    }

    /** A BOM names the encoding (and is dropped); otherwise text with NULs or many control bytes is not a config. */
    private fun decodeImportedText(bytes: ByteArray): String? {
        if (byteOrderMark(bytes) != null) return decodeText(bytes)
        val sample = minOf(bytes.size, 8192)
        var control = 0
        for (i in 0 until sample) {
            val c = bytes[i].toInt() and 0xFF
            if (c == 0) return null
            if (c < 0x20 && c != '\t'.code && c != '\n'.code && c != '\r'.code && c != 0x0B && c != 0x0C && c != 0x1B) control++
        }
        if (control * 20 > sample) return null
        return String(bytes, Charsets.UTF_8)
    }
}
