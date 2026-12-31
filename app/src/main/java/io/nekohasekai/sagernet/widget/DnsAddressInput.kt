package io.nekohasekai.sagernet.widget

import android.content.Context
import android.text.InputType
import android.text.TextUtils
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Filter
import android.widget.Filterable
import android.widget.TextView
import androidx.appcompat.widget.AppCompatMultiAutoCompleteTextView
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.config.DnsServers

/**
 * A field for DNS addresses, several of them separated by commas or line breaks, that completes the one being typed:
 * its scheme, the DoH path, and servers already known (DnsAddressCompleter.cpp).
 */
class DnsAddressInput(context: Context, attrs: AttributeSet?) :
    AppCompatMultiAutoCompleteTextView(context, attrs, R.attr.editTextStyle) {

    /** The servers to offer. */
    var known: List<String> = emptyList()

    /** Servers listed elsewhere, which are not offered; those in the text are left out anyway. */
    var taken: List<String> = emptyList()

    private val suggestions = Suggestions()

    init {
        threshold = 1
        setTokenizer(Addresses)
        setAdapter(suggestions)
        // A bare scheme goes on to its servers.
        setOnItemClickListener { _, _, _, _ ->
            post { if (text.substring(0, selectionEnd.coerceAtLeast(0)).endsWith("://")) suggestMore() }
        }
    }

    /** Only at the end of an address: a pick replaces what stands before the cursor. */
    override fun enoughToFilter(): Boolean {
        val end = selectionEnd
        return selectionStart == end && end >= 0 && Addresses.findTokenEnd(text, end) == end && super.enoughToFilter()
    }

    /** On the spot, where the base would ask the adapter's filter on a thread of its own. */
    override fun performFiltering(text: CharSequence, start: Int, end: Int, keyCode: Int) {
        suggest(text, start, end)
        onFilterComplete(suggestions.count)
    }

    private fun suggestMore() {
        val end = selectionEnd
        if (!enoughToFilter()) return
        suggest(text, Addresses.findTokenStart(text, end), end)
        if (suggestions.count > 0 && hasFocus() && hasWindowFocus()) showDropDown()
    }

    private fun suggest(text: CharSequence, start: Int, end: Int) {
        val others = DnsServers.splitDnsAddresses((text.substring(0, start) + "," + text.substring(end)).replace('\n', ','))
        suggestions.show(dnsAddressCompletions(text.substring(start, end).trim(), known, taken + others))
    }

    override fun showDropDown() {
        // Under the line being typed instead of under the whole field.
        val shown = layout
        dropDownVerticalOffset = if (shown == null || inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) 0
        else totalPaddingTop + shown.getLineBottom(shown.getLineForOffset(selectionEnd.coerceAtLeast(0))) - scrollY - height
        super.showDropDown()
    }

    private object Addresses : Tokenizer {
        private fun splits(c: Char) = c == ',' || c == '\n'

        override fun findTokenStart(text: CharSequence, cursor: Int): Int {
            var at = cursor
            while (at > 0 && !splits(text[at - 1])) at--
            while (at < cursor && text[at].isWhitespace()) at++
            return at
        }

        override fun findTokenEnd(text: CharSequence, cursor: Int): Int {
            var at = cursor
            while (at < text.length && !splits(text[at])) at++
            return at
        }

        override fun terminateToken(text: CharSequence): CharSequence = text
    }

    private class Suggestions : BaseAdapter(), Filterable {
        private var items: List<String> = emptyList()

        fun show(found: List<String>) {
            items = found
            notifyDataSetChanged()
        }

        override fun getCount() = items.size

        override fun getItem(position: Int) = items[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context).inflate(android.R.layout.simple_dropdown_item_1line, parent, false)
            (view as TextView).apply {
                text = items[position]
                textDirection = View.TEXT_DIRECTION_LTR
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            return view
        }

        /** The view wants one, but [performFiltering] does its work. */
        override fun getFilter() = object : Filter() {
            override fun performFiltering(constraint: CharSequence?) = FilterResults()

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) {}
        }
    }
}

private const val DNS_QUERY_PATH = "/dns-query"

private val OPENINGS = listOf("https://", "h3://", "tls://", "quic://", "tcp://", "udp://", "dhcp://auto", "localhost")

/** An address or a dotted name, so that a scheme half typed is not taken for one; its port, 0 for none, or null. */
private fun completableHostPort(host: String): Int? {
    if (host.endsWith('.') || !(host.contains('.') || host.contains(':'))) return null
    return DnsServers.parseDnsAddress("udp://$host").address?.port
}

/** What the address [typed] so far can become, without the servers in [taken]. */
internal fun dnsAddressCompletions(typed: String, known: List<String>, taken: Collection<String>): List<String> {
    val found = ArrayList<String>()
    fun offer(address: String) {
        if (address.equals(typed, ignoreCase = true)) return
        if (found.none { it.equals(address, ignoreCase = true) } && taken.none { it.equals(address, ignoreCase = true) }) found.add(address)
    }

    val schemeEnd = typed.indexOf("://")
    val scheme = if (schemeEnd < 0) "" else typed.substring(0, schemeEnd).lowercase()
    val rest = if (schemeEnd < 0) typed else typed.substring(schemeEnd + 3)
    val host = rest.substringBefore('/')
    val path = rest.substring(host.length)

    for (opening in OPENINGS) if (opening.startsWith(typed, ignoreCase = true)) offer(opening)
    for (server in known) {
        val end = server.indexOf("://")
        if (server.startsWith(typed, ignoreCase = true) || (end >= 0 && server.startsWith(typed, end + 3, ignoreCase = true))) offer(server)
    }

    val port = completableHostPort(host) ?: return found
    val fullPath = if (DNS_QUERY_PATH.startsWith(path)) DNS_QUERY_PATH else path
    if (schemeEnd >= 0) {
        if (scheme == "https" || scheme == "h3") offer("$scheme://$host$fullPath")
    } else if (port == 0) {
        val server = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        offer("https://$server$fullPath")
        if (path.isEmpty()) offer("tls://$server")
        offer("h3://$server$fullPath")
        if (path.isEmpty()) offer("quic://$server")
    }
    return found
}
