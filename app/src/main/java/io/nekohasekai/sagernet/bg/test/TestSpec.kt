package io.nekohasekai.sagernet.bg.test

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * One test session request. With [testCurrent] the running instance is measured (speed or service check) and
 * [profileIds] is ignored. The `compound` fields are the steps of a [KIND_COMPOUND] session (TestRunner::CompoundPlan).
 */
@Parcelize
data class TestSpec(
    val kind: Int,
    val profileIds: LongArray = LongArray(0),
    val testCurrent: Boolean = false,
    val scopeLabel: String = "",
    val compoundUrl: Boolean = false,
    val compoundRemoveUnavailable: Boolean = false,
    val compoundServices: Boolean = false,
    val compoundSpeed: Boolean = false,
    val compoundServiceIds: List<String> = emptyList(),
) : Parcelable {

    override fun equals(other: Any?): Boolean = this === other ||
        other is TestSpec && kind == other.kind && profileIds.contentEquals(other.profileIds) &&
        testCurrent == other.testCurrent && scopeLabel == other.scopeLabel &&
        compoundUrl == other.compoundUrl && compoundRemoveUnavailable == other.compoundRemoveUnavailable &&
        compoundServices == other.compoundServices && compoundSpeed == other.compoundSpeed &&
        compoundServiceIds == other.compoundServiceIds

    override fun hashCode(): Int = 31 * kind + profileIds.contentHashCode()

    companion object {
        const val KIND_URL = 0
        const val KIND_IP = 1
        const val KIND_SPEED = 2

        /** The service availability checks (runServiceChecks): never automatic, the menus ask first. */
        const val KIND_SERVICE = 3

        /**
         * runCompoundTests: URL test, service check and speed test in turn, each over the profiles the one before
         * passed; the session reports each step as its own kind.
         */
        const val KIND_COMPOUND = 4

        /** kMaxServiceCheckProfiles: every profile sends about 20 requests to third-party services. */
        const val SERVICE_MAX_PROFILES = 100

        /** Service checks of more profiles than this are confirmed first (mainwindow_setup.cpp startServiceChecks). */
        const val SERVICE_CONFIRM_ABOVE = 20
    }
}
