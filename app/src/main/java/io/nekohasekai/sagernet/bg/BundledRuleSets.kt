package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.outbound.config.ConfigGenerator
import java.io.File
import java.io.IOException

/**
 * The route presets' built-in rule-sets CI bundles into the assets (`rule-sets/<tag>.srs`, the desktop's
 * script/fetch_rulesets.sh), unpacked into the core's working dir once per install of the app; the config names them
 * as initial_path.
 */
object BundledRuleSets {

    private const val ASSETS = "rule-sets"
    private const val SUFFIX = ".srs"

    private val coreDir: File get() = File(app.filesDir, CoreRuntime.WORKING_DIR)
    private val dir: File get() = File(coreDir, ConfigGenerator.BUNDLED_RULE_SET_DIR)
    private val stamp: File get() = File(coreDir, "${ConfigGenerator.BUNDLED_RULE_SET_DIR}.stamp")

    /** Blocking; the tags with an unpacked copy. Never fails the start: on a failure the sets download as before. */
    fun install(): Set<String> {
        val temp = File(coreDir, "${ConfigGenerator.BUNDLED_RULE_SET_DIR}.unpack")
        try {
            val version = AppInstall.version
            if (dir.isDirectory && stamp.readTextOrNull() == version) return unpacked()
            val names = app.assets.list(ASSETS).orEmpty().filter { it.endsWith(SUFFIX) }
            temp.deleteRecursively()
            temp.mkdirs()
            for (name in names) {
                app.assets.open("$ASSETS/$name").use { input -> File(temp, name).outputStream().use { input.copyTo(it) } }
            }
            dir.deleteRecursively()
            if (!temp.renameTo(dir)) throw IOException("cannot rename ${temp.path} to ${dir.path}")
            stamp.writeText(version)
            if (names.isNotEmpty()) Logs.i("rule-sets: unpacked ${names.size} bundled sets")
        } catch (e: Exception) {
            Logs.w("rule-sets: unpacking the bundled sets failed: ${e.readableMessage}")
            temp.deleteRecursively()
        }
        return unpacked()
    }

    private fun unpacked(): Set<String> = dir.list().orEmpty()
        .filter { it.endsWith(SUFFIX) }
        .mapTo(HashSet()) { it.removeSuffix(SUFFIX) }

    private fun File.readTextOrNull(): String? = try {
        readText()
    } catch (e: IOException) {
        null
    }
}
