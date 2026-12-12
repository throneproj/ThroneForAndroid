package io.nekohasekai.sagernet.aidl;

// state: 0 idle, 1 queued, 2 running. popup: the desktop would show the change window (manual refresh + sub_show_change_popup).
oneway interface ISubscriptionCallback {
  void onState(long gid, int state);
  // actions: ReportAction.toJson, the report box's buttons ("" for none).
  void onReport(long gid, String title, String text, boolean popup, String actions);
  void onError(long gid, String message);
  // A refresh re-pointed route references the running config was built from.
  void onReloadNeeded(long gid);
}
