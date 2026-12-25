package io.nekohasekai.sagernet.ui.route

import android.content.Context
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.StoredProfiles
import io.nekohasekai.sagernet.route.RouteRule
import io.nekohasekai.sagernet.route.RuleEnv
import io.nekohasekai.sagernet.route.RuleIssue
import io.nekohasekai.sagernet.route.RuleSetCatalog
import io.nekohasekai.sagernet.validation.Severity
import io.nekohasekai.sagernet.validation.vtr

/**
 * The rule editor's checks on top of [RouteRule.validate] (RouteItem.cpp binds the same issues per field). Issue
 * attributes are the member names, i.e. the editor's preference keys.
 */
internal object RouteRuleChecks {

    /**
     * [RouteRule.editorIssues] against the stored profiles (the database allows main-thread reads); rule-set names are
     * judged only with a [catalog] (RouteManager.catalog(), which may read a file: off the main thread).
     */
    fun issues(rule: RouteRule, catalog: RuleSetCatalog? = null): List<RuleIssue> =
        rule.editorIssues(RuleEnv(catalog, StoredProfiles()))

    /**
     * The message a field shows for [severity]: the first issue of its own ([RuleIssue.attr] is [key], no related
     * attribute), as RouteItem::bindAttributeEditor does; "" when there is none.
     */
    fun fieldMessage(issues: List<RuleIssue>, key: String, severity: Severity): String =
        issues.firstOrNull { it.attr == key && it.related.isEmpty() && it.severity == severity }?.message.orEmpty()

    /** [issue] with the field's label and, for a list item, the item: "Port range ("2000:1000"): …". */
    fun describe(context: Context, issue: RuleIssue): String {
        val label = label(context, issue.attr)
        if (issue.value.isEmpty()) return context.getString(R.string.validation_route_issue, label, issue.message)
        return context.getString(R.string.validation_route_issue_value, label, elide(issue.value), issue.message)
    }

    /** The rule editor's title of the member [attr], or the name itself for one without a row. */
    fun label(context: Context, attr: String): String =
        RouteRule.attribute(attr)?.label?.takeIf { it != 0 }?.let { context.getString(it) } ?: attr

    fun elide(text: String): String = if (text.length > 40) text.take(39) + "…" else text

    /**
     * RouteItem's routeItemFirstWarningLine: the first line of [text] whose [check] (RouteRule.checkValue of the row,
     * given the trimmed line) is a warning, worded like the form's line errors.
     */
    fun firstWarningLine(text: String, check: (String) -> RuleIssue?): String {
        text.split('\n').forEachIndexed { i, raw ->
            val line = raw.trim()
            val issue = check(line) ?: return@forEachIndexed
            if (issue.severity == Severity.Warning) return vtr(R.string.validation_form_line, (i + 1).toString(), elide(line), issue.message)
        }
        return ""
    }

    /** The error [check] reports for one line, or "". */
    fun lineError(line: String, check: (String) -> RuleIssue?): String =
        check(line)?.takeIf { it.severity == Severity.Error }?.message.orEmpty()
}
