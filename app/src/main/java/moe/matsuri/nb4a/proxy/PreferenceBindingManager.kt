package moe.matsuri.nb4a.proxy

class PreferenceBindingManager {
    val items = mutableListOf<PreferenceBinding>()

    fun add(b: PreferenceBinding): PreferenceBinding {
        items.add(b)
        return b
    }

    fun text(path: String, cacheName: String = path, raw: Boolean = false) =
        add(PreferenceBinding(Type.Text, path).apply { this.cacheName = cacheName; this.raw = raw })

    fun int(path: String, blankZero: Boolean = false) =
        add(PreferenceBinding(Type.TextToInt, path).apply { this.blankZero = blankZero })

    fun bool(path: String, cacheName: String = path) =
        add(PreferenceBinding(Type.Bool, path).apply { this.cacheName = cacheName })

    fun tri(path: String, unspecifiedPath: String, cacheName: String = path) =
        add(PreferenceBinding(Type.TriState, path, unspecifiedField = unspecifiedPath).apply { this.cacheName = cacheName })

    fun defaultableText(path: String, unspecifiedPath: String, cacheName: String = path) =
        add(PreferenceBinding(Type.DefaultableText, path, unspecifiedField = unspecifiedPath).apply { this.cacheName = cacheName })

    /** A [Type.MuxState] menu keyed [cacheName] over the model object at [path]. */
    @Suppress("UNCHECKED_CAST")
    fun <S> muxState(path: String, rows: CustomRows<S>, cacheName: String = "$path.enabled") =
        add(PreferenceBinding(Type.MuxState, path).apply {
            this.cacheName = cacheName
            customRows = rows as CustomRows<Any?>
        })

    fun fromCacheAll(bean: Any) {
        items.forEach {
            it.bean = bean
            it.fromCache()
        }
    }

    fun writeToCacheAll(bean: Any) {
        items.forEach {
            it.bean = bean
            it.writeToCache()
        }
    }

}
